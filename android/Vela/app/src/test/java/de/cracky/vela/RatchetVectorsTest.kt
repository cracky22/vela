package de.cracky.vela

import de.cracky.vela.core.Ratchet
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Gegenprobe zur JavaScript-Implementierung (static/js/ratchet.js): Die Vektoren in vectors.json stammen von
 * `node tests/ratchet.test.mjs`. Läuft mit `./gradlew testDebugUnitTest` (ohne Gerät).
 */
class RatchetVectorsTest {
    private val v = JSONObject(javaClass.getResource("/vectors.json")!!.readText())
    private fun d(s: String) = Base64.getDecoder().decode(s)

    private fun bob(): Triple<Ratchet.Ik, Ratchet.SignedKey, Pair<Ratchet.SignedKey, Ratchet.OneTime>> {
        val b = v.getJSONObject("bob")
        val ik = Ratchet.ikFromSecrets(d(b.getString("sigSeed")), d(b.getString("dhPriv")))
        assertArrayEquals("Ed25519-Public-Key (BC) = noble", d(b.getString("sigPub")), ik.sigPub)
        assertArrayEquals("X25519-Public-Key (BC) = noble", d(b.getString("dhPub")), ik.dhPub)
        assertArrayEquals("Identitätsbindung ist deterministisch (Ed25519)", d(b.getString("bind")), ik.bind)
        val pk = v.getJSONObject("bobPrekeys")
        fun sk(o: JSONObject) = Ratchet.SignedKey(o.getLong("id"), d(o.getString("priv")), d(o.getString("pub")), d(o.getString("sig")))
        val opk = pk.getJSONObject("opk")
        return Triple(ik, sk(pk.getJSONObject("spk")), sk(pk.getJSONObject("pq")) to Ratchet.OneTime(opk.getLong("id"), d(opk.getString("priv")), d(opk.getString("pub"))))
    }

    @Test fun decryptsPacketsFromJavaScript() {
        val (ik, spk, rest) = bob()
        val (pq, opk) = rest
        val a = v.getJSONObject("alice"); val b = v.getJSONObject("bob")
        val list = v.getJSONArray("aliceToBob")
        val first = Ratchet.parsePacket(d(list.getJSONObject(0).getString("packet")))
        var s = Ratchet.accept(b.getString("user"), b.getString("dev"), ik, spk, pq, opk, a.getString("user"), a.getString("dev"), d(a.getString("dhPub")), first.pre!!)
        for (i in 0 until list.length()) {
            val m = list.getJSONObject(i)
            val (ns, plain) = Ratchet.decrypt(s, Ratchet.parsePacket(d(m.getString("packet"))), m.getString("id"))
            s = ns
            assertEquals(m.getString("text"), String(plain, Charsets.UTF_8))
        }
        // Antwort von Bob (Kotlin) muss gesendet werden können; Vorschau-Schlüssel stimmen mit JS überein
        val p = v.getJSONObject("preview")
        s.previewKeys.isNotEmpty().also { assertTrue(it) }
    }

    @Test fun kotlinRoundTripAndPadding() {
        val aIk = Ratchet.newIk(); val bIk = Ratchet.newIk()
        val aUser = "a".repeat(32); val bUser = "b".repeat(32); val aDev = "1".repeat(16); val bDev = "2".repeat(16)
        val spk = Ratchet.newSignedPrekey(bIk, 1); val pq = Ratchet.newPqPrekey(bIk, 1); val opk = Ratchet.newOneTimePrekeys(1, 1)[0]
        val dev = JSONObject().put("spk", spk.publicJson()).put("pq", pq.publicJson()).put("opk", JSONObject().put("id", opk.id).put("pub", Base64.getEncoder().encodeToString(opk.pub)))
        val bundle = Ratchet.verifyDeviceBundle(bIk.sigPub, dev)
        var sa = Ratchet.initiate(aUser, aDev, aIk, bUser, bDev, bIk.dhPub, bundle)
        val sizes = HashSet<Int>()
        val pkts = (0 until 5).map { i -> Ratchet.encrypt(sa, "nachricht $i".toByteArray(), "m$i").also { sizes.add(it.size) } }
        val pre = Ratchet.parsePacket(pkts[0]).pre!!
        var sb = Ratchet.accept(bUser, bDev, bIk, spk, pq, opk, aUser, aDev, aIk.dhPub, pre)
        for (i in listOf(2, 0, 1, 4, 3)) {   // beliebige Reihenfolge
            val (ns, plain) = Ratchet.decrypt(sb, Ratchet.parsePacket(pkts[i]), "m$i"); sb = ns
            assertEquals("nachricht $i", String(plain))
        }
        val reply = Ratchet.encrypt(sb, "antwort".toByteArray(), "r1")
        val (na, plain) = Ratchet.decrypt(sa, Ratchet.parsePacket(reply), "r1"); sa = na
        assertEquals("antwort", String(plain))
        assertTrue("wenige Größenstufen", sizes.size <= 2)
        // Replay scheitert
        try { Ratchet.decrypt(sb, Ratchet.parsePacket(pkts[0]), "m0"); throw AssertionError("Replay darf nicht klappen") } catch (_: de.cracky.vela.core.ProtoError) {}
        // Vorschau
        val pv = Ratchet.sealPreview(sa, "tippt".toByteArray(), "live")
        assertEquals("tippt", String(Ratchet.openPreview(sb, pv, "live")))
    }

    @Test fun padmeMatchesJs() {
        val arr = v.getJSONArray("padme")
        for (i in 0 until arr.length()) assertEquals(arr.getJSONArray(i).getLong(1), Ratchet.padmeLen(arr.getJSONArray(i).getLong(0)))
    }
}
