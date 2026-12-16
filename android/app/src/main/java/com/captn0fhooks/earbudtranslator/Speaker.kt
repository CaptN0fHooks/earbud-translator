package com.captn0fhooks.earbudtranslator

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Turns text into speech audio using the phone's built-in voices.
 * We synthesize to a WAV file (instead of letting Android play it) so the
 * Rust core can place the voice in only one ear.
 */
class Speaker(private val context: Context, onReady: (Boolean) -> Unit) {

    companion object {
        val ENGLISH: Locale = Locale.US
        val SPANISH: Locale = Locale("es", "US")
        private val SPANISH_FALLBACKS = listOf(Locale("es", "US"), Locale("es", "MX"), Locale("es", "ES"), Locale("es"))
    }

    private val pending = ConcurrentHashMap<String, CountDownLatch>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private var spanish: Locale = SPANISH
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(context) { status ->
            val ok = status == TextToSpeech.SUCCESS
            if (ok) {
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String) {}
                    override fun onDone(id: String) { pending.remove(id)?.countDown() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String) { failed += id; pending.remove(id)?.countDown() }
                    override fun onError(id: String, errorCode: Int) { failed += id; pending.remove(id)?.countDown() }
                })
                spanish = SPANISH_FALLBACKS.firstOrNull { hasVoice(it) } ?: SPANISH
            }
            onReady(ok)
        }
    }

    private fun hasVoice(locale: Locale): Boolean =
        tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE

    fun hasEnglish() = hasVoice(ENGLISH)
    fun hasSpanish() = hasVoice(spanish)

    /**
     * Blocking. Returns WAV bytes of [text] spoken in [lang] ("en" or "es"),
     * or null on failure. Call off the main thread.
     */
    fun synthesize(text: String, lang: String): ByteArray? {
        val id = "u" + System.nanoTime()
        val file = File(context.cacheDir, "$id.wav")
        val latch = CountDownLatch(1)
        pending[id] = latch
        synchronized(tts) {
            tts.language = if (lang == "es") spanish else ENGLISH
            tts.setSpeechRate(1.05f)
            if (tts.synthesizeToFile(text, null, file, id) != TextToSpeech.SUCCESS) {
                pending.remove(id)
                return null
            }
        }
        val finished = latch.await(15, TimeUnit.SECONDS)
        val ok = finished && !failed.remove(id) && file.exists()
        val bytes = if (ok) file.readBytes() else null
        file.delete()
        return bytes
    }

    fun shutdown() = tts.shutdown()
}
