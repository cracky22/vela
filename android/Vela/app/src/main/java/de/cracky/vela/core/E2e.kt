package de.cracky.vela.core

import de.cracky.vela.data.LocalStore
import de.cracky.vela.net.Api
import de.cracky.vela.net.ApiError
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

class KeyChangedError(val uid: String, msg: String) : Exception(msg)

/**
 * Ratchet-Protokoll v2 auf Android: Identität (Ed25519/X25519), Gerät + Prekeys beim Server, Sitzungen je Gerät.
 * Alle Operationen laufen unter EINEM Mutex – Ratchet-Zustände dürfen nie parallel verändert werden.
 */
class E2e(private val store: LocalStore, private val api: Api) {
    private val lock = Mutex()
    private var acct = ""
    var ik: Ratchet.Ik? = null; private set
    private var dev: DeviceState? = null
    val ready: Boolean get() = ik != null && dev != null
    val deviceId: String? get() = dev?.id

    private class DeviceState(
        val id: String, val spks: MutableList<Ratchet.SignedKey>, val pqs: MutableList<Ratchet.SignedKey>,
        val opks: MutableList<Ratchet.OneTime>, var nextOpk: Long, var nextId: Long,
    ) {
        fun toJson() = JSONObject().put("id", id).put("nextOpk", nextOpk).put("nextId", nextId)
            .put("spks", JSONArray().also { a -> spks.forEach { a.put(it.toJson()) } })
            .put("pqs", JSONArray().also { a -> pqs.forEach { a.put(it.toJson()) } })
            .put("opks", JSONArray().also { a -> opks.forEach { a.put(it.toJson()) } })
        companion object {
            fun from(o: JSONObject) = DeviceState(
                o.getString("id"),
                MutableList(o.getJSONArray("spks").length()) { Ratchet.SignedKey.from(o.getJSONArray("spks").getJSONObject(it)) },
                MutableList(o.getJSONArray("pqs").length()) { Ratchet.SignedKey.from(o.getJSONArray("pqs").getJSONObject(it)) },
                MutableList(o.getJSONArray("opks").length()) { Ratchet.OneTime.from(o.getJSONArray("opks").getJSONObject(it)) },
                o.getLong("nextOpk"), o.getLong("nextId"),
            )
        }
    }

    private fun b64(b: ByteArray): String = java.util.Base64.getEncoder().encodeToString(b)
    private fun unb64(s: String): ByteArray = java.util.Base64.getDecoder().decode(s)

    // ------------------------------------------------------------ Start
    /**
     * @param identityJson Klartext-Identität (kann bereits "ik" enthalten)
     * @param onIdentityUpdated wird mit dem ergänzten Identitäts-JSON aufgerufen, wenn eine neue Ratchet-Identität erzeugt wurde
     * @return false, wenn das Konto eine andere Identität hat (Gerät muss gekoppelt werden)
     */
    suspend fun init(userId: String, identityJson: String, onIdentityUpdated: (String) -> Unit): Boolean = lock.withLock {
        acct = userId; ik = null; dev = null
        val me = api.obj("/me")
        val serverSig = me.optString("ik_sig").takeIf { it.isNotEmpty() && it != "null" }
        val root = JSONObject(identityJson)
        var local = root.optJSONObject("ik")?.let { Ratchet.ikFromJson(it) }
        if (local == null && serverSig == null) {
            // Konto ohne v2-Identität (Altkonto): neue erzeugen, hochladen, im Gerätespeicher ergänzen
            local = Ratchet.newIk()
            api.obj("/keys/identity", "PUT", JSONObject().put("ik_sig", b64(local.sigPub)).put("ik_dh", b64(local.dhPub)).put("ik_bind", b64(local.bind)))
            onIdentityUpdated(root.put("ik", local.secretsJson()).toString())
        }
        if (local == null || b64(local.sigPub) != serverSig && serverSig != null) return@withLock false
        ik = local
        // Gerät
        val saved = store.getSecret(acct, "device")?.let { runCatching { DeviceState.from(JSONObject(it)) }.getOrNull() }
        val serverDev = me.optString("device_id").takeIf { it.isNotEmpty() && it != "null" }
        if (saved != null && serverDev == saved.id) { dev = saved }
        else if (saved != null && runCatching { api.obj("/devices/bind", "POST", JSONObject().put("device_id", saved.id)) }.isSuccess) { dev = saved }
        else {
            val spk = Ratchet.newSignedPrekey(local, 1); val pq = Ratchet.newPqPrekey(local, 1); val opks = Ratchet.newOneTimePrekeys(1, 50)
            val res = api.obj(
                "/devices", "POST",
                JSONObject().put("spk", spk.publicJson()).put("pq", pq.publicJson())
                    .put("opks", JSONArray().also { a -> opks.forEach { a.put(JSONObject().put("id", it.id).put("pub", b64(it.pub))) } }),
            )
            val d = DeviceState(res.getString("device_id"), mutableListOf(spk), mutableListOf(pq), opks.toMutableList(), 51, 2)
            store.putSecret(acct, "device", d.toJson().toString()); dev = d
        }
        maintainLocked()
        true
    }

    suspend fun maintainPrekeys() = lock.withLock { maintainLocked() }

    private suspend fun maintainLocked() {
        val d = dev ?: return; val k = ik ?: return
        val now = System.currentTimeMillis()
        val body = JSONObject(); val opkJson = JSONArray(); var changed = false
        if (now - d.spks.last().created > 7 * 86_400_000L) {
            val spk = Ratchet.newSignedPrekey(k, d.nextId++); val pq = Ratchet.newPqPrekey(k, d.nextId++)
            d.spks.add(spk); d.pqs.add(pq); body.put("spk", spk.publicJson()).put("pq", pq.publicJson()); changed = true
        }
        d.spks.removeAll { it !== d.spks.last() && now - it.created > 30 * 86_400_000L }
        d.pqs.removeAll { it !== d.pqs.last() && now - it.created > 30 * 86_400_000L }
        if (d.opks.size < 20) {
            val fresh = Ratchet.newOneTimePrekeys(d.nextOpk, 50); d.nextOpk += 50; d.opks.addAll(fresh)
            fresh.forEach { opkJson.put(JSONObject().put("id", it.id).put("pub", b64(it.pub))) }; changed = true
        }
        if (!changed) return
        body.put("opks", opkJson)
        store.putSecret(acct, "device", d.toJson().toString())
        try { api.obj("/devices/me/prekeys", "PUT", body) } catch (_: Exception) { /* beim nächsten Start erneut */ }
    }

    // ------------------------------------------------------------ Identitäten (Pin)
    private class PeerIk(val sig: ByteArray, val dh: ByteArray)
    private suspend fun pinnedIdentity(uid: String): PeerIk {
        val o = api.obj("/keys/identity/$uid")
        val sigB = o.getString("ik_sig"); val dhB = o.getString("ik_dh")
        val sig = unb64(sigB); val dh = unb64(dhB)
        Ratchet.verifyIdentityBinding(sig, dh, unb64(o.getString("ik_bind")))
        if (uid != acct) {
            val pin = store.getSecret(acct, "ikpin:$uid")
            if (pin == null) store.putSecret(acct, "ikpin:$uid", "$sigB|$dhB")
            else if (pin != "$sigB|$dhB") throw KeyChangedError(uid, "Der Sicherheitsschlüssel deines Kontakts hat sich geändert.")
        }
        return PeerIk(sig, dh)
    }

    suspend fun acceptIkChange(uid: String) = lock.withLock {
        val o = api.obj("/keys/identity/$uid")
        store.putSecret(acct, "ikpin:$uid", "${o.getString("ik_sig")}|${o.getString("ik_dh")}")
        val devs = api.obj("/devices/list/$uid").getJSONArray("devices")
        for (i in 0 until devs.length()) store.delSecret(acct, "sess:$uid:${devs.getJSONObject(i).getString("id")}")
    }

    // ------------------------------------------------------------ Sitzungen
    private fun loadSessions(user: String, devId: String): MutableList<Ratchet.Session> {
        val t = store.getSecret(acct, "sess:$user:$devId") ?: return mutableListOf()
        return try { val a = JSONArray(t); MutableList(a.length()) { Ratchet.Session.fromJson(a.getJSONObject(it)) } } catch (_: Exception) { mutableListOf() }
    }
    private fun saveSessions(user: String, devId: String, list: List<Ratchet.Session>) {
        store.putSecret(acct, "sess:$user:$devId", JSONArray().also { a -> list.take(3).forEach { a.put(it.toJson()) } }.toString())
    }
    fun resetSession(user: String, devId: String) = store.delSecret(acct, "sess:$user:$devId")

    private class DevInfo(val id: String, val platform: String)
    private suspend fun devicesOf(uid: String): List<DevInfo> {
        val a = api.obj("/devices/list/$uid").getJSONArray("devices")
        return List(a.length()) { DevInfo(a.getJSONObject(it).getString("id"), a.getJSONObject(it).getString("platform")) }
    }

    private suspend fun sessionsFor(uid: String, devs: List<DevInfo>): Map<String, MutableList<Ratchet.Session>> {
        val out = LinkedHashMap<String, MutableList<Ratchet.Session>>()
        val missing = ArrayList<String>()
        for (d in devs) { val l = loadSessions(uid, d.id); if (l.isNotEmpty()) out[d.id] = l else missing.add(d.id) }
        if (missing.isNotEmpty()) {
            val peer = pinnedIdentity(uid)
            val res = api.obj("/keys/bundles/$uid?only=${missing.joinToString(",")}")
            val arr = res.getJSONArray("devices")
            for (i in 0 until arr.length()) {
                val dj = arr.getJSONObject(i)
                val bundle = Ratchet.verifyDeviceBundle(peer.sig, dj)
                out[dj.getString("id")] = mutableListOf(Ratchet.initiate(acct, dev!!.id, ik!!, uid, dj.getString("id"), peer.dh, bundle))
            }
        }
        return out
    }

    /** Umschlag-JSON {v:2,d,e:{Gerät:Paket}} für alle Geräte des Empfängers (+ eigene weitere Geräte, außer bei Einmalansicht). */
    suspend fun sealDm(id: String, to: String, payload: JSONObject, viewOnce: Boolean): String = lock.withLock {
        val d = dev ?: throw ProtoError("no_device", "Dieses Gerät ist noch nicht für das Ratchet-Protokoll registriert")
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val theirs = devicesOf(to).filter { !viewOnce || it.platform == "android" }
        if (theirs.isEmpty()) throw ProtoError("no_devices", if (viewOnce) "Der Empfänger hat kein Android-Gerät – Einmalansicht nicht möglich." else "Der Empfänger hat noch keine Ratchet-Geräte.")
        val mine = if (viewOnce) emptyList() else devicesOf(acct).filter { it.id != d.id }
        val e = JSONObject()
        for ((uid, devs) in listOf(to to theirs, acct to mine)) {
            if (devs.isEmpty()) continue
            val sess = sessionsFor(uid, devs)
            for (x in devs) {
                val list = sess[x.id] ?: continue
                val pkt = Ratchet.encrypt(list[0], bytes, id)
                saveSessions(uid, x.id, list)
                e.put(x.id, b64(pkt))
            }
        }
        JSONObject().put("v", 2).put("d", d.id).put("e", e).toString()
    }

    /** Entschlüsselt EINMAL (Schlüssel werden verbraucht) – das Ergebnis muss der Aufrufer dauerhaft speichern. */
    suspend fun openDm(envelope: String, id: String, from: String): JSONObject = lock.withLock {
        val d = dev ?: throw ProtoError("no_device", "Gerät nicht registriert")
        val env = JSONObject(envelope)
        val mine = env.optJSONObject("e")?.optString(d.id)?.takeIf { it.isNotEmpty() }
            ?: throw ProtoError("not_for_device", "Für dieses Gerät nicht verschlüsselt (vor der Anmeldung dieses Geräts gesendet).")
        val peerDev = env.getString("d")
        val parsed = Ratchet.parsePacket(unb64(mine))
        var list = loadSessions(from, peerDev)
        var result: Pair<Ratchet.Session, ByteArray>? = null
        var used = -1
        if (parsed.type == 3) {
            val pre = parsed.pre!!
            val i = list.indexOfFirst { it.base.contentEquals(pre.ek) }
            if (i >= 0) runCatching { Ratchet.decrypt(list[i], parsed, id) }.onSuccess { result = it; used = i }
            if (result == null) {
                val peer = pinnedIdentity(from)
                if (!pre.ik.contentEquals(peer.dh)) throw ProtoError("identity", "Absender-Identität passt nicht zum Kontakt")
                val spk = d.spks.firstOrNull { it.id == pre.spkId }; val pq = d.pqs.firstOrNull { it.id == pre.pqId }
                val opk = if (pre.opkId != 0L) d.opks.firstOrNull { it.id == pre.opkId } else null
                if (spk == null || pq == null || (pre.opkId != 0L && opk == null)) throw ProtoError("no_prekey", "Prekey nicht mehr vorhanden – Absender muss neu verbinden")
                val st = Ratchet.accept(acct, d.id, ik!!, spk, pq, opk, from, peerDev, peer.dh, pre)
                result = Ratchet.decrypt(st, parsed, id)
                list.add(0, result!!.first); used = 0
                if (opk != null) { d.opks.removeAll { it.id == opk.id }; store.putSecret(acct, "device", d.toJson().toString()) }
            }
        } else {
            for (i in list.indices) { if (result != null) break; runCatching { Ratchet.decrypt(list[i], parsed, id) }.onSuccess { result = it; used = i } }
        }
        val (state, plain) = result ?: throw ProtoError("decrypt", "Entschlüsselung fehlgeschlagen (Sitzung zurücksetzen nötig)")
        list[used] = state
        if (used > 0) list.add(0, list.removeAt(used))
        saveSessions(from, peerDev, list)
        JSONObject(String(plain, Charsets.UTF_8))
    }

    // ------------------------------------------------------------ Live-Typing
    suspend fun sealPreview(to: String, text: String): String? = lock.withLock {
        val d = dev ?: return@withLock null
        val p = JSONObject()
        for (x in devicesOf(to)) {
            val s = loadSessions(to, x.id).firstOrNull() ?: continue
            runCatching { p.put(x.id, Ratchet.sealPreview(s, JSONObject().put("t", "draft").put("body", text).toString().toByteArray(), "live")) }
        }
        if (p.length() == 0) null else JSONObject().put("v", 2).put("d", d.id).put("p", p).toString()
    }

    suspend fun openPreview(from: String, preview: String): String? = lock.withLock {
        val d = dev ?: return@withLock null
        val env = JSONObject(preview)
        val mine = env.optJSONObject("p")?.optString(d.id)?.takeIf { it.isNotEmpty() } ?: return@withLock null
        for (s in loadSessions(from, env.getString("d"))) {
            val o = runCatching { JSONObject(String(Ratchet.openPreview(s, mine, "live"))) }.getOrNull() ?: continue
            return@withLock if (o.optString("t") == "draft") o.optString("body") else null
        }
        null
    }

    companion object {
        fun isV2(envelope: String?): Boolean = envelope != null && envelope.startsWith("{") && runCatching { JSONObject(envelope).optInt("v") == 2 }.getOrDefault(false)
    }
}
