package com.captn0fhooks.earbudtranslator

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.TimeUnit

/** Google ML Kit on-device translation, English <-> Spanish. Free and offline after setup. */
class Translator {
    private val enToEs = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.SPANISH)
            .build()
    )
    private val esToEn = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.SPANISH)
            .setTargetLanguage(TranslateLanguage.ENGLISH)
            .build()
    )

    @Volatile var ready = false
        private set

    /** Blocking. Downloads the language packs (~30 MB each) the first time. Call off the main thread. */
    fun prepare() {
        val any = DownloadConditions.Builder().build()
        Tasks.await(enToEs.downloadModelIfNeeded(any), 10, TimeUnit.MINUTES)
        Tasks.await(esToEn.downloadModelIfNeeded(any), 10, TimeUnit.MINUTES)
        ready = true
    }

    /** Blocking. from = "en" or "es"; translates into the other language. */
    fun translate(text: String, from: String): String {
        val client = if (from == "es") esToEn else enToEs
        return Tasks.await(client.translate(text), 20, TimeUnit.SECONDS)
    }

    fun close() {
        enToEs.close()
        esToEn.close()
    }
}
