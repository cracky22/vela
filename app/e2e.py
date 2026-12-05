"""Ratchet-Protokoll v2: Identitäten, Geräte, Prekey-Bundles, Web-Zugang, Umschlag-Prüfung.

Der Server sieht nur öffentliche Schlüssel und Ciphertext. Er prüft die Ed25519-Signaturen der
Prekeys (damit er keine fremden Schlüssel verteilt) – das ersetzt aber NICHT die Prüfung im Client.
"""

import base64
import contextvars
import json
import re
import secrets
from typing import Annotated, Any

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field

from . import db

router = APIRouter(prefix="/api")
D: dict[str, Any] = {}

# Plattform der laufenden Anfrage ("android" | "web"), gesetzt in der Sicherheits-Middleware aus X-Vela-Client.
platform_var: contextvars.ContextVar[str] = contextvars.ContextVar("vela_platform", default="web")
DEVICE_RE = re.compile(r"^[a-f0-9]{16}$")
MAX_OPKS = 100
KEM_PUB_LEN = 1184  # ML-KEM-768 Encapsulation Key


def current_platform() -> str:
    return platform_var.get()


def b64(value: str, what: str, size: int | None = None) -> bytes:
    try:
        raw = base64.b64decode(value, validate=True)
    except Exception:
        raise HTTPException(400, f"{what} ungültig")
    if size is not None and len(raw) != size:
        raise HTTPException(400, f"{what} hat falsche Länge")
    return raw


def _verify(ik_sig: bytes, msg: bytes, sig: bytes, what: str) -> None:
    try:
        Ed25519PublicKey.from_public_bytes(ik_sig).verify(sig, msg)
    except (InvalidSignature, ValueError):
        raise HTTPException(400, f"Signatur von {what} ungültig")


# Signatur-Kontexte (Domain-Separation) – identisch in JS und Kotlin
CTX_BIND = b"vela-ik-bind-v1"
CTX_SPK = b"vela-spk-v1"
CTX_PQ = b"vela-pqspk-v1"


def check_identity(ik_sig_b64: str | None, ik_dh_b64: str | None, ik_bind_b64: str | None) -> None:
    if not (ik_sig_b64 and ik_dh_b64 and ik_bind_b64):
        raise HTTPException(400, "Identität unvollständig")
    ik_sig, ik_dh = b64(ik_sig_b64, "ik_sig", 32), b64(ik_dh_b64, "ik_dh", 32)
    _verify(ik_sig, CTX_BIND + ik_dh, b64(ik_bind_b64, "ik_bind", 64), "Identitätsbindung")


def web_allowed(user_id: str) -> bool:
    r = db.one("SELECT web_access FROM users WHERE id=?", user_id)
    return bool(r and r["web_access"])


def require_platform_ok(user_id: str) -> str:
    """Sperrt Web-Anmeldungen, solange der Nutzer den Web-Zugang nicht aktiviert hat."""
    plat = current_platform()
    if plat == "web" and not web_allowed(user_id):
        raise HTTPException(403, "Der Web-Zugang ist für dieses Konto nicht aktiviert. "
                                 "Aktiviere ihn in der Android-App unter Einstellungen ▸ Web-Zugang.")
    return plat


# ---------------------------------------------------------------- Modelle
class IdentityIn(BaseModel):
    ik_sig: str = Field(max_length=64)
    ik_dh: str = Field(max_length=64)
    ik_bind: str = Field(max_length=128)
    code: str = Field(default="", max_length=8)


class SignedKey(BaseModel):
    id: int = Field(ge=0, le=2**31 - 1)
    pub: str = Field(max_length=2048)
    sig: str = Field(max_length=128)


class OneTime(BaseModel):
    id: int = Field(ge=1, le=2**31 - 1)
    pub: str = Field(max_length=64)


class DeviceIn(BaseModel):
    spk: SignedKey
    pq: SignedKey
    opks: list[OneTime] = Field(default_factory=list, max_length=MAX_OPKS)


class PrekeysIn(BaseModel):
    spk: SignedKey | None = None
    pq: SignedKey | None = None
    opks: list[OneTime] = Field(default_factory=list, max_length=MAX_OPKS)


class WebAccessIn(BaseModel):
    enabled: bool


# ---------------------------------------------------------------- Hilfen
def _user_ik(uid: str):
    u = db.one("SELECT ik_sig, ik_dh, ik_bind FROM users WHERE id=?", uid)
    if not u or not u["ik_sig"]:
        raise HTTPException(409, "Zuerst die Identität (Ed25519/X25519) hochladen")
    return u


def _check_signed(ik_sig_b64: str, ctx: bytes, k: SignedKey, pub_len: int | None, what: str) -> None:
    pub = b64(k.pub, f"{what}-Schlüssel", pub_len)
    sig = b64(k.sig, f"{what}-Signatur", 64)
    _verify(b64(ik_sig_b64, "ik_sig", 32), ctx + k.id.to_bytes(4, "big") + pub, sig, what)


def _put_opks(c, device_id: str, opks: list[OneTime]) -> None:
    for o in opks:
        b64(o.pub, "Einmal-Prekey", 32)
        c.execute("INSERT OR REPLACE INTO prekeys (device_id, id, pub) VALUES (?,?,?)", (device_id, o.id, o.pub))


def device_row(device_id: str, user_id: str):
    return db.one("SELECT * FROM devices WHERE id=? AND user_id=?", device_id, user_id)


def devices_of(user_id: str, android_only: bool = False):
    sql = "SELECT * FROM devices WHERE user_id=?" + (" AND platform='android'" if android_only else "")
    return db.all_(sql, user_id)


def validate_envelope_v2(env: Any, me_: str, my_device: str | None, to: str, view_once: bool) -> dict[str, Any]:
    """Prüft einen v2-Umschlag: {"v":2,"d":<Absender-Gerät>,"e":{<Gerät>:<Paket-b64>,…}}."""
    if not isinstance(env, dict) or env.get("v") != 2 or not isinstance(env.get("e"), dict) or not env["e"]:
        raise HTTPException(400, "Ungültiger Nachrichten-Umschlag")
    if env.get("d") != my_device or not my_device:
        raise HTTPException(400, "Absender-Gerät passt nicht zur Sitzung")
    mine = {r["id"]: r for r in devices_of(me_)}
    theirs = {r["id"]: r for r in devices_of(to)}
    if not theirs:
        raise HTTPException(426, "Der Empfänger hat noch keine Ratchet-Geräte (App aktualisieren)")
    for dev, pkt in env["e"].items():
        if not isinstance(dev, str) or not isinstance(pkt, str) or len(pkt) > 200_000:
            raise HTTPException(400, "Ungültiger Nachrichten-Umschlag")
        if dev == my_device or (dev not in mine and dev not in theirs):
            raise HTTPException(400, "Umschlag enthält ein fremdes Gerät")
        if view_once and (dev in mine or theirs[dev]["platform"] != "android"):
            raise HTTPException(400, "Einmalansichten gehen nur an Android-Geräte des Empfängers")
    if not any(d in theirs for d in env["e"]):
        raise HTTPException(400, "Umschlag enthält kein Gerät des Empfängers")
    # Vollständigkeit: jedes aktive Empfängergerät (bei Einmalansicht nur Android) muss ein Paket bekommen
    need = {d for d, r in theirs.items() if not view_once or r["platform"] == "android"}
    if view_once and not need:
        raise HTTPException(422, "Der Empfänger hat kein Android-Gerät – Einmalansicht nicht möglich")
    if need - set(env["e"]):
        raise HTTPException(412, "Geräteliste des Empfängers hat sich geändert – bitte erneut senden")
    if not view_once and (set(mine) - {my_device}) - set(env["e"]):
        raise HTTPException(412, "Eigene Geräteliste hat sich geändert – bitte erneut senden")
    return env


# ---------------------------------------------------------------- Endpunkte
def init(app, deps: dict[str, Any]) -> None:
    D.update(deps)
    Full = Annotated[dict, Depends(deps["full_session"])]
    rate = deps["rate"]
    manager = deps["manager"]

    def me_android(sess: dict) -> None:
        if sess.get("platform") != "android":
            raise HTTPException(403, "Diese Einstellung ist nur in der Android-App möglich")

    def contacts_changed(uid: str) -> None:
        for r in db.all_("SELECT contact_id FROM contacts WHERE user_id=?", uid):
            manager.notify(r["contact_id"], {"type": "contact_update"})

    @router.put("/keys/identity")
    def put_identity(body: IdentityIn, sess: Full):
        rate(f"ik:{sess['user_id']}", 10, 3600)
        ik_sig = b64(body.ik_sig, "ik_sig", 32)
        ik_dh = b64(body.ik_dh, "ik_dh", 32)
        bind = b64(body.ik_bind, "ik_bind", 64)
        _verify(ik_sig, CTX_BIND + ik_dh, bind, "Identitätsbindung")
        u = db.one("SELECT ik_sig, totp_secret, totp_last_step FROM users WHERE id=?", sess["user_id"])
        step = None
        if u["ik_sig"] and u["ik_sig"] != body.ik_sig:
            # Identitätswechsel: wie bei der RSA-Rotation nur mit frischem 2FA-Code
            step = D["verify_totp"](u["totp_secret"], body.code, u["totp_last_step"])
            if step is None:
                raise HTTPException(400, "2FA-Code ungültig (Identitätswechsel braucht einen Code)")
        with db.tx() as c:
            c.execute("UPDATE users SET ik_sig=?, ik_dh=?, ik_bind=? WHERE id=?",
                      (body.ik_sig, body.ik_dh, body.ik_bind, sess["user_id"]))
            if u["ik_sig"] and u["ik_sig"] != body.ik_sig:
                c.execute("UPDATE users SET totp_last_step=?, key_version=key_version+1 WHERE id=?", (step, sess["user_id"]))
                c.execute("DELETE FROM devices WHERE user_id=?", (sess["user_id"],))  # alte Prekeys gehören zur alten Identität
        if u["ik_sig"] and u["ik_sig"] != body.ik_sig:
            contacts_changed(sess["user_id"])
        return {"ok": True}

    @router.post("/devices")
    def register_device(body: DeviceIn, sess: Full):
        uid = sess["user_id"]
        rate(f"dev:{uid}", 20, 3600)
        plat = sess["platform"]
        if plat == "web" and not web_allowed(uid):
            raise HTTPException(403, "Web-Zugang nicht aktiviert")
        u = _user_ik(uid)
        _check_signed(u["ik_sig"], CTX_SPK, body.spk, 32, "Signed-Prekey")
        _check_signed(u["ik_sig"], CTX_PQ, body.pq, KEM_PUB_LEN, "PQ-Prekey")
        did = secrets.token_hex(8)
        now = db.now_ms()
        with db.tx() as c:
            # Pro Sitzung höchstens ein Gerät; alte Registrierung dieser Sitzung wird ersetzt
            old = c.execute("SELECT device_id FROM sessions WHERE token_hash=?", (sess["token_hash"],)).fetchone()
            if old and old["device_id"]:
                c.execute("DELETE FROM devices WHERE id=? AND user_id=?", (old["device_id"], uid))
            c.execute("INSERT INTO devices (id,user_id,platform,spk_id,spk_pub,spk_sig,pq_id,pq_pub,pq_sig,created_at,seen_at)"
                      " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                      (did, uid, plat, body.spk.id, body.spk.pub, body.spk.sig, body.pq.id, body.pq.pub, body.pq.sig, now, now))
            _put_opks(c, did, body.opks)
            c.execute("UPDATE sessions SET device_id=? WHERE token_hash=?", (did, sess["token_hash"]))
        contacts_changed(uid)
        manager.notify(uid, {"type": "devices_changed"})
        return {"device_id": did}

    class BindIn(BaseModel):
        device_id: str = Field(pattern=r"^[a-f0-9]{16}$")

    @router.post("/devices/bind")
    def bind_device(body: BindIn, sess: Full):
        """Neue Sitzung (erneute Anmeldung) übernimmt ein bereits registriertes Gerät dieses Browsers/Handys."""
        r = device_row(body.device_id, sess["user_id"])
        if not r or r["platform"] != sess["platform"]:
            raise HTTPException(404, "Gerät nicht gefunden")
        with db.tx() as c:
            c.execute("UPDATE sessions SET device_id=NULL WHERE device_id=? AND token_hash<>?", (body.device_id, sess["token_hash"]))
            c.execute("UPDATE sessions SET device_id=? WHERE token_hash=?", (body.device_id, sess["token_hash"]))
            c.execute("UPDATE devices SET seen_at=? WHERE id=?", (db.now_ms(), body.device_id))
        return {"device_id": body.device_id}

    @router.put("/devices/me/prekeys")
    def refresh_prekeys(body: PrekeysIn, sess: Full):
        uid, did = sess["user_id"], sess.get("device_id")
        if not did or not device_row(did, uid):
            raise HTTPException(409, "Dieses Gerät ist nicht registriert")
        u = _user_ik(uid)
        with db.tx() as c:
            if body.spk:
                _check_signed(u["ik_sig"], CTX_SPK, body.spk, 32, "Signed-Prekey")
                c.execute("UPDATE devices SET spk_id=?, spk_pub=?, spk_sig=?, seen_at=? WHERE id=?",
                          (body.spk.id, body.spk.pub, body.spk.sig, db.now_ms(), did))
            if body.pq:
                _check_signed(u["ik_sig"], CTX_PQ, body.pq, KEM_PUB_LEN, "PQ-Prekey")
                c.execute("UPDATE devices SET pq_id=?, pq_pub=?, pq_sig=? WHERE id=?", (body.pq.id, body.pq.pub, body.pq.sig, did))
            _put_opks(c, did, body.opks)
        n = db.one("SELECT COUNT(*) n FROM prekeys WHERE device_id=?", did)["n"]
        return {"opks": n}

    @router.get("/devices")
    def my_devices(sess: Full):
        rows = devices_of(sess["user_id"])
        return {"current": sess.get("device_id"),
                "devices": [{"id": r["id"], "platform": r["platform"], "created_at": r["created_at"], "seen_at": r["seen_at"]} for r in rows]}

    @router.delete("/devices/{did}")
    def delete_device(did: str, sess: Full):
        if not DEVICE_RE.match(did):
            raise HTTPException(404, "Gerät nicht gefunden")
        uid = sess["user_id"]
        with db.tx() as c:
            n = c.execute("DELETE FROM devices WHERE id=? AND user_id=?", (did, uid)).rowcount
            if n:
                c.execute("DELETE FROM sessions WHERE device_id=? AND user_id=?", (did, uid))
        if not n:
            raise HTTPException(404, "Gerät nicht gefunden")
        contacts_changed(uid)
        manager.notify(uid, {"type": "devices_changed"})
        return {"ok": True}

    @router.get("/keys/bundles/{uid}")
    def bundles(uid: str, sess: Full, only: str = ""):
        """`only` = kommagetrennte Geräte-IDs: nur für diese Geräte Prekeys ausgeben (spart Einmal-Prekeys)."""
        me_ = sess["user_id"]
        wanted = {x for x in only.split(",") if DEVICE_RE.match(x)} if only else None
        if uid != me_ and deps["contact_status"](me_, uid) != "accepted":
            raise HTTPException(403, "Nur für angenommene Kontakte")
        rate(f"bundle:{me_}", 120, 60)
        u = db.one("SELECT ik_sig, ik_dh, ik_bind, key_version FROM users WHERE id=?", uid)
        if not u or not u["ik_sig"]:
            raise HTTPException(404, "Kontakt hat noch keine Ratchet-Schlüssel")
        out = []
        for r in devices_of(uid):
            if uid == me_ and r["id"] == sess.get("device_id"):
                continue
            if wanted is not None and r["id"] not in wanted:
                continue
            with db.tx() as c:  # Einmal-Prekey atomar abholen und löschen
                o = c.execute("SELECT id, pub FROM prekeys WHERE device_id=? ORDER BY id LIMIT 1", (r["id"],)).fetchone()
                if o:
                    c.execute("DELETE FROM prekeys WHERE device_id=? AND id=?", (r["id"], o["id"]))
            out.append({"id": r["id"], "platform": r["platform"],
                        "spk": {"id": r["spk_id"], "pub": r["spk_pub"], "sig": r["spk_sig"]},
                        "pq": {"id": r["pq_id"], "pub": r["pq_pub"], "sig": r["pq_sig"]},
                        "opk": {"id": o["id"], "pub": o["pub"]} if o else None})
        return {"user_id": uid, "ik_sig": u["ik_sig"], "ik_dh": u["ik_dh"], "ik_bind": u["ik_bind"],
                "key_version": u["key_version"], "devices": out}

    @router.get("/keys/identity/{uid}")
    def identity_of(uid: str, sess: Full):
        me_ = sess["user_id"]
        if uid != me_ and deps["contact_status"](me_, uid) != "accepted":
            raise HTTPException(403, "Nur für angenommene Kontakte")
        u = db.one("SELECT ik_sig, ik_dh, ik_bind FROM users WHERE id=?", uid)
        if not u or not u["ik_sig"]:
            raise HTTPException(404, "Kontakt hat noch keine Ratchet-Schlüssel")
        return {"ik_sig": u["ik_sig"], "ik_dh": u["ik_dh"], "ik_bind": u["ik_bind"]}

    @router.get("/devices/list/{uid}")
    def device_ids(uid: str, sess: Full):
        """Nur Geräte-IDs (ohne Prekeys zu verbrauchen) – Clients prüfen damit, ob ihre Geräteliste aktuell ist."""
        me_ = sess["user_id"]
        if uid != me_ and deps["contact_status"](me_, uid) != "accepted":
            raise HTTPException(403, "Nur für angenommene Kontakte")
        return {"devices": [{"id": r["id"], "platform": r["platform"]} for r in devices_of(uid)]}

    @router.put("/me/web-access")
    def set_web_access(body: WebAccessIn, sess: Full):
        me_android(sess)
        uid = sess["user_id"]
        with db.tx() as c:
            c.execute("UPDATE users SET web_access=? WHERE id=?", (int(body.enabled), uid))
            if not body.enabled:
                c.execute("DELETE FROM sessions WHERE user_id=? AND platform='web'", (uid,))
                c.execute("DELETE FROM devices WHERE user_id=? AND platform='web'", (uid,))
        if not body.enabled:
            deps["close_platform_from_thread"](uid, "web")  # nur Web-Verbindungen kappen
        contacts_changed(uid)
        manager.notify(uid, {"type": "devices_changed"})
        return {"web_access": body.enabled}

    app.include_router(router)
