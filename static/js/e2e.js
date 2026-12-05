// Ratchet-Protokoll v2 im Web-Client: Gerät, Prekeys, Sitzungen, Senden/Empfangen (Netzwerk + Speicher um ratchet.js).
import * as R from './ratchet.js';
import * as store from './store.js';
import { api } from './api.js';
import { S } from './state.js';
import { sealBlob, openBlob } from './keystash.js';

const te = new TextEncoder(), td = new TextDecoder();
export const e2eAvailable = () => !!(S.ik && S.me?.ik_sig && S.dev);

// ---------------------------------------------------------------- Serialisierung (Uint8Array <-> JSON)
const ser = (o) => JSON.stringify(o, (_, v) => (v instanceof Uint8Array ? { $: R.b64(v) } : v));
const deser = (t) => JSON.parse(t, (_, v) => (v && typeof v === 'object' && typeof v.$ === 'string' && Object.keys(v).length === 1 ? R.unb64(v.$) : v));
async function put(label, obj) { await store.put('e2e', `${S.me.id}:${label}`, await sealBlob(label, ser(obj))); }
async function get(label) {
  const rec = await store.get('e2e', `${S.me.id}:${label}`).catch(() => null);
  const t = await openBlob(label, rec);
  return t ? deser(t) : null;
}
const del = (label) => store.del('e2e', `${S.me.id}:${label}`).catch(() => {});

// pro Schlüssel eine Warteschlange: Ratchet-Operationen dürfen sich nie überlappen
const chains = new Map();
function locked(key, fn) {
  const prev = chains.get(key) || Promise.resolve();
  const next = prev.catch(() => {}).then(fn);
  chains.set(key, next);
  next.finally(() => { if (chains.get(key) === next) chains.delete(key); }).catch(() => {});
  return next;
}

// ---------------------------------------------------------------- Identität v2 (Ed25519 + X25519)
/** Identität aus dem Klartext-Backup/QR-Paket ({ik:{sig,dh}}) übernehmen und lokal ablegen. */
export async function saveIkFromIdentity(identity) {
  if (!identity?.ik) return false;
  const sigSeed = R.unb64(identity.ik.sig), dhPriv = R.unb64(identity.ik.dh);
  const ik = await ikFromSecrets(sigSeed, dhPriv);
  await put('ik', ik);
  S.ik = ik;
  return true;
}
async function ikFromSecrets(sigSeed, dhPriv) {
  const { ed25519, x25519 } = await import('./vendor/vela-noble.js');
  const sigPub = ed25519.getPublicKey(sigSeed), dhPub = x25519.getPublicKey(dhPriv);
  return { sigSeed, sigPub, dhPriv, dhPub, bind: ed25519.sign(R.concat(te.encode('vela-ik-bind-v1'), dhPub), sigSeed) };
}
export const ikToIdentityFields = (ik) => ({ sig: R.b64(ik.sigSeed), dh: R.b64(ik.dhPriv) });
export function newIk() { return R.newIdentity(); }
export async function loadIk() { S.ik = await get('ik'); return S.ik; }
export async function storeIk(ik) { await put('ik', ik); S.ik = ik; }

/** Identität beim Server hinterlegen (neues Konto oder Migration). */
export async function uploadIdentity(ik, code = '') {
  await api('/keys/identity', { method: 'PUT', body: { ik_sig: R.b64(ik.sigPub), ik_dh: R.b64(ik.dhPub), ik_bind: R.b64(ik.bind), code } });
  S.me.ik_sig = R.b64(ik.sigPub); S.me.ik_dh = R.b64(ik.dhPub);
}

// ---------------------------------------------------------------- Gerät + Prekeys
const SPK_ROTATE_MS = 7 * 86_400_000, SPK_KEEP_MS = 30 * 86_400_000;
const signed = (k) => ({ id: k.id, pub: R.b64(k.pub), sig: R.b64(k.sig) });

export async function ensureDevice() {
  if (!S.ik || !S.me?.ik_sig) return false;
  if (S.me.ik_sig !== R.b64(S.ik.sigPub)) return false; // lokale Identität passt nicht zum Konto
  let dev = await get('device');
  if (dev && S.me.device_id === dev.id) { S.dev = dev; return true; }
  if (dev) {
    try { await api('/devices/bind', { method: 'POST', body: { device_id: dev.id } }); S.me.device_id = dev.id; S.dev = dev; return true; } catch { /* neu registrieren */ }
  }
  const spk = R.newSignedPrekey(S.ik, 1), pq = R.newPqPrekey(S.ik, 1), opks = R.newOneTimePrekeys(1, 50);
  const res = await api('/devices', { method: 'POST', body: { spk: signed(spk), pq: signed(pq), opks: opks.map((o) => ({ id: o.id, pub: R.b64(o.pub) })) } });
  dev = { id: res.device_id, spks: [{ ...spk, created: Date.now() }], pqs: [{ ...pq, created: Date.now() }], opks, nextOpk: 51, nextId: 2 };
  await put('device', dev);
  S.me.device_id = dev.id; S.dev = dev;
  return true;
}

/** Wird beim Start und nach Verbindungsaufbau aufgerufen: Einmal-Prekeys auffüllen, Signed-Prekeys rotieren. */
export async function maintainPrekeys() {
  if (!S.dev) return;
  const dev = S.dev;
  const body = { opks: [] };
  const now = Date.now();
  const cur = dev.spks[dev.spks.length - 1];
  if (now - cur.created > SPK_ROTATE_MS) {
    const spk = R.newSignedPrekey(S.ik, dev.nextId++), pq = R.newPqPrekey(S.ik, dev.nextId++);
    dev.spks.push({ ...spk, created: now }); dev.pqs.push({ ...pq, created: now });
    body.spk = signed(spk); body.pq = signed(pq);
  }
  dev.spks = dev.spks.filter((k, i, a) => i === a.length - 1 || now - k.created < SPK_KEEP_MS);
  dev.pqs = dev.pqs.filter((k, i, a) => i === a.length - 1 || now - k.created < SPK_KEEP_MS);
  if (dev.opks.length < 20) {
    const fresh = R.newOneTimePrekeys(dev.nextOpk, 50);
    dev.nextOpk += 50; dev.opks.push(...fresh);
    body.opks = fresh.map((o) => ({ id: o.id, pub: R.b64(o.pub) }));
  }
  if (!body.spk && !body.opks.length) return;
  await put('device', dev);
  try { await api('/devices/me/prekeys', { method: 'PUT', body }); } catch { /* beim nächsten Start erneut */ }
}

// ---------------------------------------------------------------- Identitäten der Kontakte (Pin)
export class KeyChanged extends Error {
  constructor(uid, name) { super(`Der Sicherheitsschlüssel von ${name || 'diesem Kontakt'} hat sich geändert.`); this.code = 'ik_changed'; this.uid = uid; }
}
function idOf(uid) {
  if (uid === S.me.id) return { sig: S.me.ik_sig, dh: S.me.ik_dh, bind: S.me.ik_bind, name: 'Du' };
  const c = S.contacts.get(uid);
  return c?.ik_sig ? { sig: c.ik_sig, dh: c.ik_dh, bind: c.ik_bind, name: c.username } : null;
}
async function pinnedIdentity(uid) {
  const id = idOf(uid);
  if (!id) throw new R.ProtoError('no_identity', 'Kontakt hat noch keine Ratchet-Schlüssel (App aktualisieren)');
  const sig = R.unb64(id.sig), dh = R.unb64(id.dh);
  R.verifyIdentityBinding(sig, dh, R.unb64(id.bind));
  if (uid !== S.me.id) {
    const key = 'ikpin:' + uid;
    const pin = await get(key);
    if (!pin) await put(key, { sig: id.sig, dh: id.dh });
    else if (pin.sig !== id.sig || pin.dh !== id.dh) throw new KeyChanged(uid, id.name);
  }
  return { sig, dh };
}
export async function acceptIkChange(uid) { const id = idOf(uid); if (id) await put('ikpin:' + uid, { sig: id.sig, dh: id.dh }); await dropSessions(uid); }

// ---------------------------------------------------------------- Sitzungen
const skey = (user, dev) => `sess:${user}:${dev}`;
async function loadSessions(user, dev) { return (await get(skey(user, dev))) || []; }
async function saveSessions(user, dev, list) { await put(skey(user, dev), list.slice(0, 3)); }
export async function dropSessions(user) {
  const list = await api(`/devices/list/${user}`).catch(() => ({ devices: [] }));
  for (const d of list.devices) await del(skey(user, d.id));
}
const meCtx = () => ({ user: S.me.id, dev: S.dev.id, ik: S.ik });

async function devicesOf(uid) { return (await api(`/devices/list/${uid}`)).devices; }

/** Stellt sicher, dass für jedes Gerät eine Sitzung existiert (holt Bundles, startet PQXDH). */
async function sessionsFor(uid, devs) {
  const out = new Map();
  const missing = [];
  for (const d of devs) {
    const l = await loadSessions(uid, d.id);
    if (l.length) out.set(d.id, l); else missing.push(d.id);
  }
  if (missing.length) {
    const peerIk = await pinnedIdentity(uid);
    const res = await api(`/keys/bundles/${uid}?only=${missing.join(',')}`);
    for (const dev of res.devices) {
      const bundle = R.verifyDeviceBundle(peerIk.sig, dev);
      const st = R.initiate(meCtx(), { user: uid, dev: dev.id, ikDh: peerIk.dh, bundle });
      out.set(dev.id, [st]);
    }
  }
  return out;
}

/**
 * Verschlüsselt für alle Geräte des Empfängers (und die eigenen anderen Geräte).
 * @returns {Promise<string>} Umschlag-JSON {v:2, d, e:{Gerät: Paket}}
 */
export async function sealDm({ id, to, payload, viewOnce = false }) {
  const bytes = te.encode(JSON.stringify(payload));
  return locked('seal', async () => {
    const theirs = (await devicesOf(to)).filter((d) => !viewOnce || d.platform === 'android');
    if (!theirs.length) throw new R.ProtoError('no_devices', viewOnce ? 'Der Empfänger hat kein Android-Gerät – Einmalansicht nicht möglich.' : 'Der Empfänger hat noch keine Ratchet-Geräte.');
    const mine = viewOnce ? [] : (await devicesOf(S.me.id)).filter((d) => d.id !== S.dev.id);
    const e = {};
    for (const [uid, devs] of [[to, theirs], [S.me.id, mine]]) {
      if (!devs.length) continue;
      const sess = await sessionsFor(uid, devs);
      for (const d of devs) {
        const list = sess.get(d.id);
        if (!list) continue; // Gerät ist zwischenzeitlich verschwunden
        const pkt = await R.encrypt(list[0], bytes, id);
        await saveSessions(uid, d.id, list);
        e[d.id] = R.b64(pkt);
      }
    }
    return JSON.stringify({ v: 2, d: S.dev.id, e });
  });
}

/** Entschlüsselt eine Nachricht für dieses Gerät. Jede Nachricht lässt sich nur EINMAL öffnen – der Aufrufer cached das Ergebnis. */
export async function openDm({ envelope, id, from }) {
  const env = typeof envelope === 'string' ? JSON.parse(envelope) : envelope;
  const mine = env.e?.[S.dev?.id];
  if (!mine) throw new R.ProtoError('not_for_device', 'Für dieses Gerät nicht verschlüsselt (vor der Anmeldung dieses Geräts gesendet).');
  const peerDev = env.d;
  return locked(`open:${from}:${peerDev}`, async () => {
    const parsed = R.parsePacket(R.unb64(mine));
    let list = await loadSessions(from, peerDev);
    let result = null, usedIndex = -1;
    if (parsed.type === 3) {
      const i = list.findIndex((s) => R.b64(s.base) === R.b64(parsed.pre.ek));
      if (i >= 0) { try { result = await R.decrypt(list[i], parsed, id); usedIndex = i; } catch { /* unten */ } }
      if (!result) {
        const peerIk = await pinnedIdentity(from);
        if (R.b64(parsed.pre.ik) !== R.b64(peerIk.dh)) throw new R.ProtoError('identity', 'Absender-Identität passt nicht zum Kontakt');
        const dev = S.dev;
        const spk = dev.spks.find((k) => k.id === parsed.pre.spkId), pq = dev.pqs.find((k) => k.id === parsed.pre.pqId);
        const opk = parsed.pre.opkId ? dev.opks.find((k) => k.id === parsed.pre.opkId) : null;
        if (!spk || !pq || (parsed.pre.opkId && !opk)) throw new R.ProtoError('no_prekey', 'Prekey nicht mehr vorhanden – Absender muss neu verbinden');
        const st = R.accept(meCtx(), { spk, pq, opk }, { user: from, dev: peerDev, ikDh: peerIk.dh }, parsed.pre);
        result = await R.decrypt(st, parsed, id);
        list = [result.state, ...list];
        usedIndex = 0;
        if (opk) { dev.opks = dev.opks.filter((k) => k.id !== opk.id); await put('device', dev); }
      }
    } else {
      for (let i = 0; i < list.length && !result; i++) {
        try { result = await R.decrypt(list[i], parsed, id); usedIndex = i; } catch { /* nächste Sitzung */ }
      }
    }
    if (!result) throw new R.ProtoError('decrypt', 'Entschlüsselung fehlgeschlagen (Sitzung zurücksetzen nötig)');
    list[usedIndex] = result.state;
    if (usedIndex > 0) list.unshift(list.splice(usedIndex, 1)[0]);
    await saveSessions(from, peerDev, list);
    return JSON.parse(td.decode(result.payload));
  });
}

/** Sitzung zu einem Gerät verwerfen (nach einem Entschlüsselungsfehler), damit die nächste Nachricht neu startet. */
export async function resetSession(user, dev) { await del(skey(user, dev)); }

// ---------------------------------------------------------------- Live-Typing
export async function sealPreviewFor(to, text) {
  const devs = (await devicesOf(to)).filter((d) => d.platform === 'android' || d.platform === 'web');
  const p = {};
  for (const d of devs) {
    const list = await loadSessions(to, d.id);
    if (!list.length || !list[0].previewKeys.length) continue;
    try { p[d.id] = await R.sealPreview(list[0], te.encode(JSON.stringify({ t: 'draft', body: text })), 'live'); } catch { /* noch keine Schlüssel */ }
  }
  return Object.keys(p).length ? JSON.stringify({ v: 2, d: S.dev.id, p }) : null;
}
export async function openPreviewFrom(from, preview) {
  const env = JSON.parse(preview);
  const mine = env.p?.[S.dev?.id];
  if (!mine) return null;
  const list = await loadSessions(from, env.d);
  for (const s of list) {
    try { return JSON.parse(td.decode(await R.openPreview(s, mine, 'live'))); } catch { /* nächste */ }
  }
  return null;
}

export const isV2Envelope = (e) => { try { return (typeof e === 'string' ? JSON.parse(e) : e)?.v === 2; } catch { return false; } };
export async function peerSupportsV2(uid) { return !!idOf(uid)?.sig; }
