//! Speech-to-text with Whisper, limited to English and Spanish.

use whisper_rs::{FullParams, SamplingStrategy, WhisperContext, WhisperContextParameters, WhisperState};

/// Smallest window: 384 ≈ 7.7 s. Smaller windows hurt accuracy.
const MIN_AUDIO_CTX: i32 = 384;
const MAX_AUDIO_CTX: i32 = 1500;

pub struct Transcript {
    /// "en" or "es"
    pub lang: &'static str,
    pub text: String,
}

pub struct Engine {
    state: WhisperState,
    threads: usize,
    en_id: usize,
    es_id: usize,
}

impl Engine {
    pub fn load(model_path: &str, threads: usize) -> Result<Self, String> {
        let ctx = WhisperContext::new_with_params(model_path, WhisperContextParameters::default())
            .map_err(|e| format!("load model: {e:?}"))?;
        let state = ctx.create_state().map_err(|e| format!("create state: {e:?}"))?;
        let en_id = whisper_rs::get_lang_id("en").ok_or("no 'en' id")? as usize;
        let es_id = whisper_rs::get_lang_id("es").ok_or("no 'es' id")? as usize;
        let mut engine = Self { state, threads: threads.max(1), en_id, es_id };
        // Warm-up: primes the model and sets a short audio window, so even the
        // first real phrase is fast (language detection reuses that window).
        let _ = engine.run(&vec![0.0; crate::vad::SAMPLE_RATE], "en", MIN_AUDIO_CTX);
        Ok(engine)
    }

    /// Whisper normally processes a fixed 30 s window, padding short phrases
    /// with silence. Shrinking the window to fit the phrase is the main speed win.
    /// 1500 = 30 s, i.e. 50 per second.
    pub fn audio_ctx_for(samples: usize) -> i32 {
        let secs = samples as f32 / crate::vad::SAMPLE_RATE as f32;
        ((secs * 50.0).ceil() as i32 + 64).clamp(MIN_AUDIO_CTX, MAX_AUDIO_CTX)
    }

    fn run(&mut self, pcm16k: &[f32], lang: &'static str, audio_ctx: i32) -> Result<(), String> {
        let mut params = FullParams::new(SamplingStrategy::Greedy { best_of: 1 });
        params.set_language(Some(lang));
        params.set_audio_ctx(audio_ctx);
        params.set_n_threads(self.threads as i32);
        params.set_no_context(true);
        params.set_single_segment(true);
        params.set_no_timestamps(true);
        params.set_suppress_blank(true);
        params.set_suppress_nst(true);
        params.set_temperature_inc(0.0); // no slow retries
        params.set_print_special(false);
        params.set_print_progress(false);
        params.set_print_realtime(false);
        params.set_print_timestamps(false);
        self.state
            .full(params, pcm16k)
            .map_err(|e| format!("transcribe: {e:?}"))
    }

    /// Detect English vs Spanish, then transcribe in that language.
    pub fn transcribe(&mut self, pcm16k: &[f32]) -> Result<Option<Transcript>, String> {
        if pcm16k.len() < crate::vad::SAMPLE_RATE / 4 {
            return Ok(None);
        }

        // 1) Language: only choose between English and Spanish. This reuses the
        //    short audio window from the previous phrase (≥ 7.7 s), plenty to
        //    recognize the language.
        self.state
            .pcm_to_mel(pcm16k, self.threads)
            .map_err(|e| format!("mel: {e:?}"))?;
        let (_, probs) = self
            .state
            .lang_detect(0, self.threads)
            .map_err(|e| format!("lang detect: {e:?}"))?;
        let p_en = probs.get(self.en_id).copied().unwrap_or(0.0);
        let p_es = probs.get(self.es_id).copied().unwrap_or(0.0);
        let lang: &'static str = if p_es > p_en { "es" } else { "en" };

        // 2) Transcribe with a window sized to the phrase.
        self.run(pcm16k, lang, Self::audio_ctx_for(pcm16k.len()))?;

        let mut text = String::new();
        for seg in self.state.as_iter() {
            if seg.no_speech_probability() > 0.6 {
                continue;
            }
            if let Ok(s) = seg.to_str_lossy() {
                text.push_str(&s);
            }
        }
        let text = clean(&text);
        if text.is_empty() {
            return Ok(None);
        }
        Ok(Some(Transcript { lang, text }))
    }
}

/// Trim and drop Whisper's bracketed non-speech tags like "[Music]" or "(applause)".
pub fn clean(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut depth = 0i32;
    for c in raw.chars() {
        match c {
            '[' | '(' | '*' if depth == 0 => depth = 1,
            ']' | ')' | '*' if depth == 1 => depth = 0,
            _ if depth == 0 => out.push(c),
            _ => {}
        }
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

#[cfg(test)]
mod tests {
    use super::{clean, Engine};

    #[test]
    fn audio_window_fits_phrase() {
        let sr = crate::vad::SAMPLE_RATE;
        assert_eq!(Engine::audio_ctx_for(sr), 384); // 1 s -> minimum
        assert_eq!(Engine::audio_ctx_for(sr * 12), 664); // 12 s max phrase
        assert!(Engine::audio_ctx_for(sr * 12) as usize >= 12 * 50); // covers the audio
        assert_eq!(Engine::audio_ctx_for(sr * 60), 1500); // capped
    }

    #[test]
    fn clean_strips_tags_and_spaces() {
        assert_eq!(clean("  [Music]  Hola,  ¿cómo estás? "), "Hola, ¿cómo estás?");
        assert_eq!(clean("(applause)"), "");
        assert_eq!(clean("*laughs* Hello there"), "Hello there");
        assert_eq!(clean("Where is the bathroom?"), "Where is the bathroom?");
    }
}
