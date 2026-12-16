//! Earbud Translator audio core.
//!
//! Step 1/2 scope: generate stereo test tones routed to one ear, and measure
//! mic level. Later steps add voice activity detection, Whisper speech-to-text
//! with language detection, and per-ear routing of translated speech.

pub mod audio;
pub mod spectrum;
pub mod stt;
pub mod vad;
pub mod wav;

use std::sync::{LazyLock, Mutex};

use jni::objects::{JByteArray, JClass, JFloatArray, JShortArray, JString};
use jni::sys::{jboolean, jfloat, jfloatArray, jint, jshortArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

static ENGINE: Mutex<Option<stt::Engine>> = Mutex::new(None);
static VAD: LazyLock<Mutex<vad::Segmenter>> = LazyLock::new(|| Mutex::new(vad::Segmenter::new()));

fn to_jstring(env: &JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn read_shorts(env: &JNIEnv, arr: &JShortArray) -> Vec<i16> {
    let len = env.get_array_length(arr).unwrap_or(0).max(0) as usize;
    let mut buf = vec![0i16; len];
    if len > 0 && env.get_short_array_region(arr, 0, &mut buf).is_err() {
        buf.clear();
    }
    buf
}

/// Kotlin: `NativeCore.loadModel(path, threads): String` — "" on success, else the error.
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_loadModel<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    threads: jint,
) -> jstring {
    let path: String = match env.get_string(&path) {
        Ok(p) => p.into(),
        Err(e) => return to_jstring(&env, &format!("bad path: {e}")),
    };
    let result = match stt::Engine::load(&path, threads.max(1) as usize) {
        Ok(engine) => {
            *ENGINE.lock().unwrap_or_else(|p| p.into_inner()) = Some(engine);
            String::new()
        }
        Err(e) => e,
    };
    to_jstring(&env, &result)
}

/// Kotlin: `NativeCore.isModelLoaded(): Boolean`
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_isModelLoaded<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jboolean {
    if ENGINE.lock().map(|g| g.is_some()).unwrap_or(false) { JNI_TRUE } else { JNI_FALSE }
}

/// Kotlin: `NativeCore.vadPush(samples16k: ShortArray): FloatArray?`
/// Returns a finished phrase when someone pauses, otherwise null.
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_vadPush<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JShortArray<'local>,
) -> jfloatArray {
    let pcm = read_shorts(&env, &samples);
    let phrase = VAD.lock().unwrap_or_else(|p| p.into_inner()).push(&pcm);
    match phrase {
        None => std::ptr::null_mut(),
        Some(p) => match env.new_float_array(p.len() as i32) {
            Ok(arr) if env.set_float_array_region(&arr, 0, &p).is_ok() => arr.into_raw(),
            _ => std::ptr::null_mut(),
        },
    }
}

/// Kotlin: `NativeCore.vadIsSpeaking(): Boolean`
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_vadIsSpeaking<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jboolean {
    if VAD.lock().map(|v| v.is_speaking()).unwrap_or(false) { JNI_TRUE } else { JNI_FALSE }
}

/// Kotlin: `NativeCore.vadReset()`
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_vadReset<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    VAD.lock().unwrap_or_else(|p| p.into_inner()).reset();
}

/// Kotlin: `NativeCore.transcribe(pcm16k: FloatArray): String`
/// Returns "en\t<text>", "es\t<text>", "" when nothing was said, or "err\t<message>".
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_transcribe<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    pcm: JFloatArray<'local>,
) -> jstring {
    let len = env.get_array_length(&pcm).unwrap_or(0).max(0) as usize;
    let mut buf = vec![0f32; len];
    if len > 0 && env.get_float_array_region(&pcm, 0, &mut buf).is_err() {
        return to_jstring(&env, "err\tcould not read audio");
    }
    audio::normalize(&mut buf, 8.0); // lift soft/distant voices for Whisper
    let mut guard = ENGINE.lock().unwrap_or_else(|p| p.into_inner());
    let out = match guard.as_mut() {
        None => "err\tspeech model not loaded".to_string(),
        Some(engine) => match engine.transcribe(&buf) {
            Ok(Some(t)) => format!("{}\t{}", t.lang, t.text),
            Ok(None) => String::new(),
            Err(e) => format!("err\t{e}"),
        },
    };
    to_jstring(&env, &out)
}

/// Kotlin: `NativeCore.version(): String`
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_version<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let text = format!("earbud_core {}", env!("CARGO_PKG_VERSION"));
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Kotlin: `NativeCore.generateTone(freqHz, durationMs, sampleRate, channel): ShortArray`
/// Returns interleaved stereo PCM16. channel: 0 = left, 1 = right, 2 = both.
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_generateTone<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    freq_hz: jint,
    duration_ms: jint,
    sample_rate: jint,
    channel: jint,
) -> jshortArray {
    let ear = audio::Ear::from_code(channel);
    let pcm = audio::stereo_tone(
        freq_hz.max(1) as f32,
        duration_ms.max(0) as u32,
        sample_rate.max(8000) as u32,
        ear,
    );
    let arr = match env.new_short_array(pcm.len() as i32) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_short_array_region(&arr, 0, &pcm).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

/// Kotlin: `NativeCore.rmsLevel(samples: ShortArray): Float` — 0.0 (silent) to 1.0 (full scale).
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_rmsLevel<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JShortArray<'local>,
) -> jfloat {
    audio::rms_level(&read_shorts(&env, &samples))
}

fn read_bytes(env: &JNIEnv, arr: &JByteArray) -> Vec<u8> {
    env.convert_byte_array(arr).unwrap_or_default()
}

/// Kotlin: `NativeCore.wavSampleRate(wav: ByteArray): Int` — 0 if the WAV can't be read.
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_wavSampleRate<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    wav: JByteArray<'local>,
) -> jint {
    wav::parse(&read_bytes(&env, &wav)).map(|w| w.sample_rate as jint).unwrap_or(0)
}

/// Kotlin: `NativeCore.wavToStereo(wav: ByteArray, channel: Int, gain: Float): ShortArray?`
/// Voice leveled, scaled by `gain` (1.0 = normal) with a soft limiter, and placed
/// only in the chosen ear (0 = left, 1 = right, 2 = both).
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_wavToStereo<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    wav: JByteArray<'local>,
    channel: jint,
    gain: jfloat,
) -> jshortArray {
    let Ok(parsed) = wav::parse(&read_bytes(&env, &wav)) else {
        return std::ptr::null_mut();
    };
    let voice = audio::loud_voice(&parsed.mono, gain);
    let pcm = wav::pan_to_stereo(&voice, audio::Ear::from_code(channel));
    match env.new_short_array(pcm.len() as i32) {
        Ok(arr) if env.set_short_array_region(&arr, 0, &pcm).is_ok() => arr.into_raw(),
        _ => std::ptr::null_mut(),
    }
}

/// Kotlin: `NativeCore.vadSetSensitivity(level: Int)` — 0 normal, 1 high, 2 max.
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_vadSetSensitivity<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    level: jint,
) {
    VAD.lock()
        .unwrap_or_else(|p| p.into_inner())
        .set_sensitivity(vad::Sensitivity::from_code(level));
}

/// Kotlin: `NativeCore.spectrumBands(samples, sampleRate, stride, offset, bands): FloatArray`
/// Band levels 0..1 for the EQ meters.
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_spectrumBands<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JShortArray<'local>,
    sample_rate: jint,
    stride: jint,
    offset: jint,
    bands: jint,
) -> jfloatArray {
    let pcm = read_shorts(&env, &samples);
    let out = spectrum::bands(
        &pcm,
        sample_rate.max(1) as u32,
        stride.max(1) as usize,
        offset.max(0) as usize,
        bands.clamp(1, 64) as usize,
    );
    match env.new_float_array(out.len() as i32) {
        Ok(arr) if env.set_float_array_region(&arr, 0, &out).is_ok() => arr.into_raw(),
        _ => std::ptr::null_mut(),
    }
}
