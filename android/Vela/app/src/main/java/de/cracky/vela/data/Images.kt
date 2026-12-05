package de.cracky.vela.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import java.io.ByteArrayOutputStream

/** Dekodiert eine Bilddatei, höchstens [max] Pixel an der längsten Kante. */
fun decodeSampled(path: String, max: Int): Bitmap? {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, o)
    var s = 1
    while (maxOf(o.outWidth, o.outHeight) / s > max) s *= 2
    return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s })
}

/** Liest ein Bild, korrigiert die Drehung (EXIF), schneidet quadratisch zu und kodiert es als JPEG ohne Metadaten. */
fun squareJpeg(cr: ContentResolver, uri: Uri, size: Int = 512): ByteArray {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
    var bmp = cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        ?: throw IllegalArgumentException("Bild konnte nicht gelesen werden")
    val orientation = try {
        cr.openInputStream(uri)!!.use { android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1) }
    } catch (e: Exception) { 1 }
    val rot = when (orientation) { 6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f }
    if (rot != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot) }, true)
    val side = minOf(bmp.width, bmp.height)
    bmp = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
    if (side > size) bmp = Bitmap.createScaledBitmap(bmp, size, size, true)
    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.JPEG, 86, out)
    return out.toByteArray()
}

/** Dekodiert ein eingebettetes Vorschaubild ("data:image/jpeg;base64,…"). */
fun decodeDataUrl(s: String): Bitmap? = try {
    val i = s.indexOf("base64,")
    if (i < 0) null else android.util.Base64.decode(s.substring(i + 7), android.util.Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) }
} catch (e: Exception) { null }

private val frameCache = android.util.LruCache<String, Bitmap>(24)

/** Ein Standbild aus einer lokalen Videodatei (Vorschau in der Nachricht). */
fun videoFrame(path: String, max: Int = 640): Bitmap? {
    frameCache.get(path)?.let { return it }
    val r = android.media.MediaMetadataRetriever()
    return try {
        r.setDataSource(path)
        val ms = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val f = r.getFrameAtTime(minOf(1_000_000L, ms * 100), android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        val s = max.toFloat() / maxOf(f.width, f.height)
        val out = if (s < 1f) Bitmap.createScaledBitmap(f, (f.width * s).toInt(), (f.height * s).toInt(), true) else f
        frameCache.put(path, out)
        out
    } catch (e: Exception) {
        null
    } finally {
        try { r.release() } catch (e: Exception) { }
    }
}
