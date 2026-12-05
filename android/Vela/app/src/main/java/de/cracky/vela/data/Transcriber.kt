package de.cracky.vela.data

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import de.cracky.vela.net.ApiError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Wandelt entschlüsselte Sprachnachrichten in Text um. Zwei Wege:
 *  - "device": Offline-Spracherkennung von Android (ab Android 13) – das Audio verlässt das Gerät nicht.
 *  - "server": eigener Whisper-Server mit OpenAI-kompatibler Schnittstelle (POST /v1/audio/transcriptions).
 */
class Transcriber(private val ctx: Context, private val store: LocalStore) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()

    suspend fun run(audio: File, mime: String): String =
        if (store.transcribeEngine == "server") viaServer(audio, mime) else onDevice(audio)

    // ------------------------------------------------------------------ Whisper-Server
    private suspend fun viaServer(audio: File, mime: String): String = withContext(Dispatchers.IO) {
        val base = store.whisperUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw ApiError(0, "Kein Whisper-Server eingetragen (Einstellungen ▸ Transkription).")
        val url = when {
            base.endsWith("/audio/transcriptions") -> base
            base.endsWith("/v1") -> "$base/audio/transcriptions"
            else -> "$base/v1/audio/transcriptions"
        }
        val ext = when {
            mime.contains("webm") -> "webm"; mime.contains("ogg") -> "ogg"; mime.contains("mpeg") -> "mp3"
            mime.contains("wav") -> "wav"; else -> "m4a"
        }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "voice.$ext", audio.asRequestBody(mime.toMediaType()))
            .addFormDataPart("model", store.whisperModel.ifBlank { "whisper-1" })
            .addFormDataPart("response_format", "json")
        if (store.transcribeLang.isNotBlank()) body.addFormDataPart("language", store.transcribeLang)
        val rb = Request.Builder().url(url).post(body.build())
        val key = store.whisperKey
        if (key.isNotEmpty()) rb.header("Authorization", "Bearer $key")
        try {
            http.newCall(rb.build()).execute().use { res ->
                val text = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw ApiError(res.code, "Whisper-Server: Fehler ${res.code}")
                try { JSONObject(text).optString("text").trim() } catch (e: Exception) { text.trim() }
            }
        } catch (e: IOException) {
            throw ApiError(0, "Whisper-Server nicht erreichbar")
        }
    }

    // ------------------------------------------------------------------ Android-Spracherkennung
    private suspend fun onDevice(audio: File): String {
        if (Build.VERSION.SDK_INT < 33) throw ApiError(0, "Die Erkennung auf dem Gerät braucht Android 13 oder neuer. Nutze alternativ einen eigenen Whisper-Server.")
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
            throw ApiError(0, "Auf diesem Gerät ist keine Offline-Spracherkennung verfügbar. Installiere die Offline-Sprachdaten oder nutze einen Whisper-Server.")
        }
        val pcm = withContext(Dispatchers.IO) { decodeToPcm16k(audio) }
        // Erkenner arbeiten auf Äußerungen: in Stücke zu je 20 s teilen (16 kHz, 16 Bit, mono)
        val chunk = 16_000 * 2 * 20
        val parts = ArrayList<String>()
        var off = 0
        while (off < pcm.size) {
            val end = minOf(pcm.size, off + chunk)
            val t = withTimeout(120_000) { recognize(pcm.copyOfRange(off, end)) }
            if (t.isNotBlank()) parts.add(t.trim())
            off = end
        }
        return parts.joinToString(" ")
    }

    private fun lang(): String {
        val l = store.transcribeLang.trim()
        return when {
            l.isEmpty() -> java.util.Locale.getDefault().toLanguageTag()
            l.length == 2 -> if (l == "de") "de-DE" else if (l == "en") "en-US" else l
            else -> l
        }
    }

    private suspend fun recognize(pcm: ByteArray): String = suspendCancellableCoroutine { cont ->
        Handler(Looper.getMainLooper()).post {
            if (Build.VERSION.SDK_INT < 33) { cont.resumeWithException(ApiError(0, "Android 13 erforderlich")); return@post }
            val pipe = ParcelFileDescriptor.createPipe()
            val rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            var done = false
            fun finish(r: Result<String>) {
                if (done) return
                done = true
                try { rec.destroy() } catch (e: Exception) { }
                r.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
            }
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) {
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> finish(Result.success(""))
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> finish(Result.failure(ApiError(0, "Mikrofon-Berechtigung fehlt (wird von Android für die Spracherkennung verlangt).")))
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                            finish(Result.failure(ApiError(0, "Sprachpaket fehlt – Offline-Sprachdaten in den Android-Einstellungen laden.")))
                        else -> finish(Result.failure(ApiError(0, "Spracherkennung fehlgeschlagen (Code $error)")))
                    }
                }
                override fun onResults(results: Bundle?) {
                    finish(Result.success(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()))
                }
            })
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang())
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            cont.invokeOnCancellation { Handler(Looper.getMainLooper()).post { try { rec.destroy() } catch (e: Exception) { } } }
            try {
                rec.startListening(i)
            } catch (e: Exception) {
                finish(Result.failure(ApiError(0, "Spracherkennung konnte nicht gestartet werden")))
                return@post
            }
            thread {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(pcm) }
                } catch (e: IOException) { /* Erkenner hat vorzeitig geschlossen */ }
            }
        }
    }

    /** Dekodiert eine Audiodatei (AAC, Opus, …) zu PCM 16 Bit, mono, 16 kHz. */
    private fun decodeToPcm16k(file: File): ByteArray {
        val ex = MediaExtractor()
        ex.setDataSource(file.absolutePath)
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { ex.selectTrack(i); fmt = f; break }
        }
        if (fmt == null) { ex.release(); throw ApiError(0, "Audioformat nicht lesbar") }
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val info = MediaCodec.BufferInfo()
        val raw = ByteArrayOutputStream()
        var inDone = false
        var outDone = false
        while (!outDone) {
            if (!inDone) {
                val ib = codec.dequeueInputBuffer(10_000)
                if (ib >= 0) {
                    val buf = codec.getInputBuffer(ib)!!
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                    } else {
                        codec.queueInputBuffer(ib, 0, n, ex.sampleTime, 0); ex.advance()
                    }
                }
            }
            val ob = codec.dequeueOutputBuffer(info, 10_000)
            if (ob >= 0) {
                val buf = codec.getOutputBuffer(ob)!!
                val bytes = ByteArray(info.size)
                buf.position(info.offset); buf.limit(info.offset + info.size); buf.get(bytes)
                raw.write(bytes)
                codec.releaseOutputBuffer(ob, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
            } else if (ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val nf = codec.outputFormat
                rate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }
        }
        codec.stop(); codec.release(); ex.release()
        val sb = ByteBuffer.wrap(raw.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = sb.remaining() / ch
        val mono = FloatArray(frames) { f ->
            var s = 0f
            for (c in 0 until ch) s += sb.get(f * ch + c)
            s / ch
        }
        val outLen = (frames.toLong() * 16_000 / rate).toInt()
        val out = ByteBuffer.allocate(outLen * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outLen) {
            val pos = i.toDouble() * rate / 16_000
            val i0 = pos.toInt().coerceAtMost(frames - 1)
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val v = mono[i0] + (mono[i1] - mono[i0]) * (pos - i0).toFloat()
            out.putShort(v.toInt().coerceIn(-32768, 32767).toShort())
        }
        return out.array()
    }
}
