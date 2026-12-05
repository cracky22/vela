// node tests/ratchet.test.mjs  – prüft PQXDH + Double Ratchet + Padding und schreibt tests/vectors.json
import assert from 'node:assert/strict';
import fs from 'node:fs';
import * as R from '../static/js/ratchet.js';

const A = { user: 'a'.repeat(32), dev: '1'.repeat(16), ik: R.newIdentity() };
const B = { user: 'b'.repeat(32), dev: '2'.repeat(16), ik: R.newIdentity() };
const bSpk = R.newSignedPrekey(B.ik, 7), bPq = R.newPqPrekey(B.ik, 9), bOpks = R.newOneTimePrekeys(100, 3);
const bundle = {
  spk: { id: bSpk.id, pub: R.b64(bSpk.pub), sig: R.b64(bSpk.sig) }, pq: { id: bPq.id, pub: R.b64(bPq.pub), sig: R.b64(bPq.sig) },
  opk: { id: bOpks[0].id, pub: R.b64(bOpks[0].pub) },
};
R.verifyIdentityBinding(B.ik.sigPub, B.ik.dhPub, B.ik.bind);
const vb = R.verifyDeviceBundle(B.ik.sigPub, bundle);
// manipuliertes Bundle muss scheitern
assert.throws(() => R.verifyDeviceBundle(A.ik.sigPub, bundle), /ungültig/);

const te = new TextEncoder(), td = new TextDecoder();
let sa = R.initiate(A, { user: B.user, dev: B.dev, ikDh: B.ik.dhPub, bundle: vb });
const p1 = await R.encrypt(sa, te.encode('hallo bob'), 'm1');
const p2 = await R.encrypt(sa, te.encode('zweite'), 'm2');
const p3 = await R.encrypt(sa, te.encode('dritte'), 'm3');
assert.equal(p1[0], 3);  // Prekey-Nachrichten, solange keine Antwort da ist

// Bob: Reihenfolge vertauscht (3,1,2)
const pre = R.parsePacket(p3).pre;
assert.equal(pre.opkId, 100);
let sb = R.accept({ user: B.user, dev: B.dev, ik: B.ik }, { spk: bSpk, pq: bPq, opk: bOpks[0] }, { user: A.user, dev: A.dev, ikDh: A.ik.dhPub }, pre);
let r = await R.decrypt(sb, R.parsePacket(p3), 'm3'); sb = r.state; assert.equal(td.decode(r.payload), 'dritte');
r = await R.decrypt(sb, R.parsePacket(p1), 'm1'); sb = r.state; assert.equal(td.decode(r.payload), 'hallo bob');
r = await R.decrypt(sb, R.parsePacket(p2), 'm2'); sb = r.state; assert.equal(td.decode(r.payload), 'zweite');
// Replay desselben Pakets scheitert (Schlüssel verbraucht)
await assert.rejects(R.decrypt(sb, R.parsePacket(p1), 'm1'), /fehlgeschlagen/);
// falsche Nachrichten-ID scheitert (AAD-Bindung)
await assert.rejects(R.decrypt(sb, R.parsePacket(await R.encrypt(structuredClone(sa), te.encode('x'), 'm4')), 'andere-id'));

// Antwort von Bob -> Alice (DH-Ratchet)
const q1 = await R.encrypt(sb, te.encode('hi alice'), 'r1');
assert.equal(q1[0], 2);
r = await R.decrypt(sa, R.parsePacket(q1), 'r1'); sa = r.state; assert.equal(td.decode(r.payload), 'hi alice');
assert.ok(sa.ready);
const p4 = await R.encrypt(sa, te.encode('wieder alice'), 'm5');
assert.equal(p4[0], 2);
r = await R.decrypt(sb, R.parsePacket(p4), 'm5'); sb = r.state; assert.equal(td.decode(r.payload), 'wieder alice');

// Forward Secrecy: alter Schlüssel ist weg – Zustand enthält keinen Kettenschlüssel der Vergangenheit
const old = structuredClone(sb);
for (let i = 0; i < 5; i++) { const pk = await R.encrypt(sa, te.encode('n' + i), 'x' + i); r = await R.decrypt(sb, R.parsePacket(pk), 'x' + i); sb = r.state; }
assert.notDeepEqual(old.ckr, sb.ckr);

// Vorschau
const pv = await R.sealPreview(sa, te.encode('tippt …'), 'live');
assert.equal(td.decode(await R.openPreview(sb, pv, 'live')), 'tippt …');

// Padding: Größenstufen, Layout aus dem Schlüssel, Rundlauf
const sizes = new Set();
for (let i = 0; i < 40; i++) {
  const pk = await R.encrypt(sa, te.encode('a'.repeat(10 + i)), 'p' + i);
  sizes.add(pk.length);
  r = await R.decrypt(sb, R.parsePacket(pk), 'p' + i); sb = r.state;
  assert.equal(td.decode(r.payload), 'a'.repeat(10 + i));
}
assert.ok(sizes.size <= 4, 'Paketgrößen müssen in wenigen Stufen liegen, gefunden: ' + [...sizes]);
assert.equal(R.padmeLen(1000000) >= 1000000 && R.padmeLen(1000000) <= 1125000, true);
const pk = R.rand(32);
assert.equal(R.unpad(R.pad(te.encode('xyz'), pk), pk).length, 3);

// Manipulation
const bad = await R.encrypt(sa, te.encode('echt'), 'z1'); bad[bad.length - 3] ^= 1;
await assert.rejects(R.decrypt(sb, R.parsePacket(bad), 'z1'));
// Zu viele übersprungene
const far = structuredClone(sa); for (let i = 0; i < 1500; i++) await R.encrypt(far, te.encode('s'), 's' + i);
await assert.rejects(R.decrypt(sb, R.parsePacket(await R.encrypt(far, te.encode('s'), 'sx')), 'sx'), /übersprungene/);

console.log('Paketgrößen bei kurzen Nachrichten:', [...sizes].sort((a, b) => a - b).join(', '), '| Prekey-Paket:', p1.length, 'Byte');

// ---- Vektoren für die Kotlin-Tests
const mk = (id, user, dev, ik) => ({ id, user, dev, sigSeed: R.b64(ik.sigSeed), sigPub: R.b64(ik.sigPub), dhPriv: R.b64(ik.dhPriv), dhPub: R.b64(ik.dhPub), bind: R.b64(ik.bind) });
let va = R.initiate(A, { user: B.user, dev: B.dev, ikDh: B.ik.dhPub, bundle: vb });
const v1 = await R.encrypt(va, te.encode('Hallo Kotlin äöü'), 'vec-1');
const v2 = await R.encrypt(va, te.encode('x'.repeat(300)), 'vec-2');
let vb2 = R.accept({ user: B.user, dev: B.dev, ik: B.ik }, { spk: bSpk, pq: bPq, opk: bOpks[0] }, { user: A.user, dev: A.dev, ikDh: A.ik.dhPub }, R.parsePacket(v1).pre);
r = await R.decrypt(vb2, R.parsePacket(v1), 'vec-1'); vb2 = r.state;
const rep = await R.encrypt(vb2, te.encode('Antwort von Bob'), 'vec-3');
const pv2 = await R.sealPreview(vb2, te.encode('live'), 'vec');
fs.writeFileSync(new URL('./vectors.json', import.meta.url), JSON.stringify({
  note: 'Von static/js/ratchet.js erzeugt. Kotlin muss Bob die Pakete entschlüsseln und Alice die Antwort.',
  alice: mk('a', A.user, A.dev, A.ik), bob: mk('b', B.user, B.dev, B.ik),
  bobPrekeys: { spk: { id: bSpk.id, priv: R.b64(bSpk.priv), pub: R.b64(bSpk.pub), sig: R.b64(bSpk.sig) }, pq: { id: bPq.id, priv: R.b64(bPq.priv), pub: R.b64(bPq.pub), sig: R.b64(bPq.sig) }, opk: { id: bOpks[0].id, priv: R.b64(bOpks[0].priv), pub: R.b64(bOpks[0].pub) } },
  aliceToBob: [{ id: 'vec-1', packet: R.b64(v1), text: 'Hallo Kotlin äöü' }, { id: 'vec-2', packet: R.b64(v2), text: 'x'.repeat(300) }],
  bobToAlice: [{ id: 'vec-3', packet: R.b64(rep), text: 'Antwort von Bob' }],
  preview: { packet: pv2, tag: 'vec', text: 'live' },
  padme: [[1000, R.padmeLen(1000)], [123456, R.padmeLen(123456)], [5000000, R.padmeLen(5000000)]],
}, null, 1));
console.log('OK – alle Protokolltests bestanden, vectors.json geschrieben');
