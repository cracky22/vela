// Vela-Protokoll v2 – Kern: PQXDH-Schlüsselvereinbarung + Double Ratchet + Padding.
// Reine Protokolllogik ohne Netzwerk und ohne Speicher (siehe e2e.js). Spezifikation: SPEC-v2.md
//
//   Identität      Ed25519 (Signaturen) + X25519 (DH); der Ed25519-Schlüssel signiert alle Prekeys.
//   Sitzungsstart  PQXDH: 3–4 X25519-DH + ML-KEM-768 (hybrid: bricht nur, wenn BEIDE Verfahren fallen)
//   Nachrichten    Double Ratchet (HKDF-SHA-256, AES-256-GCM): Forward Secrecy + Post-Compromise Security
//   Padding        zufällige Füllung, deren Aufbau aus dem Nachrichtenschlüssel abgeleitet wird
import { x25519, ed25519, ml_kem768, hkdf, hmac, sha256 } from './vendor/vela-noble.js';

const subtle = globalThis.crypto.subtle;
const te = new TextEncoder();
export const rand = (n) => globalThis.crypto.getRandomValues(new Uint8Array(n));

export class ProtoError extends Error {
  constructor(code, msg) { super(msg || code); this.code = code; }
}

// ---------------------------------------------------------------- Hilfsfunktionen
export function concat(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let o = 0;
  for (const p of parts) { out.set(p, o); o += p.length; }
  return out;
}
export const u32 = (n) => new Uint8Array([(n >>> 24) & 255, (n >>> 16) & 255, (n >>> 8) & 255, n & 255]);
const rdU32 = (b, o) => ((b[o] << 24) | (b[o + 1] << 16) | (b[o + 2] << 8) | b[o + 3]) >>> 0;
export const b64 = (u) => { let s = ''; for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode(...u.subarray(i, i + 0x8000)); return btoa(s); };
export const unb64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
export const hexToBytes = (h) => Uint8Array.from(h.match(/../g) || [], (x) => parseInt(x, 16));
const eq = (a, b) => a.length === b.length && a.every((v, i) => v === b[i]);

const hk = (ikm, salt, info, len) => hkdf(sha256, ikm, salt, te.encode(info), len);

// ---------------------------------------------------------------- Identität & Prekeys
const CTX_BIND = te.encode('vela-ik-bind-v1');
const CTX_SPK = te.encode('vela-spk-v1');
const CTX_PQ = te.encode('vela-pqspk-v1');

export function newIdentity() {
  const sigSeed = rand(32);
  const sigPub = ed25519.getPublicKey(sigSeed);
  const dhPriv = x25519.utils.randomSecretKey();
  const dhPub = x25519.getPublicKey(dhPriv);
  return { sigSeed, sigPub, dhPriv, dhPub, bind: ed25519.sign(concat(CTX_BIND, dhPub), sigSeed) };
}

export function newSignedPrekey(ik, id) {
  const priv = x25519.utils.randomSecretKey();
  const pub = x25519.getPublicKey(priv);
  return { id, priv, pub, sig: ed25519.sign(concat(CTX_SPK, u32(id), pub), ik.sigSeed) };
}

export function newPqPrekey(ik, id) {
  const { publicKey, secretKey } = ml_kem768.keygen();
  return { id, priv: secretKey, pub: publicKey, sig: ed25519.sign(concat(CTX_PQ, u32(id), publicKey), ik.sigSeed) };
}

export function newOneTimePrekeys(startId, n) {
  return Array.from({ length: n }, (_, i) => {
    const priv = x25519.utils.randomSecretKey();
    return { id: startId + i, priv, pub: x25519.getPublicKey(priv) };
  });
}

/** Prüft ein Prekey-Bundle eines Geräts gegen die (angeheftete) Identität des Kontakts. */
export function verifyDeviceBundle(ikSigPub, dev) {
  const spk = { id: dev.spk.id, pub: unb64(dev.spk.pub), sig: unb64(dev.spk.sig) };
  const pq = { id: dev.pq.id, pub: unb64(dev.pq.pub), sig: unb64(dev.pq.sig) };
  if (!ed25519.verify(spk.sig, concat(CTX_SPK, u32(spk.id), spk.pub), ikSigPub)) throw new ProtoError('bundle', 'Signed-Prekey ungültig signiert');
  if (pq.pub.length !== 1184 || !ed25519.verify(pq.sig, concat(CTX_PQ, u32(pq.id), pq.pub), ikSigPub)) throw new ProtoError('bundle', 'PQ-Prekey ungültig signiert');
  const opk = dev.opk ? { id: dev.opk.id, pub: unb64(dev.opk.pub) } : null;
  return { spk, pq, opk };
}

export function verifyIdentityBinding(ikSigPub, ikDhPub, bind) {
  if (!ed25519.verify(bind, concat(CTX_BIND, ikDhPub), ikSigPub)) throw new ProtoError('identity', 'Identitätsbindung ungültig');
}

// ---------------------------------------------------------------- AES-GCM
async function gcm(mode, key, iv, aad, data) {
  const k = await subtle.importKey('raw', key, 'AES-GCM', false, [mode]);
  const out = await subtle[mode]({ name: 'AES-GCM', iv, additionalData: aad, tagLength: 128 }, k, data);
  return new Uint8Array(out);
}
export const aesEncrypt = (key, iv, aad, data) => gcm('encrypt', key, iv, aad, data);
export const aesDecrypt = (key, iv, aad, data) => gcm('decrypt', key, iv, aad, data);

// ---------------------------------------------------------------- Padding (Muster nur den Apps bekannt)
// Klartext = zufälliges Vorspiel | Länge (4 B) | Nutzdaten | zufällige Füllung. Länge des Vorspiels (0–63) und ein
// Zusatz von 0–3×64 Byte zur nächsten Größenstufe werden aus dem Nachrichtenschlüssel abgeleitet. Alles liegt
// innerhalb der AEAD-Verschlüsselung – der Server sieht nur die (gestufte) Gesamtgröße.
const BUCKETS = [256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536, 131072];
function layout(padKey) {
  const b = hk(padKey, undefined, 'vela-pad-layout-v1', 4);
  return { pre: ((b[0] << 8) | b[1]) % 64, jit: b[2] % 4 };
}
export function paddedSize(n, jit) {
  const base = BUCKETS.find((x) => x >= n) ?? Math.ceil(n / 16384) * 16384;
  return base + 64 * jit;
}
export function pad(payload, padKey) {
  const { pre, jit } = layout(padKey);
  const total = paddedSize(4 + pre + payload.length, jit);
  const out = rand(total);
  out.set(u32(payload.length), pre);
  out.set(payload, pre + 4);
  return out;
}
export function unpad(plain, padKey) {
  const { pre } = layout(padKey);
  if (plain.length < pre + 4) throw new ProtoError('padding', 'Padding ungültig');
  const len = rdU32(plain, pre);
  if (pre + 4 + len > plain.length) throw new ProtoError('padding', 'Padding ungültig');
  return plain.slice(pre + 4, pre + 4 + len);
}

/** Padmé-Länge für Dateien (≤ 12 % Mehrgröße, versteckt die genaue Größe). */
export function padmeLen(n) {
  if (n < 2) return 2;
  const e = Math.floor(Math.log2(n));
  const s = Math.floor(Math.log2(e)) + 1;
  const bits = e - s;
  const unit = 2 ** bits;
  return Math.ceil(n / unit) * unit;
}

// ---------------------------------------------------------------- Double Ratchet
const MAX_SKIP = 1000;
const MAX_STORED_SKIPPED = 2000;

const kdfRk = (rk, dhOut) => { const o = hk(dhOut, rk, 'vela-dr-rk-v1', 64); return [o.slice(0, 32), o.slice(32)]; };
const kdfCk = (ck) => [hmac(sha256, ck, new Uint8Array([2])), hmac(sha256, ck, new Uint8Array([1]))]; // [ck', mk]
const expandMk = (mk) => { const o = hk(mk, undefined, 'vela-dr-mk-v1', 76); return { key: o.slice(0, 32), iv: o.slice(32, 44), padKey: o.slice(44, 76) }; };
const dh = (priv, pub) => x25519.getSharedSecret(priv, pub);
const previewKeyOf = (rk) => hk(rk, undefined, 'vela-preview-v1', 32);

const HEADER_LEN = 40;
const T_NORMAL = 2, T_PREKEY = 3;

const idBytes = (hex) => hexToBytes(hex);
export function associatedData({ aUser, aDev, aIk, bUser, bDev, bIk }) {
  return concat(te.encode('vela-ad-v1'), idBytes(aUser), idBytes(aDev), aIk, idBytes(bUser), idBytes(bDev), bIk);
}

/**
 * Alice (Initiator) startet eine Sitzung mit einem Gerät von Bob.
 * @param me   { user, dev, ik }  (ik = newIdentity())
 * @param peer { user, dev, ikDh (Uint8Array), bundle (verifyDeviceBundle()) }
 */
export function initiate(me, peer) {
  const ek = x25519.utils.randomSecretKey();
  const ekPub = x25519.getPublicKey(ek);
  const { spk, pq, opk } = peer.bundle;
  const dh1 = dh(me.ik.dhPriv, spk.pub);
  const dh2 = dh(ek, peer.ikDh);
  const dh3 = dh(ek, spk.pub);
  const dh4 = opk ? dh(ek, opk.pub) : new Uint8Array(0);
  const { cipherText, sharedSecret } = ml_kem768.encapsulate(pq.pub);
  const sk = hk(concat(new Uint8Array(32).fill(255), dh1, dh2, dh3, dh4, sharedSecret), new Uint8Array(32), 'vela-pqxdh-v1', 32);
  const ad = associatedData({ aUser: me.user, aDev: me.dev, aIk: me.ik.dhPub, bUser: peer.user, bDev: peer.dev, bIk: peer.ikDh });
  const dhs = x25519.utils.randomSecretKey();
  const [rk, cks] = kdfRk(sk, dh(dhs, spk.pub));
  return {
    v: 2, peerUser: peer.user, peerDev: peer.dev, ad,
    rk, dhsPriv: dhs, dhsPub: x25519.getPublicKey(dhs), dhr: spk.pub, cks, ckr: null, ns: 0, nr: 0, pn: 0,
    skipped: [], base: ekPub, ready: false, created: Date.now(),
    previewKeys: [[b64(x25519.getPublicKey(dhs)), previewKeyOf(rk)]],
    // bis zur ersten Antwort geht jede Nachricht als „Prekey-Nachricht“ mit diesem Kopf hinaus
    pending: { ik: me.ik.dhPub, ek: ekPub, spkId: spk.id, opkId: opk ? opk.id : 0, pqId: pq.id, ct: cipherText },
  };
}

/**
 * Bob nimmt eine Prekey-Nachricht an und legt die Sitzung an (noch ohne die Nachricht zu entschlüsseln).
 * @param me   { user, dev, ik }
 * @param keys { spk:{id,priv}, pq:{id,priv}, opk:{id,priv}|null } – die zum Paket passenden privaten Prekeys
 * @param from { user, dev, ikDh } – Absender (Identität vorher gegen den Pin geprüft)
 */
export function accept(me, keys, from, pre) {
  const dh1 = dh(keys.spk.priv, pre.ik);
  const dh2 = dh(me.ik.dhPriv, pre.ek);
  const dh3 = dh(keys.spk.priv, pre.ek);
  const dh4 = keys.opk ? dh(keys.opk.priv, pre.ek) : new Uint8Array(0);
  const ss = ml_kem768.decapsulate(pre.ct, keys.pq.priv);
  const sk = hk(concat(new Uint8Array(32).fill(255), dh1, dh2, dh3, dh4, ss), new Uint8Array(32), 'vela-pqxdh-v1', 32);
  const ad = associatedData({ aUser: from.user, aDev: from.dev, aIk: from.ikDh, bUser: me.user, bDev: me.dev, bIk: me.ik.dhPub });
  return {
    v: 2, peerUser: from.user, peerDev: from.dev, ad,
    rk: sk, dhsPriv: keys.spk.priv, dhsPub: x25519.getPublicKey(keys.spk.priv), dhr: null, cks: null, ckr: null,
    ns: 0, nr: 0, pn: 0, skipped: [], base: pre.ek, ready: false, created: Date.now(), previewKeys: [], pending: null,
  };
}

function skippedGet(s, dhPub, n) {
  const key = b64(dhPub) + ':' + n;
  const i = s.skipped.findIndex((e) => e[0] === key);
  if (i < 0) return null;
  const [, mk] = s.skipped.splice(i, 1)[0];
  return mk;
}

function skipKeys(s, until) {
  if (!s.ckr) return;
  if (until - s.nr > MAX_SKIP) throw new ProtoError('too_many_skipped', 'Zu viele übersprungene Nachrichten');
  while (s.nr < until) {
    const [ck, mk] = kdfCk(s.ckr);
    s.ckr = ck;
    s.skipped.push([b64(s.dhr) + ':' + s.nr, mk]);
    s.nr++;
  }
  while (s.skipped.length > MAX_STORED_SKIPPED) s.skipped.shift();
}

function rememberPreview(s, chainPub, rk) {
  s.previewKeys.push([b64(chainPub), previewKeyOf(rk)]);
  while (s.previewKeys.length > 6) s.previewKeys.shift();
}

function dhStep(s, headerDh) {
  s.pn = s.ns; s.ns = 0; s.nr = 0;
  s.dhr = headerDh;
  [s.rk, s.ckr] = kdfRk(s.rk, dh(s.dhsPriv, s.dhr));
  rememberPreview(s, s.dhr, s.rk);
  s.dhsPriv = x25519.utils.randomSecretKey();
  s.dhsPub = x25519.getPublicKey(s.dhsPriv);
  [s.rk, s.cks] = kdfRk(s.rk, dh(s.dhsPriv, s.dhr));
  rememberPreview(s, s.dhsPub, s.rk);
}

const aadOf = (s, header, msgId) => concat(s.ad, header, te.encode(msgId));

/** Verschlüsselt Nutzdaten (Uint8Array). Verändert [s]; der Aufrufer speichert den Zustand danach. */
export async function encrypt(s, payload, msgId) {
  if (!s.cks) throw new ProtoError('no_chain', 'Sitzung kann noch nicht senden');
  const [ck, mk] = kdfCk(s.cks);
  s.cks = ck;
  const header = concat(s.dhsPub, u32(s.pn), u32(s.ns));
  s.ns++;
  const { key, iv, padKey } = expandMk(mk);
  const ct = await aesEncrypt(key, iv, aadOf(s, header, msgId), pad(payload, padKey));
  mk.fill(0);
  if (s.pending && !s.ready) {
    const p = s.pending;
    return concat(new Uint8Array([T_PREKEY]), p.ik, p.ek, u32(p.spkId), u32(p.opkId), u32(p.pqId), p.ct, header, ct);
  }
  return concat(new Uint8Array([T_NORMAL]), header, ct);
}

/** Zerlegt ein Paket. */
export function parsePacket(pkt) {
  const type = pkt[0];
  if (type === T_NORMAL) return { type, header: pkt.slice(1, 1 + HEADER_LEN), ct: pkt.slice(1 + HEADER_LEN) };
  if (type === T_PREKEY) {
    const o = 1 + 32 + 32 + 12 + 1088;
    if (pkt.length < o + HEADER_LEN + 16) throw new ProtoError('packet', 'Paket zu kurz');
    return {
      type, pre: { ik: pkt.slice(1, 33), ek: pkt.slice(33, 65), spkId: rdU32(pkt, 65), opkId: rdU32(pkt, 69), pqId: rdU32(pkt, 73), ct: pkt.slice(77, 77 + 1088) },
      header: pkt.slice(o, o + HEADER_LEN), ct: pkt.slice(o + HEADER_LEN),
    };
  }
  throw new ProtoError('packet', 'Unbekannter Pakettyp');
}

/**
 * Entschlüsselt ein Paket. Arbeitet auf einer Kopie und gibt {state, payload} zurück; bei Fehlern bleibt der
 * übergebene Zustand unverändert (so kann man mehrere archivierte Sitzungen nacheinander probieren).
 */
export async function decrypt(state, parsed, msgId) {
  const s = structuredClone(state);
  const dhPub = parsed.header.slice(0, 32), pn = rdU32(parsed.header, 32), n = rdU32(parsed.header, 36);
  let mk = skippedGet(s, dhPub, n);
  if (!mk) {
    if (!s.dhr || !eq(dhPub, s.dhr)) {
      skipKeys(s, pn);
      dhStep(s, dhPub);
    }
    skipKeys(s, n);
    const [ck, k] = kdfCk(s.ckr);
    s.ckr = ck; s.nr++;
    mk = k;
  }
  const { key, iv, padKey } = expandMk(mk);
  let plain;
  try {
    plain = await aesDecrypt(key, iv, aadOf(s, parsed.header, msgId), parsed.ct);
  } catch {
    throw new ProtoError('decrypt', 'Entschlüsselung fehlgeschlagen');
  }
  s.ready = true; s.pending = null;
  return { state: s, payload: unpad(plain, padKey) };
}

// ---------------------------------------------------------------- Live-Typing-Vorschau (ohne Ratchet-Vorschub)
export async function sealPreview(s, payload, tag) {
  const entry = s.previewKeys.find((e) => e[0] === b64(s.dhsPub));
  if (!entry) throw new ProtoError('no_preview', 'Noch keine Vorschau-Schlüssel');
  const iv = rand(12);
  const ct = await aesEncrypt(entry[1], iv, concat(s.ad, te.encode('preview|' + tag)), pad(payload, entry[1]));
  return b64(concat(s.dhsPub, iv, ct));
}
export async function openPreview(s, b64pkt, tag) {
  const pkt = unb64(b64pkt);
  const chain = b64(pkt.slice(0, 32));
  const entry = s.previewKeys.find((e) => e[0] === chain);
  if (!entry) throw new ProtoError('no_preview', 'Keine Vorschau-Schlüssel');
  const plain = await aesDecrypt(entry[1], pkt.slice(32, 44), concat(s.ad, te.encode('preview|' + tag)), pkt.slice(44));
  return unpad(plain, entry[1]);
}
