package com.captn0fhooks.earbudtranslator

/** Bridge to the Rust audio core (libearbud_core.so, built from /core). */
object NativeCore {
    const val LEFT = 0
    const val RIGHT = 1
    const val BOTH = 2

    init {
        System.loadLibrary("earbud_core")
    }

    @JvmStatic external fun version(): String

    /** Interleaved stereo PCM16 tone in one ear. */
    @JvmStatic external fun generateTone(freqHz: Int, durationMs: Int, sampleRate: Int, channel: Int): ShortArray

    /** Mic level, 0.0..1.0. */
    @JvmStatic external fun rmsLevel(samples: ShortArray): Float

    /** Loads the Whisper model. Returns "" on success, else an error message. */
    @JvmStatic external fun loadModel(path: String, threads: Int): String

    @JvmStatic external fun isModelLoaded(): Boolean

    /** Feed 16 kHz mic audio. Returns a finished phrase when the speaker pauses, else null. */
    @JvmStatic external fun vadPush(samples16k: ShortArray): FloatArray?

    @JvmStatic external fun vadIsSpeaking(): Boolean

    @JvmStatic external fun vadReset()

    /** "en\ttext", "es\ttext", "" (nothing said) or "err\tmessage". */
    @JvmStatic external fun transcribe(pcm16k: FloatArray): String

    /** Sample rate of a 16-bit WAV, or 0 if it can't be read. */
    @JvmStatic external fun wavSampleRate(wav: ByteArray): Int

    /**
     * WAV voice leveled and scaled by [gain] (1.0 = normal, soft-limited), as
     * interleaved stereo only in the chosen ear. Null if unreadable.
     */
    @JvmStatic external fun wavToStereo(wav: ByteArray, channel: Int, gain: Float): ShortArray?

    /** 0 = normal, 1 = high (default), 2 = max. */
    @JvmStatic external fun vadSetSensitivity(level: Int)

    /** EQ band levels 0..1. stride/offset pick a channel from interleaved audio. */
    @JvmStatic external fun spectrumBands(samples: ShortArray, sampleRate: Int, stride: Int, offset: Int, bands: Int): FloatArray
}
