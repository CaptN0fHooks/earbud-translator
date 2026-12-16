package com.captn0fhooks.earbudtranslator

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Downloads the Whisper speech model once and keeps it in app storage. */
class ModelManager(context: Context) {

    companion object {
        // Multilingual "base" model (English + Spanish), ~148 MB. Accurate on
        // Mike's tests and ~4x faster than "small", which matters for real time.
        const val MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin"
        const val MODEL_NAME = "ggml-base.bin"
        // Models from earlier builds, deleted to free space.
        private val OLD_MODELS = listOf("ggml-small-q5_1.bin", "ggml-small-q5_1.bin.part")
        private const val MIN_VALID_BYTES = 100L * 1024 * 1024
    }

    val modelFile = File(context.filesDir, MODEL_NAME)
    private val partFile = File(context.filesDir, "$MODEL_NAME.part")

    init {
        OLD_MODELS.forEach { File(context.filesDir, it).delete() }
    }

    fun isDownloaded() = modelFile.exists() && modelFile.length() >= MIN_VALID_BYTES

    /** Blocking download. onProgress gets 0..100. Throws on failure. */
    fun download(onProgress: (Int) -> Unit) {
        var url = URL(MODEL_URL)
        var conn: HttpURLConnection
        var redirects = 0
        // Follow redirects manually (Hugging Face redirects to its CDN on another host).
        while (true) {
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: error("Redirect without location")
                conn.disconnect()
                url = URL(url, loc)
                if (++redirects > 5) error("Too many redirects")
                continue
            }
            if (code != 200) error("Download failed: HTTP $code")
            break
        }

        val total = conn.contentLengthLong
        var done = 0L
        var lastPct = -1
        conn.inputStream.use { input ->
            partFile.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                    }
                }
            }
        }
        conn.disconnect()
        if (total > 0 && done != total) {
            partFile.delete()
            error("Download incomplete ($done of $total bytes)")
        }
        if (done < MIN_VALID_BYTES) {
            partFile.delete()
            error("Downloaded file is too small")
        }
        if (!partFile.renameTo(modelFile)) error("Could not save model")
    }
}
