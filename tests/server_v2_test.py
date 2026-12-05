"""Server-Test für Protokoll v2 (Geräte, Bundles, Web-Zugang, Umschlag-Prüfung).  python tests/server_v2_test.py"""
import base64, json, os, sys, tempfile, uuid
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
os.environ["VELA_DATA_DIR"] = tempfile.mkdtemp()
from cryptography.hazmat.primitives.asymmetric import ec, rsa, ed25519, x25519
from cryptography.hazmat.primitives import serialization as ser
from fastapi.testclient import TestClient
from app import main, security, db

b64 = lambda b: base64.b64encode(b).decode()
RAW = dict(encoding=ser.Encoding.Raw, format=ser.PublicFormat.Raw)
SPKI = dict(encoding=ser.Encoding.DER, format=ser.PublicFormat.SubjectPublicKeyInfo)
H = {"X-Requested-With": "vela"}
AND = {**H, "X-Vela-Client": "android"}
WEB = H


def user(c, name, headers):
    rsa_k = rsa.generate_private_key(65537, 2048).public_key().public_bytes(**SPKI)
    ec_k = ec.generate_private_key(ec.SECP256R1()).public_key().public_bytes(**SPKI)
    r = c.post("/api/auth/register", headers=headers, json={
        "username": name, "email": f"{name}@x.de", "password": "correct horse battery", "enc_pub": b64(rsa_k), "sig_pub": b64(ec_k),
        "key_bits": 2048, "key_backup": json.dumps({"iv": b64(b"1" * 12), "ct": b64(b"2" * 32)}), "recovery_auth": "a" * 64})
    assert r.status_code == 200, r.text
    uid, secret = r.json()["user_id"], r.json()["totp"]["secret"]
    r = c.post("/api/auth/2fa/confirm", headers=headers, json={"code": security.totp_now(secret)})
    assert r.status_code == 200, r.text
    return uid, secret


def identity():
    sig, dh = ed25519.Ed25519PrivateKey.generate(), x25519.X25519PrivateKey.generate()
    return sig, dh, sig.public_key().public_bytes(**RAW), dh.public_key().public_bytes(**RAW)


def signed(sig, ctx, kid, pub):
    return {"id": kid, "pub": b64(pub), "sig": b64(sig.sign(ctx + kid.to_bytes(4, "big") + pub))}


def device_body(sig, n_opk=2, kid=1):
    spk = x25519.X25519PrivateKey.generate().public_key().public_bytes(**RAW)
    return {"spk": signed(sig, b"vela-spk-v1", kid, spk), "pq": signed(sig, b"vela-pqspk-v1", kid, os.urandom(1184)),
            "opks": [{"id": i + 1, "pub": b64(x25519.X25519PrivateKey.generate().public_key().public_bytes(**RAW))} for i in range(n_opk)]}


def upload_identity(c, headers, sig, dh_pub, sig_pub):
    bind = sig.sign(b"vela-ik-bind-v1" + dh_pub)
    r = c.put("/api/keys/identity", headers=headers, json={"ik_sig": b64(sig_pub), "ik_dh": b64(dh_pub), "ik_bind": b64(bind)})
    assert r.status_code == 200, r.text


def main_test():
    with TestClient(main.app, base_url="https://testserver") as a, TestClient(main.app, base_url="https://testserver") as b, \
            TestClient(main.app, base_url="https://testserver") as w:
        ua, _ = user(a, "alice", AND)      # Android-Registrierung -> Web-Zugang AUS
        ub, _ = user(b, "bob", AND)
        assert a.get("/api/me", headers=AND).json()["web_access"] is False

        # 1) Web-Anmeldung ist gesperrt
        r = w.post("/api/auth/login", headers=WEB, json={"username": "alice", "password": "correct horse battery", "code": ""})
        assert r.status_code in (401, 403), r.text
        u = db.one("SELECT totp_secret, totp_last_step FROM users WHERE username='alice'")
        code = security.totp_now(u["totp_secret"], __import__("time").time() + 30)
        r = w.post("/api/auth/login", headers=WEB, json={"username": "alice", "password": "correct horse battery", "code": code})
        assert r.status_code == 403 and "Web-Zugang" in r.json()["detail"], r.text
        print("OK  Web-Login ohne Freigabe gesperrt")

        # 2) Identität + Geräte
        sa, _, sap, dap = identity(); sb, _, sbp, dbp = identity()
        upload_identity(a, AND, sa, dap, sap); upload_identity(b, AND, sb, dbp, sbp)
        bad = device_body(sb)  # falsche Identität signiert -> abgelehnt
        assert a.post("/api/devices", headers=AND, json=bad).status_code == 400
        da = a.post("/api/devices", headers=AND, json=device_body(sa)).json()["device_id"]
        db_ = b.post("/api/devices", headers=AND, json=device_body(sb, n_opk=2)).json()["device_id"]
        print("OK  Geräte registriert, falsche Signatur abgelehnt")

        # 3) Kontakt + Bundle
        assert a.post("/api/contacts", headers=AND, json={"username": "bob"}).status_code == 200
        assert b.post(f"/api/contacts/{ua}/accept", headers=AND).status_code == 200
        bun = a.get(f"/api/keys/bundles/{ub}", headers=AND).json()
        assert [d["id"] for d in bun["devices"]] == [db_] and bun["devices"][0]["opk"]["id"] == 1
        assert a.get(f"/api/keys/bundles/{ub}", headers=AND).json()["devices"][0]["opk"]["id"] == 2   # Einmal-Prekey verbraucht
        assert a.get(f"/api/keys/bundles/{ub}", headers=AND).json()["devices"][0]["opk"] is None       # keiner mehr (Last-Resort)
        print("OK  Bundles, Einmal-Prekeys werden verbraucht")

        # 4) Senden: v1 wird abgelehnt (Downgrade-Schutz), v2 geprüft
        mid = uuid.uuid4().hex
        v1 = json.dumps({"iv": "x", "ct": "y", "sig": "z", "k": {ub: "k"}})
        assert a.post("/api/messages", headers=AND, json={"id": mid, "to": ub, "envelope": v1}).status_code == 426
        def send(env, vo=False, hdr=AND, cl=a):
            return cl.post("/api/messages", headers=hdr, json={"id": uuid.uuid4().hex, "to": ub, "envelope": json.dumps(env), "view_once": vo})
        pk = b64(b"x" * 50)
        assert send({"v": 2, "d": da, "e": {db_: pk}}).status_code == 200
        assert send({"v": 2, "d": "0" * 16, "e": {db_: pk}}).status_code == 400          # falsches Absendergerät
        assert send({"v": 2, "d": da, "e": {"f" * 16: pk}}).status_code == 400           # fremdes Gerät
        assert send({"v": 2, "d": da, "e": {}}).status_code == 400
        assert send({"v": 2, "d": da, "e": {db_: pk}}, vo=True).status_code == 200       # Android-Empfänger: Einmalansicht ok
        print("OK  v2-Umschläge geprüft, v1 abgelehnt")

        # 5) Web-Zugang aktivieren -> Web-Login + Web-Gerät; Einmalansicht geht dann NICHT an Web-Geräte
        assert w.put("/api/me/web-access", headers=WEB, json={"enabled": True}).status_code in (401, 403)  # nur von Android
        assert a.put("/api/me/web-access", headers=AND, json={"enabled": True}).json()["web_access"] is True
        u = db.one("SELECT totp_secret, totp_last_step FROM users WHERE username='alice'")
        code = security.totp_now(u["totp_secret"], __import__("time").time() + 30)
        r = w.post("/api/auth/login", headers=WEB, json={"username": "alice", "password": "correct horse battery", "code": code})
        assert r.status_code == 200, r.text
        wd = w.post("/api/devices", headers=WEB, json=device_body(sa, kid=5)).json()["device_id"]
        assert {d["platform"] for d in a.get("/api/devices", headers=AND).json()["devices"]} == {"android", "web"}
        # Bob sendet an Alice: ohne Paket für Alices Web-Gerät -> 409 (Geräteliste veraltet)
        def send_b(env, vo=False):
            return b.post("/api/messages", headers=AND, json={"id": uuid.uuid4().hex, "to": ua, "envelope": json.dumps(env), "view_once": vo})
        assert send_b({"v": 2, "d": db_, "e": {da: pk}}).status_code == 412
        assert send_b({"v": 2, "d": db_, "e": {da: pk, wd: pk}}).status_code == 200
        assert send_b({"v": 2, "d": db_, "e": {da: pk}}, vo=True).status_code == 200          # nur Android bei Einmalansicht
        assert send_b({"v": 2, "d": db_, "e": {da: pk, wd: pk}}, vo=True).status_code == 400  # Web-Gerät bei Einmalansicht verboten
        assert w.post(f"/api/messages/{uuid.uuid4().hex}/viewed", headers=WEB).status_code == 403
        print("OK  Web-Zugang, Web-Gerät, Einmalansicht nur Android")

        # 6) Abschalten wirft Web-Sitzung und Web-Gerät raus
        a.put("/api/me/web-access", headers=AND, json={"enabled": False})
        assert w.get("/api/me", headers=WEB).status_code == 401
        assert {d["platform"] for d in a.get("/api/devices", headers=AND).json()["devices"]} == {"android"}
        print("OK  Web-Zugang abschalten entfernt Sitzung + Gerät")


main_test()
print("ALLE SERVERTESTS BESTANDEN")
