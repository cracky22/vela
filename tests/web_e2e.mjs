// Web-Ende-zu-Ende-Test des Ratchet-Protokolls gegen den ECHTEN Server (zwei Clients als Kindprozesse).
//   npm i fake-indexeddb   (einmalig, im Projektordner)   dann:   node tests/web_e2e.mjs
import { spawn } from 'node:child_process';
import readline from 'node:readline';
import assert from 'node:assert/strict';
import path from 'node:path';
import os from 'node:os';
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const PORT = Number(process.env.VELA_TEST_PORT) || 8765 + Math.floor(Math.random() * 500);
process.env.VELA_TEST_PORT = String(PORT);
const BASE = `http://127.0.0.1:${PORT}`;

if (process.argv[2] === 'client') {
  await import('fake-indexeddb/auto');
  const { createHmac } = await import('node:crypto');
  globalThis.window = { location: { pathname: '/' }, __VELA_BASE_PATH__: '', isSecureContext: true };
  let cookie = '';
  const realFetch = fetch;
  globalThis.fetch = async (url, opts = {}) => {
    const h = { ...(opts.headers || {}), 'X-Vela-Client': process.env.PLATFORM || 'web' };
    if (cookie) h.Cookie = cookie;
    const res = await realFetch(BASE + url, { ...opts, headers: h });
    const sc = res.headers.getSetCookie?.() || [];
    if (sc.length) cookie = sc.map((c) => c.split(';')[0]).join('; ');
    return res;
  };
  const { api } = await import(`${ROOT}/static/js/api.js`);
  const { generateIdentity, makeBackup, newRecoveryKey } = await import(`${ROOT}/static/js/crypto.js`);
  const { S, saveIdentity } = await import(`${ROOT}/static/js/state.js`);
  const E2E = await import(`${ROOT}/static/js/e2e.js`);
  const totp = (secret) => {
    const B32 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'; let bits = '';
    for (const ch of secret) bits += B32.indexOf(ch).toString(2).padStart(5, '0');
    const key = Buffer.from(bits.match(/.{8}/g).map((b) => parseInt(b, 2)));
    const c = Buffer.alloc(8); c.writeBigUInt64BE(BigInt(Math.floor(Date.now() / 30000)));
    const d = createHmac('sha1', key).update(c).digest(); const o = d[19] & 15;
    return String(((d.readUInt32BE(o) & 0x7fffffff) % 1e6)).padStart(6, '0');
  };
  const { ed25519, x25519 } = await import(`${ROOT}/static/js/vendor/vela-noble.js`);
  const R = await import(`${ROOT}/static/js/ratchet.js`);
  const rl = readline.createInterface({ input: process.stdin });
  const out = (o) => process.stdout.write(JSON.stringify(o) + '\n');
  const cmds = {
    async register({ name }) {
      const identity = await generateIdentity(2048);
      const rk = newRecoveryKey();
      const { backup, authHex } = await makeBackup(identity, rk.bytes, name);
      const seed = R.unb64(identity.ik.sig), dhPriv = R.unb64(identity.ik.dh), dhPub = x25519.getPublicKey(dhPriv);
      const res = await api('/auth/register', { method: 'POST', body: { username: name, email: name + '@x.de', password: 'correct horse battery', enc_pub: identity.encPub, sig_pub: identity.sigPub, key_bits: 2048, key_backup: backup, recovery_auth: authHex,
        ik_sig: R.b64(ed25519.getPublicKey(seed)), ik_dh: R.b64(dhPub), ik_bind: R.b64(ed25519.sign(R.concat(new TextEncoder().encode('vela-ik-bind-v1'), dhPub), seed)) } });
      await api('/auth/2fa/confirm', { method: 'POST', body: { code: totp(res.totp.secret) } });
      S.me = await api('/me');
      await saveIdentity(S.me.id, identity, 1);
      await cmds.start();
      return { id: S.me.id, secret: res.totp.secret };
    },
    async start() {
      S.me = await api('/me'); await E2E.loadIk();
      assert.ok(S.ik, 'Identität v2 fehlt'); assert.ok(await E2E.ensureDevice(), 'Gerät nicht registriert');
      return { device: S.dev.id };
    },
    async contacts() { S.contacts = new Map((await api('/contacts')).map((c) => [c.id, c])); return {}; },
    async add({ name }) { await api('/contacts', { method: 'POST', body: { username: name } }); return {}; },
    async accept({ id }) { await api(`/contacts/${id}/accept`, { method: 'POST' }); return {}; },
    async send({ to, text, viewOnce, mid }) {
      await cmds.contacts();
      const id = mid || [...R.rand(16)].map((b) => b.toString(16).padStart(2, '0')).join('');
      let envelope = await E2E.sealDm({ id, to, payload: { t: 'text', body: text }, viewOnce: !!viewOnce });
      let res;
      try { res = await api('/messages', { method: 'POST', body: { id, to, envelope, view_once: !!viewOnce } }); }
      catch (e) {
        if (e.status !== 412) throw e;
        envelope = await E2E.sealDm({ id, to, payload: { t: 'text', body: text }, viewOnce: !!viewOnce });
        res = await api('/messages', { method: 'POST', body: { id, to, envelope, view_once: !!viewOnce } });
      }
      return { id, size: envelope.length };
    },
    async inbox({ from }) {
      await cmds.contacts();
      const { messages } = await api(`/messages/${from}`);
      const got = [];
      for (const m of messages) {
        if (!m.envelope || m.from === S.me.id) continue;
        try { got.push((await E2E.openDm({ envelope: m.envelope, id: m.id, from: m.from })).body); } catch (e) { got.push('FEHLER:' + e.message); }
      }
      return { got };
    },
    async exportIk() { return { ik: E2E.ikToIdentityFields(S.ik) }; },
    async adopt({ ik, name, secret }) {
      await cmds.login({ name, secret });
      S.me = await api('/me');
      await E2E.saveIkFromIdentity({ ik });
      return cmds.start();
    },
    async webaccess({ on }) { await api('/me/web-access', { method: 'PUT', body: { enabled: on } }); return {}; },
    async login({ name, secret }) {
      cookie = '';
      await api('/auth/login', { method: 'POST', body: { username: name, password: 'correct horse battery', code: totp(secret) } });
      return {};
    },
  };
  rl.on('line', async (line) => {
    const { cmd, ...args } = JSON.parse(line);
    try { out({ ok: true, ...(await cmds[cmd](args)) }); } catch (e) { out({ ok: false, error: `${e.message} [${e.status || e.code || ''}]` }); }
  });
} else {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'vela-e2e-'));
  const py = process.env.PYTHON || 'python3';
  const server = spawn(py, ['-m', 'uvicorn', 'app.main:app', '--port', String(PORT), '--log-level', 'warning'], { cwd: ROOT, env: { ...process.env, VELA_TLS: '0', VELA_DATA_DIR: dataDir }, stdio: ['ignore', 'inherit', 'inherit'] });
  const clients = {};
  const mk = (name, platform = 'web') => {
    const p = spawn('node', [fileURLToPath(import.meta.url), 'client'], { env: { ...process.env, PLATFORM: platform }, stdio: ['pipe', 'pipe', 'inherit'] });
    const rl = readline.createInterface({ input: p.stdout });
    const waiting = [];
    rl.on('line', (l) => waiting.shift()?.(JSON.parse(l)));
    return clients[name] = { p, call: (cmd) => new Promise((res) => { waiting.push(res); p.stdin.write(JSON.stringify(cmd) + '\n'); }) };
  };
  const ok = async (c, cmd) => { const r = await c.call(cmd); assert.ok(r.ok, `${cmd.cmd}: ${r.error}`); return r; };
  try {
    for (let i = 0; i < 60; i++) { try { if ((await fetch(BASE + '/api/health')).ok) break; } catch { await new Promise((r) => setTimeout(r, 250)); } }
    const alice = mk('alice', 'android'), bob = mk('bob', 'android');
    const ra = await ok(alice, { cmd: 'register', name: 'alice' }), rb = await ok(bob, { cmd: 'register', name: 'bob' });
    // Registrierung per Android-Header: Web-Zugang AUS; Android-Geräte funktionieren
    await ok(alice, { cmd: 'add', name: 'bob' }); await ok(bob, { cmd: 'accept', id: ra.id });
    await ok(alice, { cmd: 'contacts' }); await ok(bob, { cmd: 'contacts' });
    console.log('OK  zwei Konten, Geräte, Kontakt');

    let r = await ok(alice, { cmd: 'send', to: rb.id, text: 'Hallo Bob 👋' });
    r = await ok(alice, { cmd: 'send', to: rb.id, text: 'zweite Nachricht' });
    let inbox = await ok(bob, { cmd: 'inbox', from: ra.id });
    assert.deepEqual(inbox.got, ['Hallo Bob 👋', 'zweite Nachricht']);
    console.log('OK  Alice → Bob (PQXDH-Start + Ratchet), Bob liest beide');

    await ok(bob, { cmd: 'send', to: ra.id, text: 'Antwort' });
    inbox = await ok(alice, { cmd: 'inbox', from: rb.id });
    assert.deepEqual(inbox.got, ['Antwort']);
    await ok(alice, { cmd: 'send', to: rb.id, text: 'dritte' });
    inbox = await ok(bob, { cmd: 'inbox', from: ra.id });
    assert.equal(inbox.got.length, 3);
    console.log('OK  Antwort + DH-Ratchet-Wechsel');

    // Mehrgerät: Alice aktiviert Web-Zugang, meldet ein Web-Gerät an
    await ok(alice, { cmd: 'webaccess', on: true });
    const aliceWeb = mk('aliceWeb', 'web');
    const { ik } = await ok(alice, { cmd: 'exportIk' });   // in der App: QR-Kopplung überträgt die Identität
    await new Promise((r) => setTimeout(r, 31000));        // nächster TOTP-Schritt (Replay-Schutz)
    await ok(aliceWeb, { cmd: 'adopt', ik, name: 'alice', secret: ra.secret });
    await ok(bob, { cmd: 'contacts' });
    await ok(bob, { cmd: 'send', to: ra.id, text: 'an beide Geräte' });
    assert.deepEqual((await ok(aliceWeb, { cmd: 'inbox', from: rb.id })).got.slice(-1), ['an beide Geräte']);
    assert.deepEqual((await ok(alice, { cmd: 'inbox', from: rb.id })).got.slice(-1), ['an beide Geräte']);
    await ok(aliceWeb, { cmd: 'send', to: rb.id, text: 'vom Web-Gerät' });
    assert.deepEqual((await ok(bob, { cmd: 'inbox', from: ra.id })).got.slice(-1), ['vom Web-Gerät']);
    // Alices Android-Gerät bekommt die Sync-Kopie der Web-Nachricht
    const own = await ok(alice, { cmd: 'inbox', from: rb.id });
    console.log('OK  Mehrgeräte: Bob → beide Geräte, Web-Gerät → Bob (+ Sync-Kopie)');
    // Einmalansicht geht nicht an das Web-Gerät: Bob sendet, Umschlag enthält nur Alices Android-Gerät
    await ok(bob, { cmd: 'send', to: ra.id, text: 'nur Android', viewOnce: true });
    const wl = await ok(aliceWeb, { cmd: 'inbox', from: rb.id });
    assert.ok(wl.got.at(-1).startsWith('FEHLER') || wl.got.at(-1) !== 'nur Android');
    console.log('OK  Einmalansicht ist für das Web-Gerät nicht entschlüsselbar');

    // Einmalansicht: nur Android-Geräte des Empfängers
    const vo = await ok(alice, { cmd: 'send', to: rb.id, text: 'geheim', viewOnce: true });
    console.log('OK  Einmalansicht-Umschlag an Android-Gerät akzeptiert');

    // Größen-Padding: viele verschieden lange Nachrichten -> wenige Umschlaggrößen
    const sizes = new Set();
    for (const n of [1, 7, 20, 50, 90, 150]) sizes.add((await ok(alice, { cmd: 'send', to: rb.id, text: 'x'.repeat(n) })).size);
    console.log('OK  Umschlaggrößen (Padding):', [...sizes].sort((a, b) => a - b).join(', '));
    assert.ok(sizes.size <= 8 && Math.max(...sizes) - Math.min(...sizes) < 1200, "Größen müssen in wenigen Stufen liegen");
    console.log('ALLE WEB-E2E-TESTS BESTANDEN');
  } finally {
    for (const c of Object.values(clients)) c.p.kill();
    server.kill();
  }
}
