package de.cracky.vela.data

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import de.cracky.vela.core.Crypto
import de.cracky.vela.core.CryptoError
import de.cracky.vela.core.E2e
import de.cracky.vela.core.Kdf
import de.cracky.vela.core.KeyChangedError
import de.cracky.vela.core.ProtoError
import de.cracky.vela.core.Ratchet
import de.cracky.vela.core.randomId
import de.cracky.vela.net.Api
import de.cracky.vela.net.ApiError
import de.cracky.vela.net.WsClient
import de.cracky.vela.service.KeepAliveService
import de.cracky.vela.service.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.PublicKey

enum class Phase { Boot, LoggedOut, Totp, NeedKeys, Ready }

class Banner(val kind: Kind, val text: String) {
    enum class Kind { None, Maintenance, Offline, Restored }
}

class UploadInfo(val id: String, val convId: String, val label: String, val progress: Float)

private class Outgoing(var envelope: String, val files: List<String>, val payload: JSONObject, val v2: Boolean = false, val viewOnce: Boolean = false)

/** Zentrale Logik: Anmeldung, Schlüssel, Chats, Versand, Echtzeit. */
class Repo(private val app: Application) {
    val store = LocalStore(app)
    val api = Api(store.prefs)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val notifier = Notifier(app)

    // ---------------------------------------------------------------- Zustand für die Oberfläche
    val phase = MutableStateFlow(Phase.Boot)
    val me = MutableStateFlow<Me?>(null)
    val totp = MutableStateFlow<TotpSetup?>(null)
    val totpIntro = MutableStateFlow<String?>(null)
    val pendingRecovery = MutableStateFlow<String?>(null)
    val notice = MutableStateFlow<String?>(null)
    val toast = MutableStateFlow<String?>(null)
    val convs = MutableStateFlow<List<Conv>>(emptyList())
    val messages = MutableStateFlow<Map<String, List<Msg>>>(emptyMap())
    val hasMore = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val dec = MutableStateFlow<Map<String, Dec>>(emptyMap())
    val typing = MutableStateFlow<Map<String, Map<String, Long>>>(emptyMap())
    /** Live-Vorschau des Getippten (nur Einzelchats): Chat-ID -> Text. */
    val live = MutableStateFlow<Map<String, String>>(emptyMap())
    val uploads = MutableStateFlow<List<UploadInfo>>(emptyList())
    val activeChat = MutableStateFlow<String?>(null)
    val banner = MutableStateFlow(Banner(Banner.Kind.None, ""))
    val busy = MutableStateFlow(false)
    val vaultEnabled = MutableStateFlow(false)
    val loadingOlder = MutableStateFlow<Set<String>>(emptySet())
    val hidePreviews = MutableStateFlow(store.hideListPreview)
    val hideContent = MutableStateFlow(store.hideContentInChats)
    val statuses = MutableStateFlow<List<StatusItem>>(emptyList())
    val statusDec = MutableStateFlow<Map<String, Dec>>(emptyMap())
    var foreground = false
    var maxUpload: Long = 100L * 1024 * 1024

    // ---------------------------------------------------------------- interner Zustand
    private var identity: Crypto.Identity? = null
    private val e2e = E2e(store, api)   // Ratchet-Protokoll v2
    private val viewOnceCache = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()   // Einmalansicht: Schlüssel sind nach dem ersten Entschlüsseln verbraucht
    private var pendingWrap: Pair<String, ByteArray>? = null
    private class UserInfo(val id: String, val username: String, val encPub: String, val sigPub: String, val keyVersion: Int, val bits: Int)
    private val users = HashMap<String, UserInfo>()
    private val pins = HashMap<String, Pin>()
    private val changed = HashSet<String>()
    private val names = HashMap<String, String>()
    private var contactConvs = listOf<Conv>()
    private var groupConvs = listOf<Conv>()
    private val outbox = HashMap<String, Outgoing>()
    private val fileLock = Mutex()
    private var pollJob: kotlinx.coroutines.Job? = null

    // Verbindungsstatus (wie conn.js im Web-Client)
    private var wsState = "none" // none | open | closed
    private var pollOk: Boolean? = null
    private var maintOn = store.maintOn
    private var maintMsg = store.maintMsg
    private var wasDown = false
    private var okUntil = 0L

    private val ws = WsClient(
        api, scope,
        onEvent = { handleEvent(it) },
        onState = { open, reconnect -> onWsState(open, reconnect) },
        onSessionExpired = { scope.launch { sessionExpired() } },
    )

    val myId: String get() = me.value?.id ?: ""

    init {
        startPolling()
        scope.launch { boot() }
    }

    fun say(msg: String) { toast.value = msg }

    // ================================================================= Start & Anmeldung
    private suspend fun boot() {
        try {
            val o = api.obj("/me")
            store.cachedMe = o.toString()
            afterAuth(Me.from(o))
        } catch (e: ApiError) {
            if (e.status == 0) {
                // offline starten, wenn Sitzung und Schlüssel vorhanden sind
                val cached = store.cachedMe?.let { runCatching { Me.from(JSONObject(it)) }.getOrNull() }
                val st = cached?.let { store.loadIdentity(it.id) }
                if (cached != null && st != null && st.identity.encPubB64 == cached.encPub) {
                    becomeReady(cached, st.identity)
                    return
                }
            }
            phase.value = Phase.LoggedOut
        }
    }

    private suspend fun afterAuth(m: Me) {
        if (!m.full) { phase.value = Phase.LoggedOut; return }
        me.value = m
        val st = store.loadIdentity(m.id)
        if (st != null && st.identity.encPubB64 == m.encPub) { becomeReady(m, st.identity); return }
        val pw = pendingWrap
        pendingWrap = null
        if (pw != null && pw.first == m.username.lowercase()) {
            try {
                val v = api.obj("/vault")
                val json = Kdf.open(v.getString("blob"), pw.second, m.username)
                val id = Crypto.parseIdentity(json)
                if (id.encPubB64 == m.encPub) {
                    store.saveIdentity(m.id, json, v.optInt("key_version", m.keyVersion))
                    becomeReady(m, id)
                    return
                }
            } catch (e: Exception) { /* weiter mit manueller Entsperrung */ }
        }
        vaultEnabled.value = try { api.obj("/vault/status").optBoolean("enabled") } catch (e: Exception) { false }
        phase.value = Phase.NeedKeys
    }

    private suspend fun becomeReady(m: Me, id: Crypto.Identity) {
        me.value = m
        identity = id
        // Alles Weitere im Repo-Scope: der Login-Bildschirm (und sein Scope) verschwindet mit dem Phasenwechsel.
        scope.launch {
            withContext(Dispatchers.IO) { localDb.purgeExpired(m.id, System.currentTimeMillis()) }
            try {
                val c = api.obj("/config")
                maxUpload = c.optLong("max_upload_bytes", maxUpload)
            } catch (e: Exception) { /* Standardwert */ }
            try {
                e2e.init(m.id, id.json) { upd ->
                    store.saveIdentity(m.id, upd, store.loadIdentity(m.id)?.keyVersion ?: m.keyVersion)
                    identity = Crypto.parseIdentity(upd)
                }
            } catch (e: Exception) { /* Ratchet-Protokoll nicht verfügbar – Legacy-Verfahren bleibt */ }
            if (e2e.ready) store.keepHistory = true   // Ratchet: Verlauf lokal speichern ist Pflicht
            ws.start()
            refreshAll()
        }
        phase.value = Phase.Ready
    }

    suspend fun login(username: String, password: String, code: String) = guarded {
        val u = username.trim()
        val info = try { api.obj("/vault/kdf", "POST", JSONObject().put("username", u)) } catch (e: ApiError) { JSONObject() }
        if (info.optBoolean("vault")) {
            val k = Kdf.parse(info.getJSONObject("kdf"))
            val d = withContext(Dispatchers.Default) { Kdf.derive(password, k) }
            api.obj("/vault/login", "POST", JSONObject().put("username", u).put("auth", d.authHex).put("code", code))
            pendingWrap = u.lowercase() to d.wrap
        } else {
            val res = api.obj("/auth/login", "POST", JSONObject().put("username", u).put("password", password).put("code", code))
            val s = res.optJSONObject("setup_2fa")
            if (s != null) {
                totp.value = TotpSetup(s.getString("secret"), s.getString("uri"))
                totpIntro.value = "Die Einrichtung der Zwei-Faktor-Authentifizierung wurde noch nicht abgeschlossen."
                phase.value = Phase.Totp
                return@guarded
            }
        }
        val o = api.obj("/me")
        store.cachedMe = o.toString()
        afterAuth(Me.from(o))
    }

    suspend fun register(username: String, email: String, password: String, bits: Int) = guarded {
        val u = username.trim()
        val id = withContext(Dispatchers.Default) { Crypto.generateIdentity(bits) }
        val rk = Crypto.newRecoveryKey()
        val (backup, auth) = Crypto.makeBackup(id.json, rk.bytes, u)
        val res = api.obj(
            "/auth/register", "POST",
            JSONObject().put("username", u).put("email", email.trim()).put("password", password)
                .put("enc_pub", id.encPubB64).put("sig_pub", id.sigPubB64).put("key_bits", bits)
                .put("key_backup", backup).put("recovery_auth", auth).also { b ->
                    JSONObject(id.json).optJSONObject("ik")?.let { ikJ ->
                        val ik = Ratchet.ikFromJson(ikJ)
                        fun e(x: ByteArray) = android.util.Base64.encodeToString(x, android.util.Base64.NO_WRAP)
                        b.put("ik_sig", e(ik.sigPub)).put("ik_dh", e(ik.dhPub)).put("ik_bind", e(ik.bind))
                    }
                },
        )
        store.saveIdentity(res.getString("user_id"), id.json, 1)
        val t = res.getJSONObject("totp")
        totp.value = TotpSetup(t.getString("secret"), t.getString("uri"))
        totpIntro.value = null
        pendingRecovery.value = rk.text
        phase.value = Phase.Totp
    }

    fun recoveryAcknowledged() { pendingRecovery.value = null }

    suspend fun confirmTotp(code: String) = guarded {
        api.obj("/auth/2fa/confirm", "POST", JSONObject().put("code", code.filter { it.isDigit() }))
        totp.value = null
        val o = api.obj("/me")
        store.cachedMe = o.toString()
        afterAuth(Me.from(o))
    }

    suspend fun recover(username: String, recoveryText: String, newPassword: String) = guarded {
        val u = username.trim()
        val bytes = Crypto.parseRecoveryKey(recoveryText)
        val res = api.obj(
            "/auth/recover", "POST",
            JSONObject().put("username", u).put("recovery_auth", Crypto.recoveryAuth(bytes)).put("new_password", newPassword),
        )
        val json = Crypto.openBackup(res.getString("key_backup"), bytes, u)
        Crypto.parseIdentity(json)
        store.saveIdentity(res.getString("user_id"), json, res.optInt("key_version", 1))
        val t = res.getJSONObject("totp")
        totp.value = TotpSetup(t.getString("secret"), t.getString("uri"))
        totpIntro.value = "Richte die Zwei-Faktor-Authentifizierung mit diesem Gerät neu ein."
        phase.value = Phase.Totp
    }

    suspend fun unlockWithRecovery(text: String) = guarded {
        val m = me.value ?: return@guarded
        val bytes = Crypto.parseRecoveryKey(text)
        val b = api.obj("/keys/backup")
        val json = Crypto.openBackup(b.getString("key_backup"), bytes, m.username)
        val id = Crypto.parseIdentity(json)
        if (id.encPubB64 != m.encPub) throw CryptoError("old", "Das Backup gehört zu einem älteren Schlüssel.")
        store.saveIdentity(m.id, json, b.optInt("key_version", m.keyVersion))
        becomeReady(m, id)
    }

    suspend fun unlockWithPassword(password: String) = guarded {
        val m = me.value ?: return@guarded
        val v = api.obj("/vault")
        val k = Kdf.parse(v.getJSONObject("kdf"))
        val d = withContext(Dispatchers.Default) { Kdf.derive(password, k) }
        val json = Kdf.open(v.getString("blob"), d.wrap, m.username)
        val id = Crypto.parseIdentity(json)
        if (id.encPubB64 != m.encPub) throw CryptoError("old", "Der Tresor enthält veraltete Schlüssel. Bitte mit dem Wiederherstellungsschlüssel entsperren.")
        store.saveIdentity(m.id, json, v.optInt("key_version", m.keyVersion))
        becomeReady(m, id)
    }

    /** Führt [block] aus und meldet Fehler als Toast-Text zurück (Rückgabe: Fehlermeldung oder null). */
    var lastError = MutableStateFlow<String?>(null)
    private suspend fun guarded(block: suspend () -> Unit) {
        busy.value = true
        lastError.value = null
        try {
            block()
        } catch (e: ApiError) {
            lastError.value = e.message
        } catch (e: CryptoError) {
            lastError.value = e.message
        } catch (e: Exception) {
            lastError.value = e.message ?: "Unbekannter Fehler"
        } finally {
            busy.value = false
        }
    }

    suspend fun logout(wipe: Boolean) {
        try { api.call("/auth/logout", "POST") } catch (e: Exception) { /* trotzdem lokal abmelden */ }
        resetLocal(wipe, if (wipe) "Abgemeldet. Schlüssel und Verlauf wurden von diesem Gerät entfernt." else "Abgemeldet.")
    }

    private fun sessionExpired() = resetLocal(false, "Deine Sitzung ist abgelaufen. Bitte melde dich erneut an.")

    private fun resetLocal(wipe: Boolean, msg: String) {
        if (wipe) {
            val acct = me.value?.id
            if (acct != null) scope.launch { withContext(Dispatchers.IO) { localDb.deleteAll(acct); File(app.filesDir, "media").deleteRecursively() } }
        }
        ws.stop()
        KeepAliveService.stop(app)
        notifier.cancelAll()
        store.logout(me.value?.id, wipe)
        api.clearSession()
        identity = null; pendingWrap = null
        users.clear(); pins.clear(); changed.clear(); outbox.clear()
        contactConvs = emptyList(); groupConvs = emptyList(); transcripts.value = emptyMap(); statuses.value = emptyList(); statusDec.value = emptyMap()
        convs.value = emptyList(); messages.value = emptyMap(); dec.value = emptyMap(); hasMore.value = emptyMap()
        activeChat.value = null; me.value = null; totp.value = null
        wsState = "none"
        notice.value = msg
        phase.value = Phase.LoggedOut
        renderBanner()
    }

    // ================================================================= Verbindung / Wartung
    private fun onWsState(open: Boolean, reconnect: Boolean) {
        wsState = if (open) "open" else "closed"
        renderBanner()
        if (open) scope.launch { refreshAll() }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                try {
                    val o = api.obj("/maintenance")
                    if (o.has("maintenance")) {
                        maintOn = o.optBoolean("maintenance")
                        maintMsg = o.optString("message")
                        store.maintOn = maintOn; store.maintMsg = maintMsg
                    }
                    val wasFail = pollOk == false
                    pollOk = true
                    if (o.optLong("cache_epoch") > epoch && epoch != 0L) { clearDecrypted() }
                    if (o.has("cache_epoch")) epoch = o.optLong("cache_epoch")
                    if (wasFail && phase.value == Phase.Ready) ws.kick()
                } catch (e: ApiError) {
                    // Nur Netzfehler und 5xx zählen als offline
                    if (e.status == 0 || e.status >= 500) pollOk = false else pollOk = true
                }
                renderBanner()
                delay(if (pollOk == false || maintOn) 3000 else 5000)
            }
        }
    }

    private var epoch = 0L

    private fun renderBanner() {
        val down = wsState == "closed" || (wsState == "none" && pollOk == false)
        if (down) wasDown = true
        val b = when {
            maintOn -> Banner(Banner.Kind.Maintenance, maintMsg.ifBlank { "Wartungsarbeiten" })
            down -> Banner(Banner.Kind.Offline, "Offline – verbinde neu …")
            else -> {
                if (wasDown) { wasDown = false; okUntil = System.currentTimeMillis() + 4000 }
                if (okUntil > System.currentTimeMillis()) {
                    scope.launch { delay(4100); renderBanner() }
                    Banner(Banner.Kind.Restored, "Verbindung wiederhergestellt")
                } else Banner(Banner.Kind.None, "")
            }
        }
        banner.value = b
    }

    private fun clearDecrypted() {
        dec.value = emptyMap()
        inflight.clear()
        messages.value.values.forEach { decodeAsync(it) }
    }

    // ================================================================= Laden
    suspend fun refreshAll() {
        loadContacts()
        loadGroups()
        activeChat.value?.let { loadMessages(it, reset = true) }
        loadStatuses()
    }

    /** Pull-to-Refresh im Chat. */
    suspend fun refreshChat(convId: String) {
        loadContacts(); loadGroups()
        loadMessages(convId, reset = true)
        markRead(convId)
    }

    /** Lädt den kompletten noch auf dem Server vorhandenen Verlauf eines Chats (für die Suche). */
    suspend fun loadWholeChat(convId: String) {
        var guard = 0
        while (hasMore.value[convId] == true && guard++ < 300) {
            val before = messages.value[convId]?.size ?: 0
            loadMessages(convId, older = true)
            if ((messages.value[convId]?.size ?: 0) <= before) break
        }
    }

    private fun convOf(m: Msg): String = m.group ?: if (m.from == myId) m.to else (m.from ?: m.to)

    suspend fun loadContacts() {
        try {
            val list = api.arr("/contacts").objects()
            val out = ArrayList<Conv>()
            for (o in list) {
                val accepted = o.optString("status") == "accepted"
                val id = o.getString("id")
                if (accepted) {
                    users[id] = UserInfo(id, o.getString("username"), o.optString("enc_pub"), o.optString("sig_pub"), o.optInt("key_version", 1), o.optInt("key_bits"))
                }
                names[id] = o.getString("username")
                out += Conv(
                    id = id, isGroup = false, title = o.getString("username"), status = o.getString("status"),
                    archived = o.optBoolean("archived"), pinned = o.optBoolean("pinned"), muted = o.optBoolean("muted"),
                    unread = o.optInt("unread"), last = o.optJSONObject("last")?.let { Msg.from(it) }, ttl = o.optInt("ttl"),
                    avatarVersion = o.optInt("avatar_version"), about = o.optString("about"), online = o.optBoolean("online"),
                    since = o.optLong("since"), keyBits = o.optInt("key_bits"),
                )
            }
            contactConvs = out
            syncPins(); rebuild()
            decodeAsync(out.mapNotNull { it.last })
        } catch (e: ApiError) {
            if (e.status == 401) sessionExpired()
        }
    }

    suspend fun loadGroups() {
        try {
            val list = api.arr("/groups").objects()
            val out = ArrayList<Conv>()
            for (o in list) {
                val members = (o.optJSONArray("members") ?: JSONArray()).objects().map { Member.from(it) }
                for (mem in members) {
                    names[mem.id] = mem.username
                    if (mem.id != myId && mem.encPub.isNotEmpty()) {
                        users[mem.id] = UserInfo(mem.id, mem.username, mem.encPub, mem.sigPub, mem.keyVersion, mem.keyBits)
                    }
                }
                out += Conv(
                    id = o.getString("id"), isGroup = true, title = o.getString("name"), status = "accepted",
                    archived = o.optBoolean("archived"), pinned = o.optBoolean("pinned"), muted = o.optBoolean("muted"),
                    unread = o.optInt("unread"), last = o.optJSONObject("last")?.let { Msg.from(it) }, ttl = o.optInt("ttl"),
                    avatarVersion = o.optInt("avatar_version"), about = o.optString("description"), online = false,
                    since = o.optLong("created_at"), members = members, role = o.optString("role", "member"),
                    onlyAdmins = o.optBoolean("only_admins"), lastRead = o.optLong("last_read"),
                )
            }
            groupConvs = out
            if (activeChat.value != null && out.none { it.id == activeChat.value } && contactConvs.none { it.id == activeChat.value }) {
                activeChat.value = null
            }
            syncPins(); rebuild()
            decodeAsync(out.mapNotNull { it.last })
        } catch (e: ApiError) {
            if (e.status == 401) sessionExpired()
        }
    }

    /** Trust on first use: der erste gesehene Schlüssel wird angeheftet. */
    private fun syncPins() {
        val mine = myId
        changed.clear()
        for (u in users.values) {
            if (u.encPub.isEmpty()) continue
            var pin = pins[u.id] ?: store.loadPin(mine, u.id)
            if (pin == null) {
                pin = Pin(u.encPub, u.sigPub, u.keyVersion, u.bits, false, mapOf(u.keyVersion to u.sigPub))
                store.savePin(mine, u.id, pin)
            }
            pins[u.id] = pin
            if (pin.encPub != u.encPub || pin.sigPub != u.sigPub) changed.add(u.id)
        }
    }

    private fun rebuild() {
        val dm = contactConvs.map { c ->
            if (c.status == "accepted") c.copy(keyChanged = c.id in changed, verified = pins[c.id]?.verified == true, keyBits = pins[c.id]?.bits ?: c.keyBits) else c
        }
        convs.value = dm + groupConvs
    }

    private fun patchConv(id: String, f: (Conv) -> Conv) {
        contactConvs = contactConvs.map { if (it.id == id) f(it) else it }
        groupConvs = groupConvs.map { if (it.id == id) f(it) else it }
        rebuild()
    }

    fun nameOf(id: String?): String = if (id == null) "" else if (id == myId) "Du" else names[id] ?: users[id]?.username ?: "?"
    fun pinOf(id: String): Pin? = pins[id]
    fun isChanged(id: String) = id in changed
    fun userKeys(id: String): Crypto.KeyInfo? = pins[id]?.let { Crypto.KeyInfo(id, it.encPub, it.sigPub) }
    fun myKeys(): Crypto.KeyInfo? = identity?.let { Crypto.KeyInfo(myId, it.encPubB64, it.sigPubB64) }

    suspend fun acceptNewKey(uid: String) {
        val u = users[uid] ?: return
        val old = pins[uid]
        val pin = Pin(u.encPub, u.sigPub, u.keyVersion, u.bits, false, (old?.history ?: emptyMap()) + (u.keyVersion to u.sigPub))
        store.savePin(myId, uid, pin)
        pins[uid] = pin
        changed.remove(uid)
        val ids = messages.value.values.flatten().filter { it.from == uid }.map { it.id }.toSet()
        dec.update { it - ids }
        rebuild()
        messages.value.values.forEach { l -> decodeAsync(l.filter { it.from == uid }) }
    }

    fun setVerified(uid: String, v: Boolean) {
        val p = pins[uid] ?: return
        val np = p.copy(verified = v)
        pins[uid] = np
        store.savePin(myId, uid, np)
        rebuild()
    }

    suspend fun loadMessages(convId: String, reset: Boolean = false, older: Boolean = false) {
        if (!older) return loadMessagesInner(convId, reset, false)
        loadingOlder.update { it + convId }
        try { loadMessagesInner(convId, reset, true) } finally { loadingOlder.update { it - convId } }
    }

    private suspend fun loadMessagesInner(convId: String, reset: Boolean, older: Boolean) {
        val c = convs.value.firstOrNull { it.id == convId } ?: return
        if (c.status != "accepted") return
        val cur = messages.value[convId].orEmpty()
        val before = if (older) cur.firstOrNull()?.ts else null
        // 1) Lokaler Verlauf (sofort sichtbar, auch offline und nach Ablauf der Server-Aufbewahrung)
        val localList = ArrayList<Msg>()
        var localMore = false
        if ((store.keepHistory || e2e.ready) && (reset || older || cur.isEmpty())) {
            val (msgs, decs) = withContext(Dispatchers.IO) { readLocal(convId, before) }
            localList.addAll(msgs)
            localMore = msgs.size >= LOCAL_PAGE
            if (decs.isNotEmpty()) dec.update { it + decs }
            if (cur.isEmpty() && msgs.isNotEmpty()) {
                messages.update { it + (convId to (msgs + it[convId].orEmpty()).distinctBy { m -> m.id }.sortedBy { m -> m.ts }) }
            }
        }
        // 2) Server
        try {
            val q = if (before != null) "?before=$before&limit=60" else "?limit=60"
            val o = api.obj((if (c.isGroup) "/groups/$convId/messages" else "/messages/$convId") + q)
            val list = (o.optJSONArray("messages") ?: JSONArray()).objects().map { Msg.from(it) }
            val base = if (reset) emptyList() else messages.value[convId].orEmpty()
            val merged = base.associateBy { it.id }.toMutableMap()
            for (m in localList) merged.putIfAbsent(m.id, m)
            for (m in list) merged[m.id] = m
            if (reset) cur.filter { it.pending || it.failed }.forEach { merged[it.id] = it }
            messages.update { it + (convId to merged.values.sortedBy { m -> m.ts }) }
            if (!older || before != null) hasMore.update { it + (convId to (o.optBoolean("has_more") || localMore)) }
            list.filter { it.deletedAt != null }.forEach { localDb.delete(myId, it.id) }
            decodeAsync(list)
        } catch (e: ApiError) {
            if (e.status == 401) sessionExpired()
            else if (e.status != 0 || !store.keepHistory) say("Nachrichten konnten nicht geladen werden: ${e.message}")
            else if (!older) hasMore.update { it + (convId to localMore) }
        }
    }

    // ----------------------------------------------------------------- Lokaler Verlauf
    private val localDb = LocalDb(app)

    private fun readLocal(convId: String, before: Long?): Pair<List<Msg>, Map<String, Dec>> {
        val acct = myId
        val msgs = ArrayList<Msg>()
        val decs = HashMap<String, Dec>()
        for (r in localDb.page(acct, convId, before, LOCAL_PAGE)) {
            try {
                val plain = store.openLocal(acct, r.id, r.blob) ?: continue
                val o = JSONObject(String(plain, Charsets.UTF_8))
                msgs.add(Msg.from(o.getJSONObject("m")))
                o.optJSONObject("p")?.let { decs[r.id] = Dec(it, null) }
            } catch (e: Exception) { /* beschädigten Eintrag überspringen */ }
        }
        return msgs to decs
    }

    /** Speichert Nachrichten (mit entschlüsseltem Inhalt) verschlüsselt im App-Speicher, falls aktiviert. */
    private fun persist(items: List<Pair<Msg, Dec?>>) {
        if (!(store.keepHistory || e2e.ready) || items.isEmpty()) return   // mit Ratchet ist der lokale Verlauf Pflicht: Nachrichten lassen sich nur einmal entschlüsseln
        val acct = myId
        if (acct.isEmpty()) return
        scope.launch {
            withContext(Dispatchers.IO) {
                val rows = ArrayList<LocalDb.Row>()
                for ((m, d) in items) {
                    if (m.viewOnce || m.deletedAt != null) continue
                    if (m.system == null && d?.payload == null) continue
                    val o = JSONObject().put("m", m.toJson())
                    d?.payload?.let { o.put("p", it) }
                    val conv = m.group ?: if (m.from == acct) m.to else (m.from ?: m.to)
                    rows.add(LocalDb.Row(m.id, conv, m.ts, m.expiresAt, store.sealLocal(acct, m.id, o.toString().toByteArray(Charsets.UTF_8))))
                }
                localDb.upsert(acct, rows)
            }
        }
    }

    /** Alles bereits Geladene in den lokalen Verlauf übernehmen (beim Einschalten). */
    fun persistAllLoaded() {
        val d = dec.value
        persist(messages.value.values.flatten().map { it to d[it.id] })
    }

    suspend fun localCount(): Int = withContext(Dispatchers.IO) { localDb.count(myId) }

    suspend fun clearLocalHistory() {
        withContext(Dispatchers.IO) {
            localDb.deleteAll(myId)
            File(app.filesDir, "media").deleteRecursively()
            File(app.cacheDir, "plain").deleteRecursively()
        }
        say("Lokaler Verlauf gelöscht")
    }

    class SyncState(val text: String, val progress: Float)
    val sync = MutableStateFlow<SyncState?>(null)

    /** Lädt den gesamten (noch vorhandenen) Verlauf aller Chats und legt ihn lokal ab; optional auch alle Anhänge. */
    suspend fun syncHistory(includeMedia: Boolean) {
        if (sync.value != null) return
        store.keepHistory = true
        if (includeMedia) store.keepMedia = true
        persistAllLoaded()
        val list = convs.value.filter { it.status == "accepted" }
        try {
            list.forEachIndexed { i, c ->
                val base = i.toFloat() / list.size
                sync.value = SyncState("${c.title} – Nachrichten …", base)
                loadMessages(c.id, reset = false)
                var guard = 0
                while (hasMore.value[c.id] == true && guard++ < 1000) {
                    loadMessages(c.id, older = true)
                    sync.value = SyncState("${c.title} – ${messages.value[c.id]?.size ?: 0} Nachrichten", base)
                }
                while (inflight.isNotEmpty()) delay(100)
                if (includeMedia) {
                    val files = messages.value[c.id].orEmpty().mapNotNull { m ->
                        dec.value[m.id]?.payload?.optJSONObject("file")?.let { FileMeta.from(it) }
                    }
                    files.forEachIndexed { k, f ->
                        sync.value = SyncState("${c.title} – Anhang ${k + 1}/${files.size}", base + (k.toFloat() / maxOf(files.size, 1)) / list.size)
                        try { getFile(f) } catch (e: Exception) { /* nicht mehr verfügbar */ }
                    }
                }
            }
            // Arbeitsspeicher schonen: nur das Neueste je Chat im Speicher halten, Älteres kommt aus der lokalen Ablage
            messages.update { mm -> mm.mapValues { (k, v) -> if (k == activeChat.value) v else v.takeLast(80) } }
            hasMore.update { h -> h + messages.value.keys.filter { it != activeChat.value }.associateWith { true } }
            say("Verlauf geladen: ${localCount()} Nachrichten gespeichert")
        } finally {
            sync.value = null
        }
    }

    /** Öffnet einen Chat. Laden läuft im Repo-Scope, damit es nicht mit der Chatliste abgebrochen wird. */
    fun openChat(id: String) {
        activeChat.value = id
        notifier.cancel(id)
        scope.launch {
            loadMessages(id, reset = true)
            markRead(id)
        }
    }

    /** Führt [block] unabhängig vom UI aus (überlebt Navigation) und meldet Fehler als Hinweis. */
    fun bg(block: suspend () -> Unit) {
        scope.launch {
            try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { say(e.message ?: "Fehler") }
        }
    }

    fun closeChat() { activeChat.value = null }

    suspend fun markRead(convId: String) {
        val c = convs.value.firstOrNull { it.id == convId } ?: return
        val list = messages.value[convId].orEmpty()
        try {
            if (c.isGroup) {
                val latest = list.filter { !it.silent && it.system == null }.maxOfOrNull { it.ts } ?: return
                if (c.unread == 0 && c.lastRead >= latest) return
                patchConv(convId) { it.copy(unread = 0, lastRead = latest) }
                api.call("/groups/$convId/read", "POST", JSONObject().put("up_to", latest))
            } else {
                val unread = list.filter { it.from == convId && it.readAt == null }
                if (unread.isEmpty()) { if (c.unread > 0) patchConv(convId) { it.copy(unread = 0) }; return }
                val upTo = unread.maxOf { it.ts }
                val now = System.currentTimeMillis()
                messages.update { mm -> mm + (convId to list.map { if (it.from == convId && it.readAt == null) it.copy(readAt = now) else it }) }
                patchConv(convId) { it.copy(unread = 0) }
                api.call("/messages/read", "POST", JSONObject().put("contact_id", convId).put("up_to", upTo))
            }
        } catch (e: ApiError) { /* beim nächsten Öffnen erneut */ }
    }

    // ================================================================= Entschlüsseln
    private fun verifyKeyFor(m: Msg): PublicKey? {
        val from = m.from ?: return null
        return verifyKeyFor(from, m.envelope?.let { Crypto.envelopeKeyVersion(it) } ?: 1)
    }

    private fun verifyKeyFor(from: String, kv: Int): PublicKey? {
        val id = identity ?: return null
        if (from == myId) return Crypto.sigPub(id.sigPubB64)
        val pin = pins[from] ?: store.loadPin(myId, from) ?: return null
        val spki = pin.history[kv] ?: if (kv == pin.keyVersion) pin.sigPub else null
        return spki?.let { Crypto.sigPub(it) }
    }

    private val healed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Nach einem Entschlüsselungsfehler: Sitzung verwerfen und dem Absender still eine neue anbieten. */
    private suspend fun healSession(uid: String, dev: String) {
        val k = "$uid:$dev"
        if (System.currentTimeMillis() - (healed[k] ?: 0L) < 60_000) return
        healed[k] = System.currentTimeMillis()
        try { e2e.resetSession(uid, dev); sendPayload(uid, JSONObject().put("t", "ctl").put("k", "ping"), silent = true) } catch (_: Exception) { /* später */ }
    }

    private suspend fun decodeV2(m: Msg, env: String): Dec {
        viewOnceCache[m.id]?.let { return Dec(it, null) }
        // Schon früher entschlüsselt und lokal gespeichert? Dann nie erneut öffnen (Ratchet-Schlüssel sind verbraucht).
        val acct = myId
        withContext(Dispatchers.IO) { localDb.get(acct, m.id) }?.let { row ->
            store.openLocal(acct, m.id, row.blob)?.let { raw ->
                runCatching { JSONObject(String(raw, Charsets.UTF_8)).optJSONObject("p") }.getOrNull()?.let { return Dec(it, null) }
            }
        }
        if (!e2e.ready) return Dec(null, "Ratchet-Schlüssel fehlen auf diesem Gerät – bitte per QR-Code koppeln")
        return try {
            val p = e2e.openDm(env, m.id, m.from ?: "")
            if (m.viewOnce) viewOnceCache[m.id] = p
            Dec(p, null)
        } catch (e: ProtoError) {
            if (e.code == "decrypt" || e.code == "no_prekey") runCatching { healSession(m.from ?: "", JSONObject(env).getString("d")) }
            Dec(null, e.message)
        } catch (e: Exception) {
            Dec(null, "Entschlüsselung fehlgeschlagen")
        }
    }

    private suspend fun decodeNow(m: Msg): Dec {
        val env = m.envelope ?: return Dec(null, null)
        if (E2e.isV2(env)) return decodeV2(m, env)
        val id = identity ?: return Dec(null, "Schlüssel fehlen")
        return try {
            val o = Crypto.openMessage(env, m.id, m.from ?: "", m.to, myId, id.encPriv, verifyKeyFor(m))
            Dec(o.payload, null)
        } catch (e: CryptoError) {
            Dec(null, e.message)
        } catch (e: Exception) {
            Dec(null, "Entschlüsselung fehlgeschlagen")
        }
    }

    private val inflight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val LOCAL_PAGE = 60

    /** Entschlüsselt Nachrichten parallel (neueste zuerst) und veröffentlicht jedes Teilergebnis sofort. */
    private fun decodeAsync(list: List<Msg>) {
        val have = dec.value
        val todo = list.filter { it.envelope != null && it.id !in have && !(it.viewOnce && it.from != myId) && inflight.add(it.id) }
        if (todo.isEmpty()) return
        scope.launch {
            val width = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            for (chunk in todo.sortedByDescending { it.ts }.chunked(width)) {
                val res = coroutineScope { chunk.map { m -> async { m.id to decodeNow(m) } }.awaitAll() }
                dec.update { it + res }
                val byId = res.toMap()
                persist(chunk.map { it to byId[it.id] })
                chunk.forEach { inflight.remove(it.id) }
            }
        }
    }

    class ViewOnceContent(val text: String?, val image: Bitmap?, val caption: String?)

    /**
     * Einmalansicht öffnen: entschlüsseln, ggf. Foto laden – ERST danach beim Server als gesehen melden
     * (der Server löscht dann Inhalt und Datei und liefert die Datei nicht mehr aus).
     */
    suspend fun openViewOnce(m: Msg): ViewOnceContent {
        val d = withContext(Dispatchers.Default) { decodeNow(m) }
        val p = d.payload ?: throw ApiError(0, d.error ?: "Nicht lesbar")
        var bmp: Bitmap? = null
        if (p.optString("t") == "image") {
            val f = getFile(FileMeta.from(p.getJSONObject("file")))
            bmp = withContext(Dispatchers.IO) { decodeSampled(f.absolutePath, 2400) }
            f.delete()
            if (bmp == null) throw ApiError(0, "Bild konnte nicht dargestellt werden")
        }
        api.call("/messages/${m.id}/viewed", "POST")
        val text = if (p.optString("t") == "text") p.optString("body") else if (bmp == null) previewText(p) else null
        return ViewOnceContent(text, bmp, p.optString("caption").takeIf { it.isNotEmpty() })
    }

    // ================================================================= Echtzeit-Ereignisse
    private fun handleEvent(ev: JSONObject) {
        when (ev.optString("type")) {
            "message" -> onIncoming(Msg.from(ev.getJSONObject("message")))
            "read" -> {
                val by = ev.optString("by"); val upTo = ev.optLong("up_to"); val now = System.currentTimeMillis()
                messages.update { mm -> mm + (by to mm[by].orEmpty().map { if (it.from == myId && it.ts <= upTo && it.readAt == null) it.copy(readAt = now) else it }) }
            }
            "gread" -> {
                val gid = ev.optString("group"); val by = ev.optString("by"); val upTo = ev.optLong("up_to")
                patchConv(gid) { c ->
                    c.copy(
                        members = c.members.map { if (it.id == by) it.copy(lastRead = maxOf(it.lastRead ?: 0, upTo)) else it },
                        unread = if (by == myId) 0 else c.unread, lastRead = if (by == myId) maxOf(c.lastRead, upTo) else c.lastRead,
                    )
                }
            }
            "viewed", "deleted" -> {
                val id = ev.optString("id"); val at = ev.optLong("at"); val viewed = ev.optString("type") == "viewed"
                val f = { m: Msg -> if (m.id != id) m else if (viewed) m.copy(envelope = null, viewedAt = at) else m.copy(envelope = null, deletedAt = at) }
                messages.update { mm -> mm.mapValues { (_, l) -> l.map(f) } }
                dec.update { it - id }
                scope.launch { withContext(Dispatchers.IO) { localDb.delete(myId, id) } }
                contactConvs = contactConvs.map { c -> c.copy(last = c.last?.let(f)) }
                groupConvs = groupConvs.map { c -> c.copy(last = c.last?.let(f)) }
                rebuild()
            }
            "typing" -> {
                val from = ev.optString("from"); val gid = if (ev.isNull("group")) null else ev.optString("group")
                val key = gid ?: from
                val on = ev.optString("state") == "typing"
                typing.update { t ->
                    val cur = (t[key] ?: emptyMap()).toMutableMap()
                    if (on) cur[from] = System.currentTimeMillis() + 6000 else cur.remove(from)
                    t + (key to cur)
                }
                if (gid == null) {
                    val pv = if (on && ev.has("preview") && !ev.isNull("preview")) ev.optString("preview") else ""
                    if (pv.isNotEmpty()) {
                        scope.launch {
                            val text = withContext(Dispatchers.Default) { decodePreview(from, pv) }
                            live.update { if (text.isNullOrEmpty()) it - key else it + (key to text) }
                        }
                    } else live.update { it - key }
                }
                if (on) scope.launch { delay(6200); pruneTyping() }
            }
            "contact_update" -> scope.launch { loadContacts() }
            "group_update" -> scope.launch { loadGroups() }
            "presence" -> {
                val id = ev.optString("id"); val on = ev.optBoolean("online")
                patchConv(id) { it.copy(online = on) }
                groupConvs = groupConvs.map { c -> c.copy(members = c.members.map { if (it.id == id) it.copy(online = on) else it }) }
                rebuild()
            }
            "cache_clear" -> clearDecrypted()
            "status_update", "status_view" -> scope.launch { loadStatuses() }
        }
    }

    private fun pruneTyping() {
        val now = System.currentTimeMillis()
        typing.update { t -> t.mapValues { (_, m) -> m.filterValues { it > now } }.filterValues { it.isNotEmpty() } }
        val active = typing.value.keys
        live.update { l -> l.filterKeys { it in active } }
    }

    private suspend fun decodePreview(from: String, envelope: String): String? {
        if (E2e.isV2(envelope)) return try { e2e.openPreview(from, envelope) } catch (_: Exception) { null }
        val id = identity ?: return null
        val pin = pins[from] ?: return null
        return try {
            val o = Crypto.openMessage(envelope, "preview", from, myId, myId, id.encPriv, Crypto.sigPub(pin.sigPub))
            if (o.payload.optString("t") == "draft") o.payload.optString("body") else null
        } catch (e: Exception) { null }
    }

    private fun onIncoming(m: Msg) {
        val convId = convOf(m)
        val incoming = m.from != myId
        val known = convs.value.any { it.id == convId }
        if (!known && m.group != null) { scope.launch { loadGroups() }; return }
        if (incoming) {
            typing.update { t -> t[convId]?.let { t + (convId to (it - (m.from ?: ""))) } ?: t }
            live.update { it - convId }
        }
        val visible = activeChat.value == convId && foreground
        if (incoming && !m.silent && m.system == null) {
            patchConv(convId) { it.copy(unread = if (visible) it.unread else it.unread + 1) }
        }
        addMessage(m)
        if (incoming && visible) scope.launch { markRead(convId) }
        if (incoming && !m.silent && m.system == null && !visible) notifyIncoming(m, convId)
    }

    private fun notifyIncoming(m: Msg, convId: String) {
        val c = convs.value.firstOrNull { it.id == convId } ?: return
        if (c.muted || !store.notifications || foreground) return
        scope.launch {
            val d = if (m.viewOnce) Dec(null, null) else (dec.value[m.id] ?: decodeNow(m).also { r -> dec.update { it + (m.id to r) }; persist(listOf(m to r)) })
            val body = when {
                store.hideNotifContent -> "Neue Nachricht"
                m.viewOnce -> "Einmalansicht"
                d.payload != null -> previewText(d.payload)
                else -> "Neue Nachricht"
            }
            notifier.message(convId, c.title, c.isGroup, nameOf(m.from), body, m.ts)
        }
    }

    private fun addMessage(m: Msg) {
        val convId = convOf(m)
        val cur = messages.value[convId] ?: if (convId == activeChat.value) emptyList() else null
        if (cur != null) {
            val i = cur.indexOfFirst { it.id == m.id }
            val next = if (i >= 0) cur.toMutableList().also { it[i] = m } else (cur + m).sortedBy { it.ts }
            messages.update { it + (convId to next) }
        }
        if (m.system != null) persist(listOf(m to null))
        if (!m.silent) patchConv(convId) { c -> if (c.last == null || c.last.ts <= m.ts || c.last.id == m.id) c.copy(last = m) else c }
        decodeAsync(listOf(m))
    }

    // ================================================================= Senden
    private fun groupRecipients(c: Conv): List<Crypto.Recipient> {
        val r = c.members.filter { it.id != myId && it.id !in changed && pins[it.id] != null }
            .map { Crypto.Recipient(it.id, pins[it.id]!!.encPub) }.toMutableList()
        r += Crypto.Recipient(myId, identity!!.encPubB64)
        return r
    }

    suspend fun sendPayload(
        convId: String, payload: JSONObject, silent: Boolean = false, files: List<String> = emptyList(), viewOnce: Boolean = false,
    ) {
        val c = convs.value.firstOrNull { it.id == convId } ?: throw ApiError(0, "Chat nicht gefunden")
        val ident = identity ?: throw ApiError(0, "Schlüssel fehlen")
        val m = me.value ?: throw ApiError(0, "Nicht angemeldet")
        val id = randomId()
        val to: String
        val recipients: List<Crypto.Recipient>
        if (c.isGroup) {
            to = "g:$convId"; recipients = groupRecipients(c)
        } else {
            val pin = pins[convId]
            if (c.status != "accepted" || pin == null) throw ApiError(0, "Kein Schlüssel für diesen Kontakt")
            if (convId in changed) throw ApiError(0, "Sicherheitsschlüssel geändert – bitte zuerst bestätigen")
            to = convId
            // Einmalansicht: nur für den Empfänger verschlüsselt – nicht für das eigene Gerät
            recipients = if (viewOnce) listOf(Crypto.Recipient(convId, pin.encPub))
            else listOf(Crypto.Recipient(convId, pin.encPub), Crypto.Recipient(myId, ident.encPubB64))
        }
        val vo = viewOnce && !c.isGroup
        val v2 = !c.isGroup && e2e.ready
        val envelope = if (v2) {
            try { e2e.sealDm(id, to, payload, vo) } catch (e: KeyChangedError) { throw ApiError(0, "Sicherheitsschlüssel geändert – bitte in den Kontaktdaten bestätigen") }
            catch (e: ProtoError) { throw ApiError(0, e.message ?: "Verschlüsselung fehlgeschlagen") }
        } else withContext(Dispatchers.Default) { Crypto.sealMessage(id, myId, to, payload, recipients, ident.sigPriv, m.keyVersion) }
        val local = Msg(id, myId, to, if (c.isGroup) convId else null, if (vo) null else envelope, vo, silent, System.currentTimeMillis(), null, null, null, null, null, pending = true)
        if (!vo) dec.update { it + (id to Dec(payload, null)) }
        outbox[id] = Outgoing(envelope, files, payload, v2, vo)
        addMessage(local)
        deliver(local, c.isGroup, convId, false)
    }

    private suspend fun deliver(local: Msg, group: Boolean, convId: String, retried: Boolean) {
        val out = outbox[local.id] ?: return
        try {
            val body = JSONObject().put("id", local.id).put("envelope", out.envelope).put("silent", local.silent).put("files", JSONArray(out.files))
            if (!group) body.put("to", local.to).put("view_once", local.viewOnce)
            val res = api.obj(if (group) "/groups/$convId/messages" else "/messages", "POST", body)
            outbox.remove(local.id)
            val sent = Msg.from(res)
            addMessage(sent)
            if (!local.viewOnce) persist(listOf(sent to Dec(out.payload, null)))
        } catch (e: ApiError) {
            if (e.status == 409) { outbox.remove(local.id); return }
            if (e.status == 412 && out.v2 && !retried) {
                // Geräteliste hat sich geändert: neu verschlüsseln und noch einmal senden
                out.envelope = e2e.sealDm(local.id, local.to, out.payload, out.viewOnce)
                deliver(if (out.viewOnce) local else local.copy(envelope = out.envelope), group, convId, true)
                return
            }
            if (group && e.status == 400 && !retried) {
                loadGroups()
                val g = convs.value.firstOrNull { it.id == convId }
                val ident = identity
                if (g != null && ident != null) {
                    out.envelope = withContext(Dispatchers.Default) {
                        Crypto.sealMessage(local.id, myId, local.to, out.payload, groupRecipients(g), ident.sigPriv, me.value!!.keyVersion)
                    }
                    deliver(local.copy(envelope = out.envelope), true, convId, true)
                    return
                }
            }
            addMessage(local.copy(pending = false, failed = true))
            throw e
        }
    }

    /** Web-Zugang für dieses Konto erlauben/sperren (nur in der Android-App möglich). Sperren entfernt alle Web-Sitzungen und -Geräte. */
    suspend fun setWebAccess(enabled: Boolean) {
        api.obj("/me/web-access", "PUT", JSONObject().put("enabled", enabled))
        me.value = me.value?.copy(webAccess = enabled)
    }

    suspend fun retry(m: Msg) {
        val convId = convOf(m)
        addMessage(m.copy(pending = true, failed = false))
        deliver(m, m.group != null, convId, false)
    }

    suspend fun sendText(convId: String, body: String, reply: ReplyRef?, viewOnce: Boolean = false) {
        val p = JSONObject().put("t", "text").put("body", body)
        if (store.linkPreviews && !viewOnce) {
            LinkPreview.firstUrl(body)?.let { url ->
                withTimeoutOrNull(6_000) { LinkPreview.fetch(url) }?.let { p.put("link", it) }
            }
        }
        if (reply != null && !viewOnce) p.put("reply", JSONObject().put("id", reply.id).put("from", reply.from ?: JSONObject.NULL).put("snippet", reply.snippet))
        sendPayload(convId, p, viewOnce = viewOnce)
    }

    suspend fun edit(convId: String, target: String, body: String) =
        sendPayload(convId, JSONObject().put("t", "edit").put("target", target).put("body", body), silent = true)

    suspend fun react(convId: String, target: String, emoji: String) =
        sendPayload(convId, JSONObject().put("t", "reaction").put("target", target).put("emoji", emoji), silent = true)

    suspend fun deleteMessage(m: Msg) {
        val path = if (m.group != null) "/groups/${m.group}/messages/${m.id}" else "/messages/${m.id}"
        api.call(path, "DELETE")
    }

    // ----------------------------------------------------------------- Anhänge
    private fun newUpload(convId: String, label: String): String {
        val id = randomId()
        uploads.update { it + UploadInfo(id, convId, label, 0f) }
        return id
    }

    private fun progress(id: String, p: Float) =
        uploads.update { l -> l.map { if (it.id == id) UploadInfo(it.id, it.convId, it.label, p) else it } }

    private fun endUpload(id: String) { uploadJobs.remove(id); uploads.update { l -> l.filter { it.id != id } } }

    private val uploadJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    private suspend fun registerUpload(id: String) {
        kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.let { uploadJobs[id] = it }
    }

    /** Bricht das Senden eines Anhangs ab (Verschlüsselung und Upload). */
    fun cancelUpload(id: String) {
        uploadJobs.remove(id)?.cancel()
        endUpload(id)
    }

    private suspend fun encryptAndUpload(plain: File, uploadId: String): Pair<String, Crypto.FileKey> = withContext(Dispatchers.IO) {
        val enc = File(app.cacheDir, "up_${randomId()}")
        try {
            val total = plain.length().coerceAtLeast(1)
            val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            val fk = plain.inputStream().use { Crypto.encryptFile(it, enc, plain.length()) { n -> job?.ensureActive(); progress(uploadId, 0.15f * n / total) } }
            val id = api.upload(enc) { progress(uploadId, 0.15f + 0.85f * it) }
            id to fk
        } finally {
            enc.delete()
        }
    }

    private fun queryName(uri: Uri): Pair<String, Long> {
        var name = "datei"; var size = -1L
        app.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni) ?: name
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        return name to size
    }

    suspend fun sendFile(convId: String, uri: Uri) {
        val (name, size) = queryName(uri)
        if (size > maxUpload - 64 * 1024) throw ApiError(0, "„$name“ ist zu groß (max. ${maxUpload / 1024 / 1024} MB)")
        val mime = app.contentResolver.getType(uri) ?: "application/octet-stream"
        val up = newUpload(convId, name)
        registerUpload(up)
        val tmp = File(app.cacheDir, "src_${randomId()}")
        try {
            withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } }
            val video = isVideo(name, mime)
            val realMime = if (video && !mime.startsWith("video/")) videoMimeByName(name) else mime
            val info = if (video) withContext(Dispatchers.IO) { videoInfo(tmp) } else null
            val (fid, fk) = encryptAndUpload(tmp, up)
            val meta = FileMeta(fid, fk.key, fk.nonce, fk.chunk, tmp.length(), realMime, name, fk.psize)
            endUpload(up)
            keepOwnCopy(fid, tmp)
            val p = JSONObject().put("t", "file").put("file", meta.toJson())
            if (info != null) {
                p.put("w", info.w).put("h", info.h).put("duration", info.duration)
                info.thumb?.let { p.put("thumb", it) }
            }
            sendPayload(convId, p, files = listOf(fid))
        } finally {
            endUpload(up); tmp.delete()
        }
    }

    private val VIDEO_EXT = setOf("mp4", "m4v", "mov", "3gp", "mkv", "webm", "avi")

    private fun isVideo(name: String, mime: String) =
        mime.startsWith("video/") || name.substringAfterLast('.', "").lowercase() in VIDEO_EXT

    private fun videoMimeByName(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "mov" -> "video/quicktime"; "3gp" -> "video/3gpp"
        "avi" -> "video/x-msvideo"; else -> "video/mp4"
    }

    private class VideoInfo(val w: Int, val h: Int, val duration: Double, val thumb: String?)

    /** Liest Größe, Dauer und ein Vorschaubild (klein, passt in die verschlüsselte Nachricht) aus einem Video. */
    private fun videoInfo(f: File): VideoInfo? {
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            var w = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            val ms = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = r.getFrameAtTime(minOf(1_000_000L, ms * 100), android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            val thumb = frame?.let { b ->
                val s = 96f / maxOf(b.width, b.height)
                val t = Bitmap.createScaledBitmap(b, maxOf(1, (b.width * s).toInt()), maxOf(1, (b.height * s).toInt()), true)
                val bos = ByteArrayOutputStream()
                t.compress(Bitmap.CompressFormat.JPEG, 60, bos)
                "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            }
            VideoInfo(w, h, ms / 1000.0, thumb)
        } catch (e: Exception) {
            null
        } finally {
            try { r.release() } catch (e: Exception) { }
        }
    }

    suspend fun sendImage(convId: String, uri: Uri, viewOnce: Boolean = false) {
        val up = newUpload(convId, if (viewOnce) "Einmalansicht-Foto" else "Foto")
        registerUpload(up)
        val tmp = File(app.cacheDir, "img_${randomId()}.jpg")
        try {
            val prepared = withContext(Dispatchers.IO) { prepareImage(uri, tmp) }
            val (fid, fk) = encryptAndUpload(tmp, up)
            val meta = FileMeta(fid, fk.key, fk.nonce, fk.chunk, tmp.length(), "image/jpeg", "foto.jpg", fk.psize)
            endUpload(up)
            if (!viewOnce) keepOwnCopy(fid, tmp)
            val p = JSONObject().put("t", "image").put("file", meta.toJson()).put("w", prepared.w).put("h", prepared.h)
                .put("thumb", if (viewOnce) JSONObject.NULL else prepared.thumb).put("compressed", prepared.compressed)
            sendPayload(convId, p, files = listOf(fid), viewOnce = viewOnce)
        } finally {
            endUpload(up); tmp.delete()
        }
    }

    private class Prepared(val w: Int, val h: Int, val thumb: String, val compressed: Boolean)

    /** Kodiert das Bild neu (entfernt EXIF/GPS), skaliert auf max. 2560 px und erzeugt ein Mini-Vorschaubild. */
    private fun prepareImage(uri: Uri, dst: File): Prepared {
        val cr = app.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        val maxSide = 2560
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2) sample *= 2
        var bmp = cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: throw ApiError(0, "Bild konnte nicht gelesen werden")
        val orientation = try {
            cr.openInputStream(uri)!!.use { android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1) }
        } catch (e: Exception) { 1 }
        val rot = when (orientation) { 6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f }
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
        if (rot != 0f || scale < 1f) {
            val mx = Matrix().apply { postRotate(rot); postScale(scale, scale) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mx, true)
        }
        var q = 88
        do {
            dst.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, q, it) }
            q -= 10
        } while (dst.length() > 2_500_000 && q > 40)
        val ts = 24f / maxOf(bmp.width, bmp.height)
        val th = Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * ts).toInt()), maxOf(1, (bmp.height * ts).toInt()), true)
        val bos = ByteArrayOutputStream()
        th.compress(Bitmap.CompressFormat.JPEG, 60, bos)
        val thumb = "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        return Prepared(bmp.width, bmp.height, thumb, scale < 1f || bounds.outWidth * bounds.outHeight > 4_000_000)
    }

    suspend fun sendVoice(convId: String, file: File, durationSec: Double, wave: List<Double>) {
        val up = newUpload(convId, "Sprachnachricht")
        registerUpload(up)
        try {
            val (fid, fk) = encryptAndUpload(file, up)
            val meta = FileMeta(fid, fk.key, fk.nonce, fk.chunk, file.length(), "audio/mp4", "sprachnachricht", fk.psize)
            endUpload(up)
            keepOwnCopy(fid, file)
            val p = JSONObject().put("t", "voice").put("file", meta.toJson()).put("duration", durationSec).put("wave", JSONArray(wave))
            sendPayload(convId, p, files = listOf(fid))
        } finally {
            endUpload(up); file.delete()
        }
    }

    /** Lädt und entschlüsselt einen Anhang (Cache im App-Verzeichnis). */
    private fun mediaDir() = File(app.filesDir, "media").apply { mkdirs() }
    private fun plainDir() = File(app.cacheDir, "plain").apply { mkdirs() }

    /** Bereits lokal vorhandene (entschlüsselte) Datei oder null. */
    fun localFile(meta: FileMeta): File? =
        listOf(File(File(app.filesDir, "media"), meta.id), File(File(app.cacheDir, "plain"), meta.id)).firstOrNull { it.exists() && it.length() > 0 }

    suspend fun getFile(meta: FileMeta, onProgress: (Float) -> Unit = {}): File = fileLock.withLock {
        localFile(meta)?.let { return@withLock it }
        val dir = if (store.keepMedia) mediaDir() else plainDir()
        val plain = File(dir, meta.id)
        withContext(Dispatchers.IO) {
            val enc = File(app.cacheDir, "dl_${meta.id}")
            try {
                api.download("/files/${meta.id}", enc) { onProgress(it * 0.7f) }
                val tmp = File(dir, meta.id + ".part")
                tmp.outputStream().buffered().use { Crypto.decryptFile(enc, Crypto.FileKey(meta.key, meta.nonce, meta.chunk), it, meta.size) { p -> onProgress(0.7f + 0.3f * p) } }
                tmp.renameTo(plain)
            } finally {
                enc.delete()
            }
        }
        plain
    }

    /** Legt die eigene (gesendete) Datei in den Cache, damit sie nicht erneut heruntergeladen werden muss. */
    private fun keepOwnCopy(id: String, src: File) {
        try {
            val dst = File(if (store.keepMedia) mediaDir() else plainDir(), id)
            if (!dst.exists()) src.copyTo(dst)
        } catch (e: Exception) { /* nur Komfort */ }
    }

    /** Kopie mit richtigem Dateinamen für „Teilen“ (über den FileProvider). */
    suspend fun shareUri(meta: FileMeta): Uri {
        val f = getFile(meta)
        return withContext(Dispatchers.IO) {
            val dir = File(app.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val safe = meta.name.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "datei" }
            val out = File(dir, safe)
            f.copyTo(out, overwrite = true)
            androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", out)
        }
    }

    // ================================================================= Status (24 Stunden, Ende-zu-Ende-verschlüsselt)
    suspend fun loadStatuses() {
        try {
            val list = api.arr("/status").objects().map {
                StatusItem(
                    it.getString("id"), it.getString("user_id"), it.getString("envelope"), it.optLong("ts"), it.optLong("expires_at"),
                    it.optBoolean("seen"), if (it.isNull("views")) null else it.optInt("views"),
                )
            }
            statuses.value = list
            val have = statusDec.value
            val todo = list.filter { it.id !in have }
            val ids = list.map { it.id }.toSet()
            if (todo.isNotEmpty()) {
                val res = withContext(Dispatchers.Default) { todo.associate { s -> s.id to decodeStatus(s) } }
                statusDec.update { cur -> (cur + res).filterKeys { it in ids } }
            } else statusDec.update { cur -> cur.filterKeys { it in ids } }
        } catch (e: ApiError) {
            if (e.status == 401) sessionExpired()
        }
    }

    private fun decodeStatus(s: StatusItem): Dec {
        val id = identity ?: return Dec(null, "Schlüssel fehlen")
        return try {
            val vk = verifyKeyFor(s.userId, Crypto.envelopeKeyVersion(s.envelope))
            Dec(Crypto.openMessage(s.envelope, s.id, s.userId, "status", myId, id.encPriv, vk).payload, null)
        } catch (e: CryptoError) {
            Dec(null, e.message)
        } catch (e: Exception) {
            Dec(null, "Nicht entschlüsselbar")
        }
    }

    private suspend fun postStatus(payload: JSONObject, files: List<String> = emptyList()) {
        val ident = identity ?: throw ApiError(0, "Schlüssel fehlen")
        val m = me.value ?: throw ApiError(0, "Nicht angemeldet")
        val id = randomId()
        val recipients = contactConvs.filter { it.status == "accepted" && it.id !in changed && pins[it.id] != null }
            .map { Crypto.Recipient(it.id, pins[it.id]!!.encPub) } + Crypto.Recipient(myId, ident.encPubB64)
        val envelope = withContext(Dispatchers.Default) { Crypto.sealMessage(id, myId, "status", payload, recipients, ident.sigPriv, m.keyVersion) }
        api.obj("/status", "POST", JSONObject().put("id", id).put("envelope", envelope).put("files", JSONArray(files)))
        statusDec.update { it + (id to Dec(payload, null)) }
        loadStatuses()
    }

    suspend fun postStatusText(body: String, bg: Int) = postStatus(JSONObject().put("t", "text").put("body", body.trim()).put("bg", bg))

    suspend fun postStatusPhoto(uri: Uri, caption: String) {
        val up = newUpload("status", "Status-Foto")
        registerUpload(up)
        val tmp = File(app.cacheDir, "st_${randomId()}.jpg")
        try {
            val prepared = withContext(Dispatchers.IO) { prepareImage(uri, tmp) }
            val (fid, fk) = encryptAndUpload(tmp, up)
            val meta = FileMeta(fid, fk.key, fk.nonce, fk.chunk, tmp.length(), "image/jpeg", "status.jpg", fk.psize)
            endUpload(up)
            postStatus(
                JSONObject().put("t", "image").put("file", meta.toJson()).put("w", prepared.w).put("h", prepared.h)
                    .put("thumb", prepared.thumb).put("caption", caption.trim()),
                listOf(fid),
            )
        } finally {
            endUpload(up); tmp.delete()
        }
    }

    suspend fun markStatusSeen(id: String) {
        statuses.update { l -> l.map { if (it.id == id) it.copy(seen = true) else it } }
        try { api.call("/status/$id/view", "POST") } catch (e: ApiError) { /* egal */ }
    }

    suspend fun deleteStatus(id: String) {
        api.call("/status/$id", "DELETE")
        loadStatuses()
    }

    class StatusViews(val viewers: List<Pair<String, Long>>, val total: Int)

    suspend fun statusViews(id: String): StatusViews {
        val o = api.obj("/status/$id/views")
        val v = (o.optJSONArray("viewers") ?: JSONArray()).objects().map { it.optString("username") to it.optLong("viewed_at") }
        return StatusViews(v, o.optInt("total"))
    }

    // ================================================================= QR-Anmeldung
    class LinkRequest(val id: String, val secret: String, val payload: String, val expiresAt: Long, val pair: Crypto.LinkPair)

    /** Dieses Gerät zeigt einen QR-Code, ein angemeldetes Gerät (z. B. Vela-Web) scannt und bestätigt ihn. */
    suspend fun linkNew(): LinkRequest {
        val pair = withContext(Dispatchers.Default) { Crypto.newLinkPair() }
        val o = api.obj("/link/new", "POST", JSONObject().put("pub", pair.pubB64url))
        return LinkRequest(o.getString("id"), o.getString("secret"), o.getString("payload"), System.currentTimeMillis() + o.optLong("expires_in", 120) * 1000, pair)
    }

    /** Wartet auf die Bestätigung, holt Sitzung und Schlüsselpaket ab und meldet an. Wirft [ApiError] mit lesbarer Meldung. */
    suspend fun linkWaitAndLogin(req: LinkRequest, alive: () -> Boolean) {
        while (true) {
            delay(1500)
            if (!alive()) throw ApiError(0, "Abgebrochen")
            val st = api.obj("/link/status?id=${req.id}&secret=${java.net.URLEncoder.encode(req.secret, "UTF-8")}").optString("status")
            when (st) {
                "approved" -> break
                "denied" -> throw ApiError(0, "Auf dem anderen Gerät abgelehnt")
                "expired", "claimed" -> throw ApiError(0, "Der QR-Code ist abgelaufen")
            }
        }
        val r = api.obj("/link/claim", "POST", JSONObject().put("id", req.id).put("secret", req.secret))
        val bundle = try {
            JSONObject(Crypto.linkClaim(req.pair, req.id, r.getString("phone_pub"), r.getString("iv"), r.getString("ct")))
        } catch (e: CryptoError) { throw ApiError(0, e.message ?: "Entschlüsselung fehlgeschlagen") }
        val userId = r.getString("user_id")
        if (bundle.optString("userId") != userId) throw ApiError(0, "Schlüsselpaket gehört zu einem anderen Konto")
        val identJson = bundle.opt("identity").let { if (it is JSONObject) it.toString() else it?.toString().orEmpty() }
        try { Crypto.parseIdentity(identJson) } catch (e: Exception) { throw ApiError(0, "Schlüsselpaket unvollständig") }
        store.saveIdentity(userId, identJson, bundle.optInt("keyVersion", 1))
        val o = api.obj("/me")
        store.cachedMe = o.toString()
        afterAuth(Me.from(o))
    }

    /** Dieses (angemeldete) Gerät bestätigt einen QR-Code, den ein neues Gerät zeigt. */
    suspend fun linkInfo(id: String): JSONObject = api.obj("/link/info?id=$id")

    suspend fun linkApprove(id: String, pub: String) {
        val ident = identity ?: throw ApiError(0, "Schlüssel fehlen")
        val m = me.value ?: throw ApiError(0, "Nicht angemeldet")
        val kv = store.loadIdentity(m.id)?.keyVersion ?: m.keyVersion
        val bundle = JSONObject().put("identity", JSONObject(ident.json)).put("keyVersion", kv).put("userId", m.id).put("username", m.username)
        val ap = withContext(Dispatchers.Default) { Crypto.linkApprove(id, pub, bundle.toString()) }
        api.obj("/link/approve", "POST", JSONObject().put("id", id).put("pub", ap.phonePub).put("iv", ap.iv).put("ct", ap.ct))
    }

    suspend fun linkDeny(id: String) { try { api.call("/link/deny", "POST", JSONObject().put("id", id)) } catch (e: ApiError) { } }

    // ================================================================= Schlüsseltresor
    suspend fun refreshVaultStatus() {
        vaultEnabled.value = try { api.obj("/vault/status").optBoolean("enabled") } catch (e: Exception) { vaultEnabled.value }
    }

    /** Tresor einrichten/ersetzen: Passwort wie beim Login, plus frischer 2FA-Code. */
    suspend fun vaultEnable(password: String, code: String) {
        val m = me.value ?: throw ApiError(0, "Nicht angemeldet")
        val ident = identity ?: throw ApiError(0, "Schlüssel fehlen")
        val k = Kdf.newParams()
        val d = withContext(Dispatchers.Default) { Kdf.derive(password, k) }
        val blob = Kdf.seal(ident.json, d.wrap, m.username)
        api.obj("/vault", "PUT", JSONObject().put("password", password).put("code", code.filter { it.isDigit() }).put("kdf", Kdf.toJson(k)).put("blob", blob).put("auth", d.authHex))
        vaultEnabled.value = true
    }

    suspend fun vaultDisable(password: String, code: String) {
        api.obj("/vault/disable", "POST", JSONObject().put("password", password).put("code", code.filter { it.isDigit() }))
        vaultEnabled.value = false
    }

    // ================================================================= Kontakte / Gruppen / Einstellungen
    suspend fun addContact(username: String) { api.call("/contacts", "POST", JSONObject().put("username", username.trim())); loadContacts() }
    suspend fun acceptContact(id: String) { api.call("/contacts/$id/accept", "POST"); loadContacts() }
    suspend fun removeContact(id: String) { api.call("/contacts/$id", "DELETE"); if (activeChat.value == id) activeChat.value = null; loadContacts() }

    suspend fun patchConvFlags(c: Conv, archived: Boolean? = null, pinned: Boolean? = null, muted: Boolean? = null) {
        val b = JSONObject()
        archived?.let { b.put("archived", it) }; pinned?.let { b.put("pinned", it) }; muted?.let { b.put("muted", it) }
        api.call(if (c.isGroup) "/groups/${c.id}/me" else "/contacts/${c.id}", "PATCH", b)
        patchConv(c.id) { it.copy(archived = archived ?: it.archived, pinned = pinned ?: it.pinned, muted = muted ?: it.muted) }
    }

    suspend fun setTtl(c: Conv, ttl: Int) {
        if (c.isGroup) api.call("/groups/${c.id}", "PATCH", JSONObject().put("ttl", ttl))
        else api.call("/contacts/${c.id}/ttl", "PUT", JSONObject().put("ttl", ttl))
        refreshAll()
    }

    suspend fun createGroup(name: String, description: String, members: List<String>) {
        api.call("/groups", "POST", JSONObject().put("name", name.trim()).put("description", description.trim()).put("members", JSONArray(members)))
        loadGroups()
    }

    suspend fun patchGroup(gid: String, name: String? = null, description: String? = null, onlyAdmins: Boolean? = null) {
        val b = JSONObject()
        name?.let { b.put("name", it.trim()) }; description?.let { b.put("description", it.trim()) }; onlyAdmins?.let { b.put("only_admins", it) }
        api.call("/groups/$gid", "PATCH", b); loadGroups()
    }

    suspend fun addMembers(gid: String, ids: List<String>) { api.call("/groups/$gid/members", "POST", JSONObject().put("members", JSONArray(ids))); loadGroups() }
    suspend fun removeMember(gid: String, uid: String) { api.call("/groups/$gid/members/$uid", "DELETE"); loadGroups() }
    suspend fun setRole(gid: String, uid: String, admin: Boolean) { api.call("/groups/$gid/members/$uid/role", "PUT", JSONObject().put("admin", admin)); loadGroups() }
    suspend fun leaveGroup(gid: String) { removeMember(gid, myId); if (activeChat.value == gid) activeChat.value = null }

    suspend fun saveSettings(s: Settings) {
        api.call("/me/settings", "PUT", s.toJson())
        me.update { it?.copy(settings = s) }
    }

    /** Profilbild (groupId == null) oder Gruppenbild setzen. */
    suspend fun setAvatar(uri: Uri, groupId: String? = null) {
        val bytes = withContext(Dispatchers.IO) {
            try { squareJpeg(app.contentResolver, uri) } catch (e: IllegalArgumentException) { throw ApiError(0, e.message ?: "Bild ungültig") }
        }
        if (groupId == null) {
            val res = api.postRaw("/me/avatar", bytes, "image/jpeg")
            me.update { it?.copy(avatarVersion = res.optInt("avatar_version", (it.avatarVersion) + 1)) }
        } else {
            api.postRaw("/groups/$groupId/avatar", bytes, "image/jpeg")
            loadGroups()
        }
    }

    suspend fun removeAvatar() {
        val res = api.obj("/me/avatar", "DELETE")
        me.update { it?.copy(avatarVersion = res.optInt("avatar_version", 0)) }
    }

    // ----------------------------------------------------------------- Transkription
    private val transcriber = Transcriber(app, store)
    val transcripts = MutableStateFlow<Map<String, String>>(emptyMap())

    suspend fun transcribe(meta: FileMeta): String {
        transcripts.value[meta.id]?.let { return it }
        val f = getFile(meta)
        val text = transcriber.run(f, meta.mime).ifBlank { "(keine Sprache erkannt)" }
        transcripts.update { it + (meta.id to text) }
        return text
    }

    fun setHidePreviews(on: Boolean) { store.hideListPreview = on; hidePreviews.value = on }
    fun setHideContent(on: Boolean) { store.hideContentInChats = on; hideContent.value = on }

    suspend fun saveAbout(about: String) {
        api.call("/me/profile", "PUT", JSONObject().put("about", about))
        me.update { it?.copy(about = about) }
    }

    /** Tipp-Ereignis senden. Bei aktiviertem Live-Typing geht der (Ende-zu-Ende-verschlüsselte) Entwurf mit. */
    fun sendTyping(convId: String, on: Boolean, text: String = "") {
        val c = convs.value.firstOrNull { it.id == convId } ?: return
        val m = me.value ?: return
        if (!m.settings.typingIndicator) return
        val o = JSONObject().put("type", "typing").put("state", if (on) "typing" else "stop")
        if (c.isGroup) {
            o.put("group", convId)
        } else {
            o.put("to", convId)
            val pin = pins[convId]
            val ident = identity
            if (on && m.settings.liveTyping && text.isNotBlank() && e2e.ready) {
                scope.launch {
                    val env = try { e2e.sealPreview(convId, text.takeLast(280)) } catch (_: Exception) { null }
                    ws.send(if (env != null) o.put("preview", env) else o)
                }
                return
            }
            if (on && m.settings.liveTyping && text.isNotBlank() && pin != null && ident != null && convId !in changed) {
                scope.launch {
                    val env = withContext(Dispatchers.Default) {
                        Crypto.sealMessage(
                            "preview", myId, convId, JSONObject().put("t", "draft").put("body", text.takeLast(280)),
                            listOf(Crypto.Recipient(convId, pin.encPub)), ident.sigPriv, m.keyVersion,
                        )
                    }
                    ws.send(o.put("preview", env))
                }
                return
            }
        }
        ws.send(o)
    }

    suspend fun avatar(id: String, group: Boolean): ByteArray? = api.bytes(if (group) "/groups/$id/avatar" else "/avatars/$id")

    fun setBackground(on: Boolean) {
        store.background = on
        if (!on) KeepAliveService.stop(app) else if (!foreground && phase.value == Phase.Ready) KeepAliveService.start(app)
    }

    /** App im Vordergrund: keine Dienst-Benachrichtigung nötig. */
    fun onForeground() {
        foreground = true
        KeepAliveService.stop(app)
        if (phase.value == Phase.Ready) { notifier.cancelAll() }
    }

    /** App im Hintergrund: Dienst hält die Verbindung (Android verlangt dafür eine – möglichst unauffällige – Benachrichtigung). */
    fun onBackground() {
        foreground = false
        if (phase.value == Phase.Ready && store.background) KeepAliveService.start(app)
    }

    private suspend fun awaitReady(ms: Long) {
        withTimeout(ms) { while (!(phase.value == Phase.Ready && convs.value.isNotEmpty())) delay(150) }
    }

    /** Antwort aus dem Benachrichtigungsmenü: senden, als gelesen markieren, Benachrichtigung aktualisieren. */
    suspend fun replyFromNotification(convId: String, text: String) {
        try {
            awaitReady(25_000)
            sendText(convId, text, null)
            markReadFor(convId)
            notifier.replied(convId, text)
        } catch (e: Exception) {
            notifier.replyFailed(convId)
        }
    }

    suspend fun readFromNotification(convId: String) {
        try { markReadFor(convId) } catch (e: Exception) { /* beim nächsten Öffnen */ }
        notifier.cancel(convId)
    }

    private suspend fun markReadFor(convId: String) {
        awaitReady(25_000)
        if (messages.value[convId] == null) loadMessages(convId, reset = true)
        markRead(convId)
    }

    fun typingNames(convId: String): List<String> {
        val now = System.currentTimeMillis()
        return typing.value[convId].orEmpty().filterValues { it > now }.keys.map { nameOf(it) }
    }
}

fun previewText(p: JSONObject): String = when (p.optString("t")) {
    "text" -> p.optString("body")
    "image" -> "Foto" + p.optString("caption").let { if (it.isNotEmpty()) ": $it" else "" }
    "file" -> if (p.optJSONObject("file")?.optString("mime").orEmpty().startsWith("video/")) "Video" else p.optJSONObject("file")?.optString("name") ?: "Datei"
    "voice" -> "Sprachnachricht"
    else -> ""
}
