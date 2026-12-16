package com.captn0fhooks.earbudtranslator

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Translator: hears a phrase, detects English vs Spanish, translates it, and speaks
 * the translation into one earbud (Spanish -> the other person's ear, English -> yours).
 * Ear test (kept below): phone mic on, earbuds stay stereo, beep per ear.
 */
class MainActivity : Activity() {

    private lateinit var audioManager: AudioManager
    private lateinit var devicesText: TextView
    private lateinit var micButton: Button
    private lateinit var micBar: ProgressBar
    private lateinit var verdictText: TextView
    private lateinit var logText: TextView
    private lateinit var modelText: TextView
    private lateinit var downloadButton: Button
    private lateinit var listenText: TextView
    private lateinit var transcriptText: TextView
    private lateinit var setupText: TextView
    private lateinit var voicesButton: Button
    private lateinit var earButton: Button

    private val translator = Translator()
    private var speaker: Speaker? = null
    @Volatile private var speakerReady = false
    private var translateStatus = "Translation: preparing…"
    private var voiceStatus = "Voices: checking…"

    /** True while a translation is playing, so the mic doesn't translate it again. */
    private val muted = AtomicBoolean(false)
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var spanishEar: Int
        get() = prefs.getInt("spanish_ear", NativeCore.LEFT)
        set(v) { prefs.edit().putInt("spanish_ear", v).apply() }
    private val englishEar get() = if (spanishEar == NativeCore.LEFT) NativeCore.RIGHT else NativeCore.LEFT

    private lateinit var models: ModelManager
    private val sttWorker = Executors.newSingleThreadExecutor()
    private val busyTranscribing = AtomicInteger(0)

    private val main = Handler(Looper.getMainLooper())
    private val playRate = 48_000 // beeps / speech output
    private val micRate = 16_000 // what Whisper expects

    @Volatile private var micRunning = false
    private var recorder: AudioRecord? = null
    private var micThread: Thread? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refreshDevices()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refreshDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(AudioManager::class.java)
        models = ModelManager(this)
        setContentView(buildUi())
        log("Loaded ${NativeCore.version()}")
        if (NativeCore.isModelLoaded()) {
            showModelReady()
        } else if (models.isDownloaded()) {
            loadModel()
        } else {
            modelText.text = "Speech model: not downloaded yet (≈148 MB, one time — use Wi-Fi)."
            downloadButton.visibility = View.VISIBLE
        }
        refreshDevices()
        audioManager.registerAudioDeviceCallback(deviceCallback, main)
        prepareTranslation()
        prepareVoices()
    }

    override fun onStop() {
        super.onStop()
        stopMic()
    }

    override fun onDestroy() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        sttWorker.shutdownNow()
        translator.close()
        speaker?.shutdown()
        super.onDestroy()
    }

    // ---------- UI ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val pad = dp(20)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun text(size: Float, bold: Boolean = false) = TextView(this).apply {
            textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(6))
        }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

        col.addView(text(24f, bold = true).apply { text = "Translator" })
        col.addView(text(15f).apply {
            text = "Give the other person the earbud marked for Spanish. Tap Start mic and talk " +
                "normally, pausing between sentences. Each of you hears the other in your own language."
        })
        earButton = button("") { swapEars() }.also { col.addView(it) }
        updateEarButton()
        modelText = text(14f).also { col.addView(it) }
        setupText = text(14f).also { col.addView(it) }
        voicesButton = button("Install Spanish voice") { openVoiceSettings() }.apply {
            visibility = View.GONE
        }.also { col.addView(it) }
        downloadButton = button("Download speech model") { downloadModel() }.apply {
            visibility = View.GONE
        }.also { col.addView(it) }
        micButton = button("Start mic") { if (micRunning) stopMic() else startMic() }.also { col.addView(it) }
        micBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
            .also { col.addView(it) }
        listenText = text(15f, bold = true).also { col.addView(it) }
        transcriptText = text(18f).also { col.addView(it) }

        col.addView(text(22f, bold = true).apply {
            text = "Ear Test"
            setPadding(0, dp(28), 0, dp(6))
        })
        col.addView(text(15f).apply {
            text = "With both AirPods in and the mic on, tap Run full test: " +
                "low beep LEFT ear only, then high beep RIGHT ear only."
        })
        devicesText = text(14f).also { col.addView(it) }
        col.addView(button("Run full test") { runFullTest() })
        col.addView(button("Beep LEFT") { playAsync(NativeCore.LEFT) })
        col.addView(button("Beep RIGHT") { playAsync(NativeCore.RIGHT) })
        verdictText = text(17f, bold = true).also { col.addView(it) }
        logText = text(13f).apply { typeface = Typeface.MONOSPACE }.also { col.addView(it) }

        val scroll = ScrollView(this).apply { addView(col) }
        // Android 15+ draws apps edge-to-edge; keep content clear of the status/nav bars.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        return scroll
    }

    private fun log(msg: String) {
        main.post { logText.append("• $msg\n") }
    }

    // ---------- Devices ----------

    private fun describe(d: AudioDeviceInfo?): String {
        if (d == null) return "unknown"
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone mic"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "phone speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "phone earpiece"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth stereo (A2DP)"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth CALL MODE (mono)"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE audio"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headphones"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            else -> "type ${d.type}"
        }
        val name = d.productName?.toString().orEmpty()
        return if (name.isBlank()) kind else "$kind — $name"
    }

    private fun isStereoBluetooth(d: AudioDeviceInfo?) =
        d?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || d?.type == AudioDeviceInfo.TYPE_BLE_HEADSET

    private fun refreshDevices() {
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = outs.filter { isStereoBluetooth(it) || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        devicesText.text = if (bt.isEmpty()) {
            "Earbuds: not connected — pair your AirPods in Bluetooth settings."
        } else {
            "Earbuds: " + bt.joinToString("; ") { describe(it) }
        }
    }

    private fun builtInMic(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

    // ---------- Mic ----------

    @SuppressLint("MissingPermission")
    private fun startMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            micRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, micRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            log("Mic failed to start")
            rec.release()
            return
        }
        // Use the PHONE's mic, not the earbuds' mic. The earbud mic forces mono call mode.
        builtInMic()?.let { rec.setPreferredDevice(it) }
        rec.startRecording()
        recorder = rec
        micRunning = true
        micButton.text = "Stop mic"

        NativeCore.vadReset()
        updateListenText(false)
        // ~64 ms chunks keep the level bar and phrase detection responsive.
        val buf = ShortArray(1024)
        micThread = Thread {
            var wasSpeaking = false
            var needsReset = false
            while (micRunning) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val chunk = if (n == buf.size) buf else buf.copyOf(n)
                val level = NativeCore.rmsLevel(chunk)
                main.post { micBar.progress = (level * 400).toInt().coerceIn(0, 100) }

                if (!NativeCore.isModelLoaded()) continue
                if (muted.get()) {
                    // Our own translation is playing: don't listen to it.
                    needsReset = true
                    continue
                }
                if (needsReset) {
                    NativeCore.vadReset()
                    needsReset = false
                }
                val phrase = NativeCore.vadPush(chunk)
                val speaking = NativeCore.vadIsSpeaking()
                if (speaking != wasSpeaking) {
                    wasSpeaking = speaking
                    main.post { updateListenText(speaking) }
                }
                if (phrase != null) transcribeAsync(phrase)
            }
        }.also { it.start() }

        main.postDelayed({
            log("Mic is using: ${describe(rec.routedDevice)}")
            refreshDevices()
        }, 600)
    }

    private fun stopMic() {
        micRunning = false
        micThread?.join(500)
        micThread = null
        recorder?.run { stop(); release() }
        recorder = null
        if (::micButton.isInitialized) micButton.text = "Start mic"
        if (::micBar.isInitialized) micBar.progress = 0
        if (::listenText.isInitialized) listenText.text = ""
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == REQ_MIC && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startMic()
        } else if (requestCode == REQ_MIC) {
            log("Mic permission denied — the translator needs it.")
        }
    }

    // ---------- Speech (step 3) ----------

    private fun showModelReady() {
        modelText.text = "Speech model: ready ✅ (works offline)"
        downloadButton.visibility = View.GONE
    }

    private fun downloadModel() {
        downloadButton.isEnabled = false
        modelText.text = "Downloading speech model… 0%"
        Thread {
            try {
                models.download { pct -> main.post { modelText.text = "Downloading speech model… $pct%" } }
                main.post { loadModel() }
            } catch (e: Exception) {
                main.post {
                    modelText.text = "Download failed: ${e.message}. Check Wi-Fi and try again."
                    downloadButton.isEnabled = true
                    downloadButton.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun loadModel() {
        modelText.text = "Speech model: loading…"
        downloadButton.visibility = View.GONE
        Thread {
            val started = System.currentTimeMillis()
            val err = NativeCore.loadModel(models.modelFile.absolutePath, WHISPER_THREADS)
            val secs = (System.currentTimeMillis() - started) / 1000.0
            main.post {
                if (err.isEmpty()) {
                    showModelReady()
                    log("Speech model loaded in ${"%.1f".format(secs)}s")
                } else {
                    modelText.text = "Speech model failed to load: $err"
                    models.modelFile.delete()
                    downloadButton.isEnabled = true
                    downloadButton.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun updateListenText(speaking: Boolean) {
        listenText.text = when {
            !micRunning -> ""
            !NativeCore.isModelLoaded() -> "Mic on (speech model not ready yet)"
            muted.get() -> "🔊 Speaking translation…"
            speaking -> "🎙️ Hearing speech…"
            busyTranscribing.get() > 0 -> "⏳ Translating…"
            else -> "👂 Listening…"
        }
    }

    private fun transcribeAsync(phrase: FloatArray) {
        busyTranscribing.incrementAndGet()
        main.post { updateListenText(NativeCore.vadIsSpeaking()) }
        sttWorker.execute {
            try {
                runPipeline(phrase)
            } catch (e: Exception) {
                log("Error: ${e.message}")
            } finally {
                busyTranscribing.decrementAndGet()
                main.post { updateListenText(NativeCore.vadIsSpeaking()) }
            }
        }
    }

    /** Heard phrase -> text -> translation -> voice in the right ear. Runs on sttWorker. */
    private fun runPipeline(phrase: FloatArray) {
        val started = System.currentTimeMillis()
        val result = NativeCore.transcribe(phrase)
        if (result.isEmpty()) return
        val tab = result.indexOf('\t')
        val lang = if (tab > 0) result.substring(0, tab) else "err"
        val words = if (tab > 0) result.substring(tab + 1) else result
        if (lang == "err") {
            addEntry("⚠️ $words")
            return
        }
        val heardFlag = if (lang == "es") "🇪🇸" else "🇺🇸"
        if (!translator.ready) {
            addEntry("$heardFlag $words\n    (translation not ready yet)")
            return
        }

        val translated = translator.translate(words, lang)
        val target = if (lang == "es") "en" else "es"
        val targetFlag = if (target == "es") "🇪🇸" else "🇺🇸"
        val ear = if (target == "es") spanishEar else englishEar
        val earName = if (ear == NativeCore.LEFT) "left" else "right"

        val wav = if (speakerReady) speaker?.synthesize(translated, target) else null
        val ready = (System.currentTimeMillis() - started) / 1000.0
        val timing = "${"%.1f".format(ready)}s"
        if (wav == null) {
            addEntry("$heardFlag $words\n→ $targetFlag $translated\n    (no voice available — text only, $timing)")
            return
        }
        addEntry("$heardFlag $words\n→ $targetFlag $translated\n    ($earName ear, ready in $timing)")
        playVoice(wav, ear)
    }

    private fun addEntry(entry: String) {
        main.post { transcriptText.text = "$entry\n\n" + transcriptText.text }
    }

    /** Plays TTS audio in one ear, muting the mic meanwhile. Blocks until done. */
    private fun playVoice(wav: ByteArray, ear: Int) {
        val rate = NativeCore.wavSampleRate(wav)
        val pcm = NativeCore.wavToStereo(wav, ear)
        if (rate <= 0 || pcm == null || pcm.isEmpty()) {
            log("Could not read the voice audio")
            return
        }
        muted.set(true)
        main.post { updateListenText(false) }
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            val millis = (pcm.size / 2) * 1000L / rate
            Thread.sleep(millis + 150)
            track.stop()
            track.release()
            Thread.sleep(250) // let the room go quiet before listening again
        } finally {
            muted.set(false)
            main.post { updateListenText(NativeCore.vadIsSpeaking()) }
        }
    }

    // ---------- Translation + voices setup ----------

    private fun prepareTranslation() {
        translateStatus = "Translation: downloading English/Spanish packs (one time)…"
        updateSetupText()
        Thread {
            translateStatus = try {
                translator.prepare()
                "Translation: ready ✅ (offline)"
            } catch (e: Exception) {
                "Translation: setup failed (${e.message}). Check internet and reopen the app."
            }
            main.post { updateSetupText() }
        }.start()
    }

    private fun prepareVoices() {
        speaker = Speaker(this) { ok ->
            main.post {
                val sp = speaker
                if (!ok || sp == null) {
                    voiceStatus = "Voices: text-to-speech isn't available on this phone."
                } else {
                    speakerReady = true
                    val en = sp.hasEnglish()
                    val es = sp.hasSpanish()
                    voiceStatus = "Voices: English ${if (en) "✅" else "❌"}  Spanish ${if (es) "✅" else "❌"}"
                    voicesButton.visibility = if (en && es) View.GONE else View.VISIBLE
                }
                updateSetupText()
            }
        }
    }

    private fun updateSetupText() {
        setupText.text = "$translateStatus\n$voiceStatus"
    }

    private fun openVoiceSettings() {
        val intents = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
        )
        for (i in intents) {
            try {
                startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: Exception) {
            }
        }
        log("Open Settings → General management → Text-to-speech to add a Spanish voice.")
    }

    private fun swapEars() {
        spanishEar = englishEar
        updateEarButton()
    }

    private fun updateEarButton() {
        val es = if (spanishEar == NativeCore.LEFT) "LEFT" else "RIGHT"
        val en = if (spanishEar == NativeCore.LEFT) "RIGHT" else "LEFT"
        earButton.text = "🇪🇸 Spanish → $es ear  ·  🇺🇸 English → $en ear  (tap to swap)"
    }

    // ---------- Beeps ----------

    /** Plays a beep in one ear and blocks until it finishes. Returns the device it played on. */
    private fun playBlocking(ear: Int): AudioDeviceInfo? {
        val pcm = NativeCore.generateTone(if (ear == NativeCore.LEFT) 660 else 990, 700, playRate, ear)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(playRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        Thread.sleep(200)
        val routed = track.routedDevice
        Thread.sleep(650)
        track.stop()
        track.release()
        log("${if (ear == NativeCore.LEFT) "LEFT" else "RIGHT"} beep played on: ${describe(routed)}")
        return routed
    }

    private fun playAsync(ear: Int) {
        Thread { playBlocking(ear) }.start()
    }

    private fun runFullTest() {
        if (!micRunning) {
            verdictText.text = "Tap Start mic first — the test must run with the mic on, like the real app."
            return
        }
        verdictText.text = "Listening test running…"
        Thread {
            val left = playBlocking(NativeCore.LEFT)
            Thread.sleep(700)
            val right = playBlocking(NativeCore.RIGHT)
            val mic = recorder?.routedDevice
            val verdict = when {
                isStereoBluetooth(left) && isStereoBluetooth(right) &&
                    mic?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                    "✅ PASS (tech check): earbuds stayed in stereo with the phone mic on.\n" +
                        "Now confirm by ear: low beep in LEFT only, high beep in RIGHT only?"
                left?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                    "❌ Earbuds switched to mono call mode. Send me this screen."
                left?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ->
                    "⚠️ Sound went to the phone speaker. Connect your AirPods and run again."
                else ->
                    "⚠️ Unclear result. Send me a screenshot of the log below."
            }
            main.post { verdictText.text = verdict }
        }.start()
    }

    companion object {
        private const val REQ_MIC = 1
        private const val WHISPER_THREADS = 6
    }
}
