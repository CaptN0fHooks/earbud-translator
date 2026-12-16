package com.captn0fhooks.earbudtranslator

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone's built-in voices.
 *
 * Main path: synthesize to a WAV file so the Rust core can place the voice in one ear.
 * Backup path: let Android speak it directly, panned hard left/right.
 */
class Speaker(private val context: Context, onReady: (Boolean) -> Unit) {

    companion object {
        private const val GOOGLE_TTS = "com.google.android.tts"
        val ENGLISH: Locale = Locale.US
        private val SPANISH_OPTIONS = listOf(
            Locale("es", "US"), Locale("es", "MX"), Locale("es", "ES"), Locale("es")
        )
    }

    private val pending = ConcurrentHashMap<String, CountDownLatch>()
    private val failed = ConcurrentHashMap<String, Int>()
    private var spanish: Locale = SPANISH_OPTIONS.first()
    private lateinit var tts: TextToSpeech

    /** Why the last voice attempt failed, in plain words. */
    @Volatile var lastError: String = ""
        private set

    var engineLabel: String = "phone default"
        private set

    init {
        val listener = TextToSpeech.OnInitListener { status ->
            val ok = status == TextToSpeech.SUCCESS
            if (ok) {
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String) {}
                    override fun onDone(id: String) { pending.remove(id)?.countDown() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String) { fail(id, -1) }
                    override fun onError(id: String, errorCode: Int) { fail(id, errorCode) }
                })
                spanish = SPANISH_OPTIONS.firstOrNull { hasVoice(it) } ?: SPANISH_OPTIONS.first()
                engineLabel = if (tts.defaultEngine == GOOGLE_TTS || usingGoogle) "Google" else "Samsung/phone"
            } else {
                lastError = "text-to-speech engine failed to start"
            }
            onReady(ok)
        }
        // Prefer Google's engine when installed: it reliably supports saving speech to a file.
        tts = if (usingGoogle) TextToSpeech(context, listener, GOOGLE_TTS) else TextToSpeech(context, listener)
    }

    private val usingGoogle: Boolean
        get() = try {
            context.packageManager.getPackageInfo(GOOGLE_TTS, 0); true
        } catch (e: Exception) {
            false
        }

    private fun fail(id: String, code: Int) {
        failed[id] = code
        pending.remove(id)?.countDown()
    }

    private fun hasVoice(locale: Locale): Boolean =
        tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE

    fun hasEnglish() = hasVoice(ENGLISH)
    fun hasSpanish() = hasVoice(spanish)

    private fun setLanguage(lang: String): Boolean {
        val r = tts.setLanguage(if (lang == "es") spanish else ENGLISH)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            lastError = "no ${if (lang == "es") "Spanish" else "English"} voice installed"
            return false
        }
        return true
    }

    /** Blocking. WAV bytes of [text] in [lang] ("en"/"es"), or null (see [lastError]). */
    fun synthesize(text: String, lang: String): ByteArray? {
        val id = "f" + System.nanoTime()
        val file = File(context.cacheDir, "$id.wav")
        val latch = CountDownLatch(1)
        pending[id] = latch
        synchronized(tts) {
            if (!setLanguage(lang)) { pending.remove(id); return null }
            if (tts.synthesizeToFile(text, Bundle(), file, id) != TextToSpeech.SUCCESS) {
                pending.remove(id)
                lastError = "voice engine refused to save speech"
                return null
            }
        }
        val finished = latch.await(15, TimeUnit.SECONDS)
        val code = failed.remove(id)
        val bytes = when {
            !finished -> { lastError = "voice engine timed out"; null }
            code != null -> { lastError = "voice engine error $code"; null }
            !file.exists() || file.length() <= 44 -> { lastError = "voice engine wrote no audio"; null }
            else -> file.readBytes()
        }
        file.delete()
        return bytes
    }

    /**
     * Backup: Android plays the speech itself, panned to one side
     * (-1 = left, 1 = right). Blocking until finished. Returns false on failure.
     */
    fun speakPanned(text: String, lang: String, pan: Float, volume: Float = 1f): Boolean {
        val id = "s" + System.nanoTime()
        val latch = CountDownLatch(1)
        pending[id] = latch
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_PAN, pan)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0f, 1f))
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        synchronized(tts) {
            if (!setLanguage(lang)) { pending.remove(id); return false }
            if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) != TextToSpeech.SUCCESS) {
                pending.remove(id)
                lastError = "voice engine refused to speak"
                return false
            }
        }
        val finished = latch.await(30, TimeUnit.SECONDS)
        val code = failed.remove(id)
        return when {
            !finished -> { lastError = "voice engine timed out"; false }
            code != null -> { lastError = "voice engine error $code"; false }
            else -> true
        }
    }

    fun shutdown() = tts.shutdown()
}
