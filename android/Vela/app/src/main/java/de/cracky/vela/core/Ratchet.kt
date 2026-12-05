package de.cracky.vela.core

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.math.ec.rfc7748.X25519
import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ProtoError(val code: String, msg: String) : Exception(msg)

/**
 * Vela-Protokoll v2 (siehe SPEC-v2.md) – Kotlin-Gegenstück zu static/js/ratchet.js.
 * PQXDH (X25519 + ML-KEM-768, Ed25519-signierte Prekeys) + Double Ratchet (HKDF-SHA-256, AES-256-GCM) + Padding.
 * Reine Protokolllogik; Speicher und Netzwerk liegen in E2e.kt.
 */
object Ratchet {
    private val rng = SecureRandom()
    private val CTX_BIND = "vela-ik-bind-v1".toByteArray()
    private val CTX_SPK = "vela-spk-v1".toByteArray()
    private val CTX_PQ = "vela-pqspk-v1".toByteArray()
    private val KEM = MLKEMParameters.ml_kem_768
    const val KEM_PUB = 1184
    const val KEM_CT = 1088
    private const val HEADER_LEN = 40
    private const val T_NORMAL = 2
    private const val T_PREKEY = 3
    private const val MAX_SKIP = 1000
    private const val MAX_STORED_SKIPPED = 2000

    fun rand(n: Int) = ByteArray(n).also { rng.nextBytes(it) }
    fun u32(n: Long) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    fun rdU32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 255) shl 24) or ((b[o + 1].toLong() and 255) shl 16) or ((b[o + 2].toLong() and 255) shl 8) or (b[o + 3].toLong() and 255)
    fun cat(vararg p: ByteArray): ByteArray {
        val out = ByteArray(p.sumOf { it.size }); var o = 0
        for (x in p) { System.arraycopy(x, 0, out, o, x.size); o += x.size }
        return out
    }
    fun hex(h: String): ByteArray = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun b64(b: ByteArray): String = java.util.Base64.getEncoder().encodeToString(b)
    private fun unb64(s: String): ByteArray = java.util.Base64.getDecoder().decode(s)
    private fun eq(a: ByteArray?, b: ByteArray?) = a != null && b != null && a.contentEquals(b)

    // ------------------------------------------------------------ Primitive
    fun hkdf(ikm: ByteArray, salt: ByteArray?, info: String, len: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info.toByteArray()))
        return ByteArray(len).also { g.generateBytes(it, 0, len) }
    }
    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256"); m.init(SecretKeySpec(key, "HmacSHA256")); return m.doFinal(data)
    }
    fun x25519Priv(): ByteArray = rand(32).also { it[0] = (it[0].toInt() and 248).toByte(); it[31] = ((it[31].toInt() and 127) or 64).toByte() }
    fun x25519Pub(priv: ByteArray) = ByteArray(32).also { X25519.scalarMultBase(priv, 0, it, 0) }
    private fun dh(priv: ByteArray, pub: ByteArray) = ByteArray(32).also {
        if (!X25519.calculateAgreement(priv, 0, pub, 0, it, 0)) throw ProtoError("dh", "Ungültiger DH-Wert")
    }
    fun edPub(seed: ByteArray) = ByteArray(32).also { Ed25519.generatePublicKey(seed, 0, it, 0) }
    fun edSign(seed: ByteArray, msg: ByteArray) = ByteArray(64).also { Ed25519.sign(seed, 0, null, msg, 0, msg.size, it, 0) }
    fun edVerify(pub: ByteArray, msg: ByteArray, sig: ByteArray): Boolean =
        sig.size == 64 && pub.size == 32 && try { Ed25519.verify(sig, 0, pub, 0, null, msg, 0, msg.size) } catch (_: Exception) { false }

    private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(aad)
        return c.doFinal(data)
    }

    // ------------------------------------------------------------ Identität & Prekeys
    class Ik(val sigSeed: ByteArray, val sigPub: ByteArray, val dhPriv: ByteArray, val dhPub: ByteArray, val bind: ByteArray) {
        fun secretsJson(): JSONObject = JSONObject().put("sig", b64(sigSeed)).put("dh", b64(dhPriv))
    }
    fun ikFromSecrets(sigSeed: ByteArray, dhPriv: ByteArray): Ik {
        val dhPub = x25519Pub(dhPriv)
        return Ik(sigSeed, edPub(sigSeed), dhPriv, dhPub, edSign(sigSeed, cat(CTX_BIND, dhPub)))
    }
    fun newIk(): Ik = ikFromSecrets(rand(32), x25519Priv())
    fun ikFromJson(o: JSONObject) = ikFromSecrets(unb64(o.getString("sig")), unb64(o.getString("dh")))

    class SignedKey(val id: Long, val priv: ByteArray, val pub: ByteArray, val sig: ByteArray, val created: Long = System.currentTimeMillis()) {
        fun publicJson(): JSONObject = JSONObject().put("id", id).put("pub", b64(pub)).put("sig", b64(sig))
        fun toJson(): JSONObject = JSONObject().put("id", id).put("priv", b64(priv)).put("pub", b64(pub)).put("sig", b64(sig)).put("created", created)
        companion object {
            fun from(o: JSONObject) = SignedKey(o.getLong("id"), unb64(o.getString("priv")), unb64(o.getString("pub")), unb64(o.getString("sig")), o.optLong("created"))
        }
    }
    class OneTime(val id: Long, val priv: ByteArray, val pub: ByteArray) {
        fun toJson(): JSONObject = JSONObject().put("id", id).put("priv", b64(priv)).put("pub", b64(pub))
        companion object { fun from(o: JSONObject) = OneTime(o.getLong("id"), unb64(o.getString("priv")), unb64(o.getString("pub"))) }
    }

    fun newSignedPrekey(ik: Ik, id: Long): SignedKey {
        val priv = x25519Priv(); val pub = x25519Pub(priv)
        return SignedKey(id, priv, pub, edSign(ik.sigSeed, cat(CTX_SPK, u32(id), pub)))
    }
    fun newPqPrekey(ik: Ik, id: Long): SignedKey {
        val g = MLKEMKeyPairGenerator(); g.init(MLKEMKeyGenerationParameters(rng, KEM))
        val kp = g.generateKeyPair()
        val pub = (kp.public as MLKEMPublicKeyParameters).encoded
        val priv = (kp.private as MLKEMPrivateKeyParameters).encoded
        return SignedKey(id, priv, pub, edSign(ik.sigSeed, cat(CTX_PQ, u32(id), pub)))
    }
    fun newOneTimePrekeys(start: Long, n: Int) = List(n) { val p = x25519Priv(); OneTime(start + it, p, x25519Pub(p)) }

    class PeerBundle(val spkId: Long, val spkPub: ByteArray, val pqId: Long, val pqPub: ByteArray, val opkId: Long?, val opkPub: ByteArray?)

    fun verifyIdentityBinding(sigPub: ByteArray, dhPub: ByteArray, bind: ByteArray) {
        if (!edVerify(sigPub, cat(CTX_BIND, dhPub), bind)) throw ProtoError("identity", "Identitätsbindung ungültig")
    }
    /** Prüft das Prekey-Bundle eines Geräts (JSON vom Server) gegen die Ed25519-Identität des Kontakts. */
    fun verifyDeviceBundle(sigPub: ByteArray, dev: JSONObject): PeerBundle {
        val spk = dev.getJSONObject("spk"); val pq = dev.getJSONObject("pq")
        val spkId = spk.getLong("id"); val spkPub = unb64(spk.getString("pub"))
        val pqId = pq.getLong("id"); val pqPub = unb64(pq.getString("pub"))
        if (!edVerify(sigPub, cat(CTX_SPK, u32(spkId), spkPub), unb64(spk.getString("sig")))) throw ProtoError("bundle", "Signed-Prekey ungültig signiert")
        if (pqPub.size != KEM_PUB || !edVerify(sigPub, cat(CTX_PQ, u32(pqId), pqPub), unb64(pq.getString("sig")))) throw ProtoError("bundle", "PQ-Prekey ungültig signiert")
        val opk = dev.optJSONObject("opk")
        return PeerBundle(spkId, spkPub, pqId, pqPub, opk?.getLong("id"), opk?.let { unb64(it.getString("pub")) })
    }

    // ------------------------------------------------------------ Padding (Aufbau aus dem Nachrichtenschlüssel abgeleitet)
    private val BUCKETS = intArrayOf(256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536, 131072)
    private fun layout(padKey: ByteArray): Pair<Int, Int> {
        val b = hkdf(padKey, null, "vela-pad-layout-v1", 4)
        return Pair((((b[0].toInt() and 255) shl 8) or (b[1].toInt() and 255)) % 64, (b[2].toInt() and 255) % 4)
    }
    fun paddedSize(n: Int, jit: Int): Int {
        val base = BUCKETS.firstOrNull { it >= n } ?: (((n + 16383) / 16384) * 16384)
        return base + 64 * jit
    }
    fun pad(payload: ByteArray, padKey: ByteArray): ByteArray {
        val (pre, jit) = layout(padKey)
        val out = rand(paddedSize(4 + pre + payload.size, jit))
        System.arraycopy(u32(payload.size.toLong()), 0, out, pre, 4)
        System.arraycopy(payload, 0, out, pre + 4, payload.size)
        return out
    }
    fun unpad(plain: ByteArray, padKey: ByteArray): ByteArray {
        val (pre, _) = layout(padKey)
        if (plain.size < pre + 4) throw ProtoError("padding", "Padding ungültig")
        val len = rdU32(plain, pre)
        if (pre + 4 + len > plain.size) throw ProtoError("padding", "Padding ungültig")
        return plain.copyOfRange(pre + 4, (pre + 4 + len).toInt())
    }
    /** Padmé-Länge für Dateien (≤ 12 % Mehrgröße). */
    fun padmeLen(n: Long): Long {
        if (n < 2) return 2
        val e = 63 - java.lang.Long.numberOfLeadingZeros(n)
        val s = (31 - Integer.numberOfLeadingZeros(e)) + 1
        val unit = 1L shl (e - s)
        return ((n + unit - 1) / unit) * unit
    }

    // ------------------------------------------------------------ Double Ratchet
    class Pending(val ik: ByteArray, val ek: ByteArray, val spkId: Long, val opkId: Long, val pqId: Long, val ct: ByteArray)

    class Session(
        val peerUser: String, val peerDev: String, val ad: ByteArray,
        var rk: ByteArray, var dhsPriv: ByteArray, var dhsPub: ByteArray, var dhr: ByteArray?,
        var cks: ByteArray?, var ckr: ByteArray?, var ns: Long, var nr: Long, var pn: Long,
        val skipped: MutableList<Pair<String, ByteArray>>, val base: ByteArray, var ready: Boolean, val created: Long,
        val previewKeys: MutableList<Pair<String, ByteArray>>, var pending: Pending?,
    ) {
        fun toJson(): JSONObject {
            val o = JSONObject().put("peerUser", peerUser).put("peerDev", peerDev).put("ad", b64(ad)).put("rk", b64(rk))
                .put("dhsPriv", b64(dhsPriv)).put("dhsPub", b64(dhsPub)).put("ns", ns).put("nr", nr).put("pn", pn)
                .put("base", b64(base)).put("ready", ready).put("created", created)
            dhr?.let { o.put("dhr", b64(it)) }; cks?.let { o.put("cks", b64(it)) }; ckr?.let { o.put("ckr", b64(it)) }
            o.put("skipped", JSONArray().also { a -> skipped.forEach { a.put(JSONArray().put(it.first).put(b64(it.second))) } })
            o.put("previewKeys", JSONArray().also { a -> previewKeys.forEach { a.put(JSONArray().put(it.first).put(b64(it.second))) } })
            pending?.let { o.put("pending", JSONObject().put("ik", b64(it.ik)).put("ek", b64(it.ek)).put("spkId", it.spkId).put("opkId", it.opkId).put("pqId", it.pqId).put("ct", b64(it.ct))) }
            return o
        }
        fun copy() = fromJson(toJson())
        companion object {
            private fun pairs(a: JSONArray) = MutableList(a.length()) { a.getJSONArray(it).let { p -> p.getString(0) to unb64(p.getString(1)) } }
            fun fromJson(o: JSONObject) = Session(
                o.getString("peerUser"), o.getString("peerDev"), unb64(o.getString("ad")), unb64(o.getString("rk")),
                unb64(o.getString("dhsPriv")), unb64(o.getString("dhsPub")), o.optString("dhr").takeIf { it.isNotEmpty() }?.let { unb64(it) },
                o.optString("cks").takeIf { it.isNotEmpty() }?.let { unb64(it) }, o.optString("ckr").takeIf { it.isNotEmpty() }?.let { unb64(it) },
                o.getLong("ns"), o.getLong("nr"), o.getLong("pn"), pairs(o.getJSONArray("skipped")), unb64(o.getString("base")),
                o.getBoolean("ready"), o.getLong("created"), pairs(o.getJSONArray("previewKeys")),
                o.optJSONObject("pending")?.let { Pending(unb64(it.getString("ik")), unb64(it.getString("ek")), it.getLong("spkId"), it.getLong("opkId"), it.getLong("pqId"), unb64(it.getString("ct"))) },
            )
        }
    }

    private fun kdfRk(rk: ByteArray, dhOut: ByteArray): Pair<ByteArray, ByteArray> {
        val o = hkdf(dhOut, rk, "vela-dr-rk-v1", 64); return o.copyOfRange(0, 32) to o.copyOfRange(32, 64)
    }
    private fun kdfCk(ck: ByteArray): Pair<ByteArray, ByteArray> = hmac(ck, byteArrayOf(2)) to hmac(ck, byteArrayOf(1)) // (ck', mk)
    private class Mk(val key: ByteArray, val iv: ByteArray, val padKey: ByteArray)
    private fun expandMk(mk: ByteArray): Mk { val o = hkdf(mk, null, "vela-dr-mk-v1", 76); return Mk(o.copyOfRange(0, 32), o.copyOfRange(32, 44), o.copyOfRange(44, 76)) }
    private fun previewKeyOf(rk: ByteArray) = hkdf(rk, null, "vela-preview-v1", 32)

    fun associatedData(aUser: String, aDev: String, aIk: ByteArray, bUser: String, bDev: String, bIk: ByteArray) =
        cat("vela-ad-v1".toByteArray(), hex(aUser), hex(aDev), aIk, hex(bUser), hex(bDev), bIk)

    private val FF32 = ByteArray(32) { 0xFF.toByte() }
    private val ZERO32 = ByteArray(32)

    /** Alice (Initiator) startet eine Sitzung mit einem Gerät von Bob. */
    fun initiate(meUser: String, meDev: String, ik: Ik, peerUser: String, peerDev: String, peerIkDh: ByteArray, b: PeerBundle): Session {
        val ek = x25519Priv(); val ekPub = x25519Pub(ek)
        val dh1 = dh(ik.dhPriv, b.spkPub); val dh2 = dh(ek, peerIkDh); val dh3 = dh(ek, b.spkPub)
        val dh4 = b.opkPub?.let { dh(ek, it) } ?: ByteArray(0)
        val enc = MLKEMGenerator(rng).generateEncapsulated(MLKEMPublicKeyParameters(KEM, b.pqPub))
        val sk = hkdf(cat(FF32, dh1, dh2, dh3, dh4, enc.secret), ZERO32, "vela-pqxdh-v1", 32)
        val ad = associatedData(meUser, meDev, ik.dhPub, peerUser, peerDev, peerIkDh)
        val dhs = x25519Priv(); val dhsPub = x25519Pub(dhs)
        val (rk, cks) = kdfRk(sk, dh(dhs, b.spkPub))
        return Session(
            peerUser, peerDev, ad, rk, dhs, dhsPub, b.spkPub, cks, null, 0, 0, 0, mutableListOf(), ekPub, false, System.currentTimeMillis(),
            mutableListOf(b64(dhsPub) to previewKeyOf(rk)), Pending(ik.dhPub, ekPub, b.spkId, b.opkId ?: 0, b.pqId, enc.encapsulation),
        )
    }

    class PrekeyHeader(val ik: ByteArray, val ek: ByteArray, val spkId: Long, val opkId: Long, val pqId: Long, val ct: ByteArray)
    class Parsed(val type: Int, val pre: PrekeyHeader?, val header: ByteArray, val ct: ByteArray)

    fun parsePacket(p: ByteArray): Parsed {
        when (p.firstOrNull()?.toInt()) {
            T_NORMAL -> {
                if (p.size < 1 + HEADER_LEN + 16) throw ProtoError("packet", "Paket zu kurz")
                return Parsed(T_NORMAL, null, p.copyOfRange(1, 1 + HEADER_LEN), p.copyOfRange(1 + HEADER_LEN, p.size))
            }
            T_PREKEY -> {
                val o = 1 + 32 + 32 + 12 + KEM_CT
                if (p.size < o + HEADER_LEN + 16) throw ProtoError("packet", "Paket zu kurz")
                val pre = PrekeyHeader(p.copyOfRange(1, 33), p.copyOfRange(33, 65), rdU32(p, 65), rdU32(p, 69), rdU32(p, 73), p.copyOfRange(77, 77 + KEM_CT))
                return Parsed(T_PREKEY, pre, p.copyOfRange(o, o + HEADER_LEN), p.copyOfRange(o + HEADER_LEN, p.size))
            }
            else -> throw ProtoError("packet", "Unbekannter Pakettyp")
        }
    }

    /** Bob nimmt eine Prekey-Nachricht an. [opkPriv] ist null, wenn das Paket keinen Einmal-Prekey nutzt. */
    fun accept(meUser: String, meDev: String, ik: Ik, spk: SignedKey, pq: SignedKey, opk: OneTime?, fromUser: String, fromDev: String, fromIkDh: ByteArray, pre: PrekeyHeader): Session {
        val dh1 = dh(spk.priv, pre.ik); val dh2 = dh(ik.dhPriv, pre.ek); val dh3 = dh(spk.priv, pre.ek)
        val dh4 = opk?.let { dh(it.priv, pre.ek) } ?: ByteArray(0)
        val ss = MLKEMExtractor(MLKEMPrivateKeyParameters(KEM, pq.priv)).extractSecret(pre.ct)
        val sk = hkdf(cat(FF32, dh1, dh2, dh3, dh4, ss), ZERO32, "vela-pqxdh-v1", 32)
        val ad = associatedData(fromUser, fromDev, fromIkDh, meUser, meDev, ik.dhPub)
        return Session(fromUser, fromDev, ad, sk, spk.priv, x25519Pub(spk.priv), null, null, null, 0, 0, 0, mutableListOf(), pre.ek, false, System.currentTimeMillis(), mutableListOf(), null)
    }

    private fun skipKeys(s: Session, until: Long) {
        val ck0 = s.ckr ?: return
        if (until - s.nr > MAX_SKIP) throw ProtoError("too_many_skipped", "Zu viele übersprungene Nachrichten")
        var ck = ck0
        while (s.nr < until) {
            val (next, mk) = kdfCk(ck); ck = next
            s.skipped.add((b64(s.dhr!!) + ":" + s.nr) to mk); s.nr++
        }
        s.ckr = ck
        while (s.skipped.size > MAX_STORED_SKIPPED) s.skipped.removeAt(0)
    }
    private fun rememberPreview(s: Session, chainPub: ByteArray, rk: ByteArray) {
        s.previewKeys.add(b64(chainPub) to previewKeyOf(rk)); while (s.previewKeys.size > 6) s.previewKeys.removeAt(0)
    }
    private fun dhStep(s: Session, headerDh: ByteArray) {
        s.pn = s.ns; s.ns = 0; s.nr = 0; s.dhr = headerDh
        val (rk1, ckr) = kdfRk(s.rk, dh(s.dhsPriv, headerDh)); s.rk = rk1; s.ckr = ckr
        rememberPreview(s, headerDh, s.rk)
        s.dhsPriv = x25519Priv(); s.dhsPub = x25519Pub(s.dhsPriv)
        val (rk2, cks) = kdfRk(s.rk, dh(s.dhsPriv, headerDh)); s.rk = rk2; s.cks = cks
        rememberPreview(s, s.dhsPub, s.rk)
    }
    private fun aadOf(s: Session, header: ByteArray, msgId: String) = cat(s.ad, header, msgId.toByteArray())

    /** Verschlüsselt Nutzdaten; verändert [s] (der Aufrufer speichert danach). */
    fun encrypt(s: Session, payload: ByteArray, msgId: String): ByteArray {
        val ck = s.cks ?: throw ProtoError("no_chain", "Sitzung kann noch nicht senden")
        val (next, mk) = kdfCk(ck); s.cks = next
        val header = cat(s.dhsPub, u32(s.pn), u32(s.ns)); s.ns++
        val k = expandMk(mk)
        val ct = gcm(Cipher.ENCRYPT_MODE, k.key, k.iv, aadOf(s, header, msgId), pad(payload, k.padKey))
        mk.fill(0.toByte())
        val p = s.pending
        return if (p != null && !s.ready) cat(byteArrayOf(T_PREKEY.toByte()), p.ik, p.ek, u32(p.spkId), u32(p.opkId), u32(p.pqId), p.ct, header, ct)
        else cat(byteArrayOf(T_NORMAL.toByte()), header, ct)
    }

    /** Entschlüsselt auf einer Kopie; bei Fehlern bleibt [state] unverändert. */
    fun decrypt(state: Session, parsed: Parsed, msgId: String): Pair<Session, ByteArray> {
        val s = state.copy()
        val dhPub = parsed.header.copyOfRange(0, 32); val pn = rdU32(parsed.header, 32); val n = rdU32(parsed.header, 36)
        var mk: ByteArray? = null
        val key = b64(dhPub) + ":" + n
        val i = s.skipped.indexOfFirst { it.first == key }
        if (i >= 0) mk = s.skipped.removeAt(i).second
        if (mk == null) {
            if (s.dhr == null || !eq(dhPub, s.dhr)) { skipKeys(s, pn); dhStep(s, dhPub) }
            skipKeys(s, n)
            val (next, k) = kdfCk(s.ckr ?: throw ProtoError("no_chain", "Keine Empfangskette"))
            s.ckr = next; s.nr++; mk = k
        }
        val k = expandMk(mk)
        val plain = try { gcm(Cipher.DECRYPT_MODE, k.key, k.iv, aadOf(s, parsed.header, msgId), parsed.ct) } catch (e: Exception) { throw ProtoError("decrypt", "Entschlüsselung fehlgeschlagen") }
        s.ready = true; s.pending = null
        return s to unpad(plain, k.padKey)
    }

    // ------------------------------------------------------------ Live-Typing-Vorschau
    fun sealPreview(s: Session, payload: ByteArray, tag: String): String {
        val e = s.previewKeys.firstOrNull { it.first == b64(s.dhsPub) } ?: throw ProtoError("no_preview", "Noch keine Vorschau-Schlüssel")
        val iv = rand(12)
        val ct = gcm(Cipher.ENCRYPT_MODE, e.second, iv, cat(s.ad, "preview|$tag".toByteArray()), pad(payload, e.second))
        return b64(cat(s.dhsPub, iv, ct))
    }
    fun openPreview(s: Session, packet: String, tag: String): ByteArray {
        val p = unb64(packet)
        val chain = b64(p.copyOfRange(0, 32))
        val e = s.previewKeys.firstOrNull { it.first == chain } ?: throw ProtoError("no_preview", "Keine Vorschau-Schlüssel")
        val plain = gcm(Cipher.DECRYPT_MODE, e.second, p.copyOfRange(32, 44), cat(s.ad, "preview|$tag".toByteArray()), p.copyOfRange(44, p.size))
        return unpad(plain, e.second)
    }
}
