package de.cracky.vela.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import de.cracky.vela.core.Crypto
import de.cracky.vela.core.b64
import de.cracky.vela.core.unb64
import de.cracky.vela.core.utf8
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Lokaler Speicher. Die privaten Schlüssel liegen nur mit einem im Android-Keystore
 * gebundenen (nicht auslesbaren) AES-Schlüssel verschlüsselt auf dem Gerät.
 */
class LocalStore(ctx: Context) {
    val prefs: SharedPreferences = ctx.getSharedPreferences("vela", Context.MODE_PRIVATE)
    private val alias = "vela_stash_v1"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build(),
        )
        return g.generateKey()
    }

    fun saveIdentity(userId: String, identityJson: String, keyVersion: Int) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        c.updateAAD("vela-stash-v1|$userId".utf8())
        val ct = c.doFinal(JSONObject().put("identity", identityJson).put("kv", keyVersion).toString().utf8())
        prefs.edit().putString("stash:$userId", c.iv.b64() + "|" + ct.b64()).apply()
    }

    // ---- Ratchet-Zustand (Sitzungen, Prekeys, Pins): mit dem Keystore-Schlüssel verschlüsselt, pro Konto getrennt
    fun putSecret(acct: String, label: String, text: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        c.updateAAD("vela-e2e-v1|$acct|$label".utf8())
        val ct = c.doFinal(text.utf8())
        prefs.edit().putString("e2e:$acct:$label", c.iv.b64() + "|" + ct.b64()).commit()   // commit: Ratchet-Zustand darf nie verloren gehen
    }

    fun getSecret(acct: String, label: String): String? {
        val s = prefs.getString("e2e:$acct:$label", null) ?: return null
        return try {
            val (iv, ct) = s.split("|")
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv.unb64()))
            c.updateAAD("vela-e2e-v1|$acct|$label".utf8())
            String(c.doFinal(ct.unb64()), Charsets.UTF_8)
        } catch (e: Exception) { null }
    }

    fun delSecret(acct: String, label: String) { prefs.edit().remove("e2e:$acct:$label").commit() }

    class Stash(val identity: Crypto.Identity, val keyVersion: Int)

    fun loadIdentity(userId: String): Stash? {
        val s = prefs.getString("stash:$userId", null) ?: return null
        return try {
            val (iv, ct) = s.split("|")
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv.unb64()))
            c.updateAAD("vela-stash-v1|$userId".utf8())
            val o = JSONObject(String(c.doFinal(ct.unb64()), Charsets.UTF_8))
            Stash(Crypto.parseIdentity(o.getString("identity")), o.optInt("kv", 1))
        } catch (e: Exception) {
            null
        }
    }

    fun loadPin(me: String, uid: String): Pin? = prefs.getString("pin:$me:$uid", null)?.let { runCatching { Pin.from(it) }.getOrNull() }
    fun savePin(me: String, uid: String, p: Pin) = prefs.edit().putString("pin:$me:$uid", p.toJson()).apply()

    var server: String
        get() = prefs.getString("server", null) ?: de.cracky.vela.net.DEFAULT_SERVER
        set(v) = prefs.edit().putString("server", v.trim().trimEnd('/')).apply()

    var background: Boolean
        get() = prefs.getBoolean("background", true)
        set(v) = prefs.edit().putBoolean("background", v).apply()

    var notifications: Boolean
        get() = prefs.getBoolean("notifications", true)
        set(v) = prefs.edit().putBoolean("notifications", v).apply()

    var cachedMe: String?
        get() = prefs.getString("me_json", null)
        set(v) = prefs.edit().putString("me_json", v).apply()

    var maintOn: Boolean
        get() = prefs.getBoolean("maint_on", false)
        set(v) = prefs.edit().putBoolean("maint_on", v).apply()

    var maintMsg: String
        get() = prefs.getString("maint_msg", "") ?: ""
        set(v) = prefs.edit().putString("maint_msg", v).apply()

    /** Entschlüsselten Nachrichtenverlauf verschlüsselt auf dem Gerät speichern. */
    var keepHistory: Boolean
        get() = prefs.getBoolean("keep_history", false)
        set(v) = prefs.edit().putBoolean("keep_history", v).apply()

    /** Anhänge dauerhaft im App-Speicher behalten (statt im löschbaren Cache). */
    var keepMedia: Boolean
        get() = prefs.getBoolean("keep_media", false)
        set(v) = prefs.edit().putBoolean("keep_media", v).apply()

    var recentEmoji: List<String>
        get() = (prefs.getString("recent_emoji", "") ?: "").split("\u001f").filter { it.isNotEmpty() }
        set(v) = prefs.edit().putString("recent_emoji", v.take(24).joinToString("\u001f")).apply()

    private var dek: ByteArray? = null

    /** Zufälliger Datenschlüssel für den lokalen Verlauf; selbst durch den Keystore-Schlüssel verschlüsselt abgelegt. */
    @Synchronized
    private fun localKey(): ByteArray {
        dek?.let { return it }
        val s = prefs.getString("local_dek", null)
        if (s != null) {
            try {
                val (iv, ct) = s.split("|")
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv.unb64()))
                return c.doFinal(ct.unb64()).also { dek = it }
            } catch (e: Exception) { /* neu erzeugen */ }
        }
        val fresh = de.cracky.vela.core.randomBytes(32)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        prefs.edit().putString("local_dek", c.iv.b64() + "|" + c.doFinal(fresh).b64()).apply()
        dek = fresh
        return fresh
    }

    fun sealLocal(acct: String, id: String, plain: ByteArray): ByteArray {
        val iv = de.cracky.vela.core.randomBytes(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(localKey(), "AES"), GCMParameterSpec(128, iv))
        c.updateAAD("vela-local-v1|$acct|$id".utf8())
        return iv + c.doFinal(plain)
    }

    fun openLocal(acct: String, id: String, blob: ByteArray): ByteArray? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(localKey(), "AES"), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        c.updateAAD("vela-local-v1|$acct|$id".utf8())
        c.doFinal(blob, 12, blob.size - 12)
    } catch (e: Exception) { null }

    var hideNotifContent: Boolean
        get() = prefs.getBoolean("hide_notif", false)
        set(v) = prefs.edit().putBoolean("hide_notif", v).apply()

    var hideListPreview: Boolean
        get() = prefs.getBoolean("hide_list", false)
        set(v) = prefs.edit().putBoolean("hide_list", v).apply()

    var hideContentInChats: Boolean
        get() = prefs.getBoolean("hide_chat", false)
        set(v) = prefs.edit().putBoolean("hide_chat", v).apply()

    var linkPreviews: Boolean
        get() = prefs.getBoolean("link_previews", false)
        set(v) = prefs.edit().putBoolean("link_previews", v).apply()

    var haptics: Boolean
        get() = prefs.getBoolean("haptics", true)
        set(v) = prefs.edit().putBoolean("haptics", v).apply()

    // --- Transkription von Sprachnachrichten
    var transcribeEnabled: Boolean
        get() = prefs.getBoolean("tr_enabled", false)
        set(v) = prefs.edit().putBoolean("tr_enabled", v).apply()

    /** "device" = Offline-Spracherkennung von Android (ab 13), "server" = eigener Whisper-Server (OpenAI-kompatibel). */
    var transcribeEngine: String
        get() = prefs.getString("tr_engine", null) ?: if (android.os.Build.VERSION.SDK_INT >= 33) "device" else "server"
        set(v) = prefs.edit().putString("tr_engine", v).apply()

    var whisperUrl: String
        get() = prefs.getString("tr_url", "") ?: ""
        set(v) = prefs.edit().putString("tr_url", v.trim()).apply()

    var whisperModel: String
        get() = prefs.getString("tr_model", "whisper-1") ?: "whisper-1"
        set(v) = prefs.edit().putString("tr_model", v.trim()).apply()

    var transcribeLang: String
        get() = prefs.getString("tr_lang", "de") ?: "de"
        set(v) = prefs.edit().putString("tr_lang", v.trim()).apply()

    /** API-Schlüssel des Whisper-Servers, mit dem Keystore-Schlüssel verschlüsselt. */
    var whisperKey: String
        get() = prefs.getString("tr_key", null)?.let { s ->
            try {
                val (iv, ct) = s.split("|")
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv.unb64()))
                String(c.doFinal(ct.unb64()), Charsets.UTF_8)
            } catch (e: Exception) { "" }
        } ?: ""
        set(v) {
            if (v.isEmpty()) { prefs.edit().remove("tr_key").apply(); return }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            prefs.edit().putString("tr_key", c.iv.b64() + "|" + c.doFinal(v.utf8()).b64()).apply()
        }

    /** Meldet ab: Sitzung weg; Schlüssel nur mit [wipe]. */
    fun logout(userId: String?, wipe: Boolean) {
        val e = prefs.edit().remove("me_json")
        if (wipe && userId != null) {
            e.remove("stash:$userId").remove("local_dek")
            dek = null
            prefs.all.keys.filter { it.startsWith("pin:$userId:") }.forEach { e.remove(it) }
        }
        e.apply()
    }
}
