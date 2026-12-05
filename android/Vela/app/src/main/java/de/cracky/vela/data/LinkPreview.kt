package de.cracky.vela.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Html
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Linkvorschau (Titel, Beschreibung, Bild). Wird vom SENDER einmalig geholt und Ende-zu-Ende-verschlüsselt mitgeschickt –
 * die Empfänger müssen die Seite nicht selbst aufrufen und verraten ihr nicht ihre IP-Adresse.
 */
object LinkPreview {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).followRedirects(true).build()
    private val URL_RE = Regex("""https?://[^\s<>"]+""")

    fun firstUrl(text: String): String? = URL_RE.find(text)?.value?.trimEnd('.', ',', ')', '!', '?')

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < max) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun meta(html: String, key: String): String? {
        val k = Regex.escape(key)
        val a = Regex("""<meta[^>]+(?:property|name)\s*=\s*["']$k["'][^>]*content\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE).find(html)
        val b = Regex("""<meta[^>]+content\s*=\s*["']([^"']*)["'][^>]*(?:property|name)\s*=\s*["']$k["']""", RegexOption.IGNORE_CASE).find(html)
        return (a ?: b)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    @Suppress("DEPRECATION")
    private fun clean(s: String?): String? = s?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString().trim() }?.takeIf { it.isNotEmpty() }

    suspend fun fetch(url: String): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (compatible; VelaLinkPreview/1.0)").header("Accept", "text/html,*/*;q=0.8").build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                if (!res.header("Content-Type").orEmpty().contains("html", ignoreCase = true)) return@use null
                val html = String(readLimited(res.body!!.byteStream(), 300_000), Charsets.UTF_8)
                val title = clean(meta(html, "og:title") ?: meta(html, "twitter:title")
                    ?: Regex("<title[^>]*>([^<]*)</title>", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)) ?: return@use null
                val desc = clean(meta(html, "og:description") ?: meta(html, "description") ?: meta(html, "twitter:description"))
                val o = JSONObject().put("url", url).put("title", title.take(160))
                if (desc != null) o.put("description", desc.take(280))
                val img = meta(html, "og:image") ?: meta(html, "twitter:image")
                if (img != null) thumb(java.net.URI(res.request.url.toString()).resolve(img.trim()).toString())?.let { o.put("thumb", it) }
                o
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun thumb(imageUrl: String): String? = try {
        val req = Request.Builder().url(imageUrl).header("User-Agent", "Mozilla/5.0 (compatible; VelaLinkPreview/1.0)").build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return@use null
            val bytes = readLimited(res.body!!.byteStream(), 600_000)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
            val s = 220f / maxOf(bmp.width, bmp.height)
            val small = if (s < 1f) Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * s).toInt()), maxOf(1, (bmp.height * s).toInt()), true) else bmp
            val bos = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 66, bos)
            "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }
    } catch (e: Exception) {
        null
    }
}
