package de.cracky.vela.data

import org.json.JSONArray
import org.json.JSONObject

fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() || has(key) }
fun JSONObject.longOrNull(key: String): Long? = if (isNull(key) || !has(key)) null else optLong(key)
fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

data class Settings(
    val readReceipts: Boolean = true,
    val typingIndicator: Boolean = true,
    val liveTyping: Boolean = false,
    val showOnline: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().put("read_receipts", readReceipts).put("typing_indicator", typingIndicator)
        .put("live_typing", liveTyping).put("show_online", showOnline)

    companion object {
        fun from(o: JSONObject?) = Settings(
            o?.optBoolean("read_receipts", true) ?: true, o?.optBoolean("typing_indicator", true) ?: true,
            o?.optBoolean("live_typing", false) ?: false, o?.optBoolean("show_online", true) ?: true,
        )
    }
}

data class Me(
    val id: String, val username: String, val email: String, val keyBits: Int, val keyVersion: Int,
    val encPub: String, val sigPub: String, val about: String, val avatarVersion: Int, val settings: Settings,
    val full: Boolean, val webAccess: Boolean = false,
) {
    companion object {
        fun from(o: JSONObject) = Me(
            o.getString("id"), o.getString("username"), o.optString("email"), o.optInt("key_bits"), o.optInt("key_version", 1),
            o.getString("enc_pub"), o.getString("sig_pub"), o.optString("about"), o.optInt("avatar_version"),
            Settings.from(o.optJSONObject("settings")), o.optBoolean("full"), o.optBoolean("web_access"),
        )
    }
}

data class Msg(
    val id: String,
    val from: String?,
    val to: String,
    val group: String?,
    val envelope: String?,
    val viewOnce: Boolean,
    val silent: Boolean,
    val ts: Long,
    val readAt: Long?,
    val viewedAt: Long?,
    val deletedAt: Long?,
    val expiresAt: Long?,
    val system: JSONObject?,
    val pending: Boolean = false,
    val failed: Boolean = false,
) {
    /** Serverähnliche JSON-Darstellung (ohne Umschlag) für die lokale Ablage. */
    fun toJson(): JSONObject = JSONObject().put("id", id).put("from", from ?: JSONObject.NULL).put("to", to)
        .put("group", group ?: JSONObject.NULL).put("view_once", viewOnce).put("silent", silent).put("ts", ts)
        .put("read_at", readAt ?: JSONObject.NULL).put("viewed_at", viewedAt ?: JSONObject.NULL)
        .put("deleted_at", deletedAt ?: JSONObject.NULL).put("expires_at", expiresAt ?: JSONObject.NULL)
        .put("system", system ?: JSONObject.NULL)

    companion object {
        fun from(o: JSONObject) = Msg(
            id = o.getString("id"),
            from = if (o.isNull("from")) null else o.optString("from"),
            to = o.optString("to"),
            group = if (o.isNull("group")) null else o.optString("group"),
            envelope = if (o.isNull("envelope")) null else o.optString("envelope"),
            viewOnce = o.optBoolean("view_once"),
            silent = o.optBoolean("silent"),
            ts = o.optLong("ts"),
            readAt = o.longOrNull("read_at"),
            viewedAt = o.longOrNull("viewed_at"),
            deletedAt = o.longOrNull("deleted_at"),
            expiresAt = o.longOrNull("expires_at"),
            system = o.optJSONObject("system"),
        )
    }
}

data class Member(
    val id: String, val username: String, val role: String, val joinedAt: Long,
    val encPub: String, val sigPub: String, val keyBits: Int, val keyVersion: Int,
    val avatarVersion: Int, val about: String, val lastRead: Long?, val online: Boolean, val isContact: Boolean,
) {
    companion object {
        fun from(o: JSONObject) = Member(
            o.getString("id"), o.optString("username"), o.optString("role", "member"), o.optLong("joined_at"),
            o.optString("enc_pub"), o.optString("sig_pub"), o.optInt("key_bits"), o.optInt("key_version", 1),
            o.optInt("avatar_version"), o.optString("about"), o.longOrNull("last_read"), o.optBoolean("online"), o.optBoolean("contact"),
        )
    }
}

/** Einzelchat (Kontakt) oder Gruppe – gemeinsame Darstellung für Liste und Chat. */
data class Conv(
    val id: String,
    val isGroup: Boolean,
    val title: String,
    /** accepted | pending_in | pending_out (Gruppen: immer accepted) */
    val status: String,
    val archived: Boolean,
    val pinned: Boolean,
    val muted: Boolean,
    val unread: Int,
    val last: Msg?,
    val ttl: Int,
    val avatarVersion: Int,
    val about: String,
    val online: Boolean,
    val since: Long,
    val members: List<Member> = emptyList(),
    val role: String = "member",
    val onlyAdmins: Boolean = false,
    val keyChanged: Boolean = false,
    val verified: Boolean = false,
    val keyBits: Int = 0,
    val lastRead: Long = 0,
)

/** Entschlüsselte Nachricht oder Fehlertext. */
class Dec(val payload: JSONObject?, val error: String?)

/** Angehefteter Schlüssel eines Kontakts (Trust on first use). */
data class Pin(
    val encPub: String, val sigPub: String, val keyVersion: Int, val bits: Int,
    val verified: Boolean, val history: Map<Int, String>,
) {
    fun toJson(): String = JSONObject().put("encPub", encPub).put("sigPub", sigPub).put("keyVersion", keyVersion)
        .put("bits", bits).put("verified", verified)
        .put("history", JSONObject().also { h -> history.forEach { (k, v) -> h.put(k.toString(), v) } }).toString()

    companion object {
        fun from(s: String): Pin {
            val o = JSONObject(s)
            val h = o.optJSONObject("history") ?: JSONObject()
            val map = HashMap<Int, String>()
            for (k in h.keys()) k.toIntOrNull()?.let { map[it] = h.getString(k) }
            return Pin(o.getString("encPub"), o.getString("sigPub"), o.optInt("keyVersion", 1), o.optInt("bits"), o.optBoolean("verified"), map)
        }
    }
}

data class StatusItem(
    val id: String, val userId: String, val envelope: String, val ts: Long, val expiresAt: Long, val seen: Boolean, val views: Int?,
)

class TotpSetup(val secret: String, val uri: String)

/** Anhang-Metadaten aus dem Nachrichteninhalt. */
data class FileMeta(val id: String, val key: String, val nonce: String, val chunk: Int, val size: Long, val mime: String, val name: String, val psize: Long = 0) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("key", key).put("nonce", nonce).put("chunk", chunk)
        .put("size", size).put("mime", mime).put("name", name).also { if (psize > 0) it.put("psize", psize) }

    companion object {
        fun from(o: JSONObject) = FileMeta(
            o.getString("id"), o.getString("key"), o.getString("nonce"), o.optInt("chunk", 1 shl 20),
            o.optLong("size"), o.optString("mime", "application/octet-stream"), o.optString("name", "datei"), o.optLong("psize"),
        )
    }
}

data class ReplyRef(val id: String, val from: String?, val snippet: String)

val TTL_CHOICES = listOf(0 to "Aus", 3600 to "1 Stunde", 86400 to "24 Stunden", 7 * 86400 to "7 Tage", 90 * 86400 to "90 Tage")
fun ttlLabel(ttl: Int): String = TTL_CHOICES.firstOrNull { it.first == ttl }?.second ?: "$ttl s"
