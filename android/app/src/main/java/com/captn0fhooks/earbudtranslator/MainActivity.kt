package com.captn0fhooks.earbudtranslator

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Earbud Translator.
 * Hears a phrase, detects English vs Spanish, translates it, and speaks the
 * translation into one earbud: Spanish -> the other person's ear, English -> yours.
 */
class MainActivity : Activity() {

    // ---------- Colors ----------
    private val bg = Color.parseColor("#0F1115")
    private val card = Color.parseColor("#1B1F27")
    private val cardHi = Color.parseColor("#252B36")
    private val white = Color.WHITE
    private val sub = Color.parseColor("#9AA3B2")
    private val green = Color.parseColor("#22C55E")
    private val red = Color.parseColor("#EF4444")
    private val enColor = Color.parseColor("#3B82F6") // English = blue
    private val esColor = Color.parseColor("#F59E0B") // Spanish = amber
    private val warn = Color.parseColor("#FBBF24")

    // ---------- Views ----------
    private lateinit var setupCard: LinearLayout
    private lateinit var modelRow: TextView
    private lateinit var translateRow: TextView
    private lateinit var voiceRow: TextView
    private lateinit var downloadButton: Button
    private lateinit var voicesButton: Button
    private val tiles = HashMap<Int, LinearLayout>()      // ear -> card
    private val tileTitles = HashMap<Int, TextView>()     // ear -> "LEFT EARBUD / Spanish"
    private val tileEqs = HashMap<Int, EqView>()          // ear -> output meter
    private val tileVolumes = HashMap<Int, TextView>()    // ear -> "Volume 100%"
    private lateinit var micEq: EqView
    private val sensButtons = ArrayList<TextView>()
    private lateinit var bigButton: TextView
    private lateinit var statusText: TextView
    private lateinit var warningText: TextView
    private lateinit var conversation: LinearLayout
    private lateinit var emptyHint: TextView
    private lateinit var toolsBox: LinearLayout
    private lateinit var toolsToggle: TextView
    private lateinit var devicesText: TextView
    private lateinit var verdictText: TextView
    private lateinit var logText: TextView

    // ---------- State ----------
    private lateinit var audioManager: AudioManager
    private lateinit var models: ModelManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicInteger(0)
    private val muted = AtomicBoolean(false) // true while a translation plays
    private val translator = Translator()
    private var speaker: Speaker? = null
    @Volatile private var speakerReady = false
    @Volatile private var modelReady = false
    @Volatile private var hasEnVoice = false
    @Volatile private var hasEsVoice = false

    private val playRate = 48_000
    private val micRate = 16_000
    @Volatile private var micRunning = false
    private var recorder: AudioRecord? = null
    private var micThread: Thread? = null

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var spanishEar: Int
        get() = prefs.getInt("spanish_ear", NativeCore.LEFT)
        set(v) { prefs.edit().putInt("spanish_ear", v).apply() }
    private val englishEar get() = if (spanishEar == NativeCore.LEFT) NativeCore.RIGHT else NativeCore.LEFT

    /** Volume per physical earbud, in percent (25..300, 100 = normal). */
    private fun volumePct(ear: Int) = prefs.getInt(if (ear == NativeCore.LEFT) "vol_left" else "vol_right", 100)
    private fun setVolumePct(ear: Int, pct: Int) =
        prefs.edit().putInt(if (ear == NativeCore.LEFT) "vol_left" else "vol_right", pct).apply()

    /** Mic sensitivity: 0 normal, 1 high (default), 2 max. */
    private var micSensitivity: Int
        get() = prefs.getInt("mic_sens", 1)
        set(v) { prefs.edit().putInt("mic_sens", v).apply() }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refreshDevices()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refreshDevices()
    }

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(AudioManager::class.java)
        models = ModelManager(this)
        setContentView(buildUi())
        log("Loaded ${NativeCore.version()}")

        if (NativeCore.isModelLoaded()) {
            modelReady = true
        } else if (models.isDownloaded()) {
            loadModel()
        }
        prepareTranslation()
        prepareVoices()
        refreshSetup()
        refreshDevices()
        audioManager.registerAudioDeviceCallback(deviceCallback, main)
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the voice settings screen: re-check voices.
        speaker?.let { if (speakerReady) checkVoices(it) }
        refreshWarnings()
    }

    override fun onStop() {
        super.onStop()
        stopMic()
    }

    override fun onDestroy() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        worker.shutdownNow()
        translator.close()
        speaker?.shutdown()
        super.onDestroy()
    }

    // =====================================================================
    // UI building
    // =====================================================================

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int = 18, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(2), strokeColor)
        }

    private fun label(size: Float, color: Int = white, bold: Boolean = false) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun pillButton(text: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        setTextColor(white)
        background = rounded(color, 24)
        setOnClickListener { onClick() }
    }

    private fun LinearLayout.gap(h: Int) = addView(View(context), LinearLayout.LayoutParams(1, dp(h)))

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(32))
        }

        // Title
        col.addView(label(26f, bold = true).apply { text = "Earbud Translator" })
        col.addView(label(14f, sub).apply { text = "English ⇄ Spanish, spoken into each earbud" })
        col.gap(16)

        // Setup checklist (hidden once everything is ready)
        setupCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        setupCard.addView(label(17f, bold = true).apply { text = "Getting ready (one time)" })
        modelRow = label(15f).also { setupCard.addView(it) }
        translateRow = label(15f).also { setupCard.addView(it) }
        voiceRow = label(15f).also { setupCard.addView(it) }
        listOf(modelRow, translateRow, voiceRow).forEach { it.setPadding(0, dp(8), 0, 0) }
        downloadButton = pillButton("Download speech model (148 MB, use Wi-Fi)", enColor) { downloadModel() }
        setupCard.addView(downloadButton, matchWidth(top = 12))
        voicesButton = pillButton("Add missing voice", esColor) { openVoiceSettings() }
        setupCard.addView(voicesButton, matchWidth(top = 8))
        col.addView(setupCard)
        col.gap(16)

        // Earbud cards: language, live output meter, volume
        col.addView(label(13f, sub).apply { text = "EARBUDS" })
        col.gap(8)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(earTile(NativeCore.LEFT),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        row.addView(earTile(NativeCore.RIGHT),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        col.addView(row)
        col.addView(pillButton("⇄  Swap ears", cardHi) { spanishEar = englishEar; updateEarTiles() }, matchWidth(top = 8))
        updateEarTiles()
        col.gap(22)

        // Big start/stop button
        bigButton = label(24f, bold = true).apply {
            gravity = Gravity.CENTER
            setOnClickListener { if (micRunning) stopMic() else startMic() }
        }
        val holder = FrameLayout(this)
        holder.addView(bigButton, FrameLayout.LayoutParams(dp(170), dp(170), Gravity.CENTER))
        col.addView(holder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(176)))
        col.gap(10)
        statusText = label(17f, bold = true).apply { gravity = Gravity.CENTER }
        col.addView(statusText, matchWidth())
        // Live mic meter: shows the phone is picking up sound.
        col.addView(label(12f, sub).apply { text = "🎙️ MIC"; gravity = Gravity.CENTER }, matchWidth(top = 10))
        micEq = EqView(this, green, 20)
        col.addView(micEq, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(4) })
        // Mic sensitivity
        val sensRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        sensRow.addView(label(13f, sub).apply { text = "Pickup:" })
        listOf("Normal", "High", "Max").forEachIndexed { i, name ->
            val pill = label(14f, bold = true).apply {
                text = name
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { micSensitivity = i; NativeCore.vadSetSensitivity(i); updateSensButtons() }
            }
            sensButtons += pill
            sensRow.addView(pill, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        }
        col.addView(sensRow, matchWidth(top = 8))
        updateSensButtons()
        warningText = label(14f, warn).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        col.addView(warningText, matchWidth(top = 6))
        updateBigButton()
        col.gap(18)

        // Conversation
        val convHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        convHeader.addView(label(13f, sub).apply { text = "CONVERSATION  ·  newest on top" },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        convHeader.addView(label(13f, enColor, bold = true).apply {
            text = "Clear"
            setOnClickListener { conversation.removeAllViews(); conversation.addView(emptyHint) }
        })
        col.addView(convHeader)
        col.gap(8)
        conversation = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        emptyHint = label(15f, sub).apply {
            text = "Tap Start and talk. Pause briefly after each sentence. " +
                "What you say and its translation will show up here."
        }
        conversation.addView(emptyHint)
        col.addView(conversation)
        col.gap(24)

        // Tools (hidden by default)
        toolsToggle = label(15f, sub, bold = true).apply {
            text = "▸ Tools & troubleshooting"
            setOnClickListener {
                val show = toolsBox.visibility != View.VISIBLE
                toolsBox.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "▾ Tools & troubleshooting" else "▸ Tools & troubleshooting"
            }
        }
        col.addView(toolsToggle)
        toolsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = rounded(card)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        toolsBox.addView(pillButton("🔊 Test voices (Spanish ear, then English ear)", cardHi) { testVoices() }, matchWidth())
        toolsBox.addView(pillButton("🎧 Beep test (needs mic on): left, then right", cardHi) { runBeepTest() }, matchWidth(top = 8))
        verdictText = label(15f, bold = true).also { toolsBox.addView(it, matchWidth(top = 8)) }
        devicesText = label(14f, sub).also { toolsBox.addView(it, matchWidth(top = 8)) }
        logText = label(12f, sub).apply { typeface = Typeface.MONOSPACE }.also { toolsBox.addView(it, matchWidth(top = 8)) }
        col.addView(toolsBox, matchWidth(top = 8))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(col)
        }
        // Android 15+ draws edge-to-edge; keep content clear of the status/nav bars.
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

    private fun matchWidth(top: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top) }

    private fun earTile(ear: Int): LinearLayout {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(10))
        }
        val title = label(15f, bold = true).apply { gravity = Gravity.CENTER }
        tile.addView(title, matchWidth())
        val eq = EqView(this, enColor, 12)
        tile.addView(eq, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)).apply { topMargin = dp(8) })
        val vol = label(13f, sub).apply { gravity = Gravity.CENTER }
        tile.addView(vol, matchWidth(top = 8))
        val seek = SeekBar(this).apply {
            max = 55 // 25%..300% in 5% steps
            progress = (volumePct(ear) - 25) / 5
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    val pct = 25 + p * 5
                    vol.text = "Volume $pct%"
                    if (fromUser) setVolumePct(ear, pct)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) { previewVolume(ear) }
            })
        }
        vol.text = "Volume ${volumePct(ear)}%"
        tile.addView(seek, matchWidth(top = 2))
        tiles[ear] = tile
        tileTitles[ear] = title
        tileEqs[ear] = eq
        tileVolumes[ear] = vol
        return tile
    }

    private fun updateEarTiles() {
        for (ear in listOf(NativeCore.LEFT, NativeCore.RIGHT)) {
            val side = if (ear == NativeCore.LEFT) "LEFT" else "RIGHT"
            val spanish = ear == spanishEar
            tileTitles[ear]?.text = if (spanish) "$side EARBUD\n🇪🇸 Spanish · them" else "$side EARBUD\n🇺🇸 English · you"
            tileEqs[ear]?.barColor = if (spanish) esColor else enColor
            setTileActive(ear, false)
        }
    }

    /** Highlights the earbud card that is currently playing. */
    private fun setTileActive(ear: Int, active: Boolean) = main.post {
        val color = if (ear == spanishEar) esColor else enColor
        tiles[ear]?.background = if (active) rounded(cardHi, 18, white) else rounded(card, 18, color)
    }

    private fun updateSensButtons() {
        sensButtons.forEachIndexed { i, b ->
            val on = i == micSensitivity
            b.background = rounded(if (on) green else cardHi, 20)
            b.setTextColor(if (on) Color.BLACK else white)
        }
    }

    /** Short sample at the new volume so you can hear the change. */
    private fun previewVolume(ear: Int) {
        val sp = speaker ?: return
        if (!speakerReady || muted.get()) return
        val lang = if (ear == spanishEar) "es" else "en"
        worker.execute { speak(sp, if (lang == "es") "Volumen" else "Volume", lang, ear) }
    }

    private fun updateBigButton() {
        bigButton.text = if (micRunning) "STOP" else "START"
        bigButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (micRunning) red else green)
        }
        updateStatus()
    }

    private fun updateStatus() {
        statusText.text = when {
            !micRunning -> if (allReady()) "Ready" else "Finish setup above, then tap Start"
            !modelReady -> "Mic on — speech model still loading"
            muted.get() -> "🔊 Speaking translation…"
            NativeCore.vadIsSpeaking() -> "🎙️ Hearing speech…"
            busy.get() > 0 -> "⏳ Translating…"
            else -> "👂 Listening…"
        }
        statusText.setTextColor(if (micRunning) white else sub)
    }

    private fun allReady() = modelReady && translator.ready && speakerReady && hasEnVoice && hasEsVoice

    private fun refreshSetup() {
        modelRow.text = when {
            modelReady -> "✅ Speech recognition"
            models.isDownloaded() -> "⏳ Speech recognition: loading…"
            else -> "⬜ Speech recognition: needs download"
        }
        downloadButton.visibility = if (!modelReady && !models.isDownloaded()) View.VISIBLE else View.GONE
        translateRow.text = translateStatus
        voiceRow.text = voiceStatus
        voicesButton.visibility = if (speakerReady && (!hasEnVoice || !hasEsVoice)) View.VISIBLE else View.GONE
        setupCard.visibility = if (allReady()) View.GONE else View.VISIBLE
        updateStatus()
    }

    private fun refreshWarnings() {
        val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val earbuds = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isStereoBluetooth(it) }
        val msg = when {
            vol == 0 -> "🔇 Media volume is off — turn it up with the volume buttons"
            vol * 4 < max -> "🔉 Media volume is low — turn it up to hear translations"
            !earbuds -> "🎧 Earbuds not connected — translations will play on the phone"
            else -> ""
        }
        warningText.text = msg
        warningText.visibility = if (msg.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun log(msg: String) {
        main.post { logText.append("• $msg\n") }
    }

    // =====================================================================
    // Conversation entries
    // =====================================================================

    /** One bubble. Spanish speaker's bubbles are amber, English speaker's blue. */
    private inner class Entry(heardLang: String, heard: String) {
        private lateinit var translationView: TextView
        private lateinit var footerView: TextView

        init {
            main.post {
                if (emptyHint.parent != null) conversation.removeView(emptyHint)
                val fromEs = heardLang == "es"
                val bubble = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(card, 16, if (fromEs) esColor else enColor)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                bubble.addView(label(14f, sub).apply {
                    text = (if (fromEs) "🇪🇸 They said: " else "🇺🇸 You said: ") + heard
                })
                translationView = label(19f, bold = true).apply { text = "…" }
                bubble.addView(translationView, matchWidth(top = 6))
                footerView = label(13f, sub).apply { text = "" }
                bubble.addView(footerView, matchWidth(top = 6))
                val lp = matchWidth(top = 0).apply { bottomMargin = dp(10) }
                conversation.addView(bubble, 0, lp)
                while (conversation.childCount > 40) conversation.removeViewAt(conversation.childCount - 1)
            }
        }

        fun translation(text: String) = main.post { translationView.text = text }
        fun footer(text: String, color: Int = sub) = main.post {
            footerView.text = text
            footerView.setTextColor(color)
        }
    }

    // =====================================================================
    // Setup: speech model, translation packs, voices
    // =====================================================================

    private var translateStatus = "⏳ Translation packs: preparing…"
    private var voiceStatus = "⏳ Voices: checking…"

    private fun downloadModel() {
        downloadButton.isEnabled = false
        Thread {
            try {
                models.download { pct -> main.post { modelRow.text = "⬇️ Speech recognition: downloading $pct%" } }
                main.post { loadModel() }
            } catch (e: Exception) {
                main.post {
                    modelRow.text = "⚠️ Download failed: ${e.message}. Check Wi-Fi and try again."
                    downloadButton.isEnabled = true
                }
            }
        }.start()
    }

    private fun loadModel() {
        modelRow.text = "⏳ Speech recognition: loading…"
        downloadButton.visibility = View.GONE
        Thread {
            val err = NativeCore.loadModel(models.modelFile.absolutePath, WHISPER_THREADS)
            main.post {
                if (err.isEmpty()) {
                    modelReady = true
                } else {
                    log("Model load failed: $err")
                    models.modelFile.delete()
                    downloadButton.isEnabled = true
                }
                refreshSetup()
            }
        }.start()
    }

    private fun prepareTranslation() {
        translateStatus = "⬇️ Translation packs: downloading (about 60 MB)…"
        Thread {
            translateStatus = try {
                translator.prepare()
                "✅ Translation (works offline)"
            } catch (e: Exception) {
                "⚠️ Translation packs failed: ${e.message}. Check internet, then reopen the app."
            }
            main.post { refreshSetup() }
        }.start()
    }

    private fun prepareVoices() {
        speaker = Speaker(this) { ok ->
            main.post {
                val sp = speaker
                if (!ok || sp == null) {
                    voiceStatus = "⚠️ Voices: the phone's text-to-speech didn't start"
                    refreshSetup()
                } else {
                    speakerReady = true
                    checkVoices(sp)
                }
            }
        }
    }

    private fun checkVoices(sp: Speaker) {
        hasEnVoice = sp.hasEnglish()
        hasEsVoice = sp.hasSpanish()
        voiceStatus = when {
            hasEnVoice && hasEsVoice -> "✅ Voices (${sp.engineLabel})"
            !hasEsVoice && !hasEnVoice -> "⬜ Voices: English and Spanish missing"
            !hasEsVoice -> "⬜ Voices: Spanish voice missing"
            else -> "⬜ Voices: English voice missing"
        }
        log("Voice engine: ${sp.engineLabel}, English=$hasEnVoice, Spanish=$hasEsVoice")
        refreshSetup()
    }

    private fun openVoiceSettings() {
        val intents = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
        )
        for (i in intents) {
            try {
                startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: Exception) {
                // try the next one
            }
        }
        voiceRow.text = "Open Settings → General management → Text-to-speech and add a Spanish voice."
    }

    // =====================================================================
    // Mic + phrase detection
    // =====================================================================

    private fun isStereoBluetooth(d: AudioDeviceInfo?) =
        d?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || d?.type == AudioDeviceInfo.TYPE_BLE_HEADSET

    private fun builtInMic(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

    @SuppressLint("MissingPermission")
    private fun startMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(micRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, micRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            log("Mic failed to start")
            rec.release()
            return
        }
        // Use the PHONE's mic: the earbud mic would force mono call mode.
        builtInMic()?.let { rec.setPreferredDevice(it) }
        NativeCore.vadSetSensitivity(micSensitivity)
        rec.startRecording()
        recorder = rec
        micRunning = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateBigButton()
        refreshWarnings()
        NativeCore.vadReset()

        val buf = ShortArray(1024) // ~64 ms
        micThread = Thread {
            var wasSpeaking = false
            var needsReset = false
            while (micRunning) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val chunk = if (n == buf.size) buf else buf.copyOf(n)
                micEq.push(NativeCore.spectrumBands(chunk, micRate, 1, 0, 20))

                if (!modelReady) continue
                if (muted.get()) { needsReset = true; continue } // don't hear our own translation
                if (needsReset) { NativeCore.vadReset(); needsReset = false }

                val phrase = NativeCore.vadPush(chunk)
                val speaking = NativeCore.vadIsSpeaking()
                if (speaking != wasSpeaking) {
                    wasSpeaking = speaking
                    main.post { updateStatus() }
                }
                if (phrase != null) handlePhraseAsync(phrase)
            }
        }.also { it.start() }

        main.postDelayed({ log("Mic: ${describe(rec.routedDevice)}") }, 600)
    }

    private fun stopMic() {
        micRunning = false
        micThread?.join(500)
        micThread = null
        recorder?.run { stop(); release() }
        recorder = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (::bigButton.isInitialized) updateBigButton()
        if (::micEq.isInitialized) micEq.clear()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != REQ_MIC) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startMic()
        else statusText.text = "The translator needs microphone permission"
    }

    // =====================================================================
    // Pipeline: phrase -> text -> translation -> voice in the right ear
    // =====================================================================

    private fun handlePhraseAsync(phrase: FloatArray) {
        busy.incrementAndGet()
        main.post { updateStatus() }
        worker.execute {
            try {
                runPipeline(phrase)
            } catch (e: Exception) {
                log("Error: ${e.message}")
            } finally {
                busy.decrementAndGet()
                main.post { updateStatus() }
            }
        }
    }

    private fun runPipeline(phrase: FloatArray) {
        val started = System.currentTimeMillis()
        val result = NativeCore.transcribe(phrase)
        if (result.isEmpty()) return
        val tab = result.indexOf('\t')
        val lang = if (tab > 0) result.substring(0, tab) else "err"
        val words = if (tab > 0) result.substring(tab + 1) else result
        if (lang == "err") { log("Speech error: $words"); return }

        val entry = Entry(lang, words)
        if (!translator.ready) {
            entry.translation(words)
            entry.footer("⚠️ Translation packs not ready yet", warn)
            return
        }
        val target = if (lang == "es") "en" else "es"
        val translated = translator.translate(words, lang)
        entry.translation((if (target == "es") "🇪🇸 " else "🇺🇸 ") + translated)

        val ear = if (target == "es") spanishEar else englishEar
        val earName = if (ear == NativeCore.LEFT) "left" else "right"
        val sp = speaker
        if (!speakerReady || sp == null) {
            entry.footer("⚠️ No voice: the phone's voices aren't ready", warn)
            return
        }
        val secs = "%.1f".format((System.currentTimeMillis() - started) / 1000.0)
        entry.footer("🔊 Playing in $earName earbud · ready in ${secs}s")
        val how = speak(sp, translated, target, ear)
        if (how == null) {
            entry.footer("⚠️ No voice: ${sp.lastError}", warn)
            log("Voice failed: ${sp.lastError}")
        } else {
            entry.footer("🔊 Played in $earName earbud · ready in ${secs}s$how")
        }
    }

    /**
     * Speaks [text] into one ear. Returns null on failure, otherwise "" (main
     * path) or a note about the backup path that was used.
     */
    private fun speak(sp: Speaker, text: String, lang: String, ear: Int): String? {
        muted.set(true)
        main.post { updateStatus() }
        try {
            val wav = sp.synthesize(text, lang)
            if (wav != null && playWav(wav, ear)) return ""
            log("Main voice path failed (${sp.lastError}); using backup")
            val pan = if (ear == NativeCore.LEFT) -1f else 1f
            val stop = AtomicBoolean(false)
            fakeMeter(ear, stop)
            val ok = try {
                sp.speakPanned(text, lang, pan, (volumePct(ear) / 100f).coerceAtMost(1f))
            } finally {
                stop.set(true)
            }
            return if (ok) " · backup voice" else null
        } finally {
            Thread.sleep(250) // let the room go quiet before listening again
            muted.set(false)
            main.post { updateStatus() }
        }
    }

    /** Plays TTS WAV audio in one ear at that earbud's volume. Blocking. */
    private fun playWav(wav: ByteArray, ear: Int): Boolean {
        val rate = NativeCore.wavSampleRate(wav)
        val pcm = NativeCore.wavToStereo(wav, ear, volumePct(ear) / 100f)
        if (rate <= 0 || pcm == null || pcm.isEmpty()) return false
        return playStereo(pcm, rate, AudioAttributes.CONTENT_TYPE_SPEECH, ear) != null
    }

    /** Animated meter for the backup voice path (no audio data to analyze there). */
    private fun fakeMeter(ear: Int, stop: AtomicBoolean) {
        val eq = tileEqs[ear] ?: return
        setTileActive(ear, true)
        Thread {
            val rnd = java.util.Random()
            while (!stop.get()) {
                eq.push(FloatArray(12) { i -> (0.35f + 0.5f * rnd.nextFloat()) * (1f - i / 20f) })
                Thread.sleep(60)
            }
            setTileActive(ear, false)
        }.start()
    }

    /** Result of a successful playback; [device] may be null if Android didn't report it. */
    private class Played(val device: AudioDeviceInfo?)

    /** Plays interleaved stereo PCM16. Blocking. Returns null on failure. */
    private fun playStereo(pcm: ShortArray, rate: Int, contentType: Int, meterEar: Int? = null): Played? {
        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(contentType)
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
            if (track.write(pcm, 0, pcm.size) <= 0) {
                track.release()
                return null
            }
            val eq = meterEar?.let { tileEqs[it] }
            if (meterEar != null) setTileActive(meterEar, true)
            track.play()
            // Follow the playback position and feed that earbud's meter with what's playing now.
            val totalFrames = pcm.size / 2
            val started = System.currentTimeMillis()
            val limitMs = totalFrames * 1000L / rate + 1500
            var routed: AudioDeviceInfo? = null
            while (true) {
                val elapsed = System.currentTimeMillis() - started
                val head = track.playbackHeadPosition
                if (head >= totalFrames || elapsed > limitMs) break
                if (routed == null && elapsed > 150) routed = track.routedDevice
                if (eq != null && meterEar != null) {
                    val from = head * 2
                    val to = minOf(pcm.size, from + 2048)
                    if (to - from > 64) {
                        eq.push(NativeCore.spectrumBands(pcm.copyOfRange(from, to), rate, 2, meterEar, 12))
                    }
                }
                Thread.sleep(40)
            }
            if (routed == null) routed = track.routedDevice
            Thread.sleep(100)
            track.stop()
            track.release()
            if (meterEar != null) setTileActive(meterEar, false)
            Played(routed)
        } catch (e: Exception) {
            log("Playback error: ${e.message}")
            null
        }
    }

    // =====================================================================
    // Tools
    // =====================================================================

    private fun testVoices() {
        val sp = speaker
        if (!speakerReady || sp == null) {
            verdictText.text = "Voices aren't ready yet."
            return
        }
        verdictText.text = "Playing a Spanish test in the Spanish ear, then English in the English ear…"
        worker.execute {
            val es = speak(sp, "Hola, ¿me escuchas bien?", "es", spanishEar)
            val esErr = sp.lastError
            Thread.sleep(400)
            val en = speak(sp, "Hello, can you hear me?", "en", englishEar)
            val enErr = sp.lastError
            main.post {
                verdictText.text =
                    "Spanish voice: ${if (es != null) "✅ played$es" else "❌ $esErr"}\n" +
                    "English voice: ${if (en != null) "✅ played$en" else "❌ $enErr"}"
            }
        }
    }

    private fun runBeepTest() {
        if (!micRunning) {
            verdictText.text = "Tap START first — the beep test runs with the mic on, like real use."
            return
        }
        verdictText.text = "Low beep LEFT, then high beep RIGHT…"
        worker.execute {
            muted.set(true)
            val left = playStereo(NativeCore.generateTone(660, 700, playRate, NativeCore.LEFT), playRate,
                AudioAttributes.CONTENT_TYPE_SONIFICATION, NativeCore.LEFT)
            Thread.sleep(500)
            val right = playStereo(NativeCore.generateTone(990, 700, playRate, NativeCore.RIGHT), playRate,
                AudioAttributes.CONTENT_TYPE_SONIFICATION, NativeCore.RIGHT)
            muted.set(false)
            val mic = recorder?.routedDevice
            val verdict = when {
                isStereoBluetooth(left?.device) && isStereoBluetooth(right?.device) &&
                    mic?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                    "✅ Earbuds in stereo with the phone mic on. Low beep should be LEFT only, high beep RIGHT only."
                left == null || right == null -> "❌ Beep playback failed — see log below."
                left.device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "❌ Earbuds switched to mono call mode."
                left.device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "⚠️ Played on the phone speaker — connect your earbuds."
                else -> "⚠️ Unclear: played on ${describe(left.device)}"
            }
            main.post { verdictText.text = verdict }
        }
    }

    private fun describe(d: AudioDeviceInfo?): String {
        if (d == null) return "unknown"
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone mic"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "phone speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "phone earpiece"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth stereo"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth call mode (mono)"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE audio"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headphones"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            else -> "type ${d.type}"
        }
        val name = d.productName?.toString().orEmpty()
        return if (name.isBlank()) kind else "$kind — $name"
    }

    private fun refreshDevices() {
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isStereoBluetooth(it) }
        devicesText.text = if (outs.isEmpty()) "Earbuds: not connected"
        else "Earbuds: " + outs.joinToString("; ") { describe(it) }
        refreshWarnings()
    }

    companion object {
        private const val REQ_MIC = 1
        private const val WHISPER_THREADS = 6
    }
}
