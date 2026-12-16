//! Simple energy-based voice activity detection.
//!
//! Feed 16 kHz mono PCM16 in any chunk size. When someone finishes a phrase
//! (a short pause after speech), `push` returns that phrase as f32 samples,
//! ready for Whisper.

pub const SAMPLE_RATE: usize = 16_000;
const FRAME: usize = SAMPLE_RATE / 50; // 20 ms
const START_FRAMES: usize = 3; // 60 ms of voice to start
const END_SILENCE_FRAMES: usize = 25; // 500 ms pause ends a phrase
const PRE_ROLL_FRAMES: usize = 25; // keep 500 ms before speech started (don't clip first word)
const MIN_SPEECH_FRAMES: usize = 15; // ignore blips under 300 ms
const MAX_FRAMES: usize = 50 * 12; // force a cut at 12 s

/// How easily speech is picked up. Higher = hears quieter / farther voices,
/// but also more background noise.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Sensitivity {
    start_mult: f32,
    min_start: f32,
    end_mult: f32,
    min_end: f32,
}

impl Sensitivity {
    pub const NORMAL: Self = Self { start_mult: 3.0, min_start: 0.010, end_mult: 2.0, min_end: 0.008 };
    pub const HIGH: Self = Self { start_mult: 2.2, min_start: 0.006, end_mult: 1.6, min_end: 0.005 };
    pub const MAX: Self = Self { start_mult: 1.7, min_start: 0.0035, end_mult: 1.3, min_end: 0.003 };

    /// 0 = normal, 1 = high (default), 2 = max.
    pub fn from_code(code: i32) -> Self {
        match code {
            0 => Self::NORMAL,
            2 => Self::MAX,
            _ => Self::HIGH,
        }
    }
}
const NOISE_WINDOW_FRAMES: usize = 250; // last 5 s of levels
const CALIBRATION_FRAMES: usize = 15; // listen 300 ms before detecting anything

pub struct Segmenter {
    pending: Vec<i16>,
    pre_roll: std::collections::VecDeque<Vec<i16>>,
    speech: Vec<i16>,
    in_speech: bool,
    voiced_run: usize,
    silent_run: usize,
    voiced_total: usize,
    frames_in_speech: usize,
    /// Recent frame levels. The quietest ones tell us how loud the room is.
    levels: std::collections::VecDeque<f32>,
    noise_floor: f32,
    sens: Sensitivity,
}

impl Default for Segmenter {
    fn default() -> Self {
        Self::new()
    }
}

impl Segmenter {
    pub fn new() -> Self {
        Self {
            pending: Vec::with_capacity(FRAME * 2),
            pre_roll: std::collections::VecDeque::with_capacity(PRE_ROLL_FRAMES + 1),
            speech: Vec::new(),
            in_speech: false,
            voiced_run: 0,
            silent_run: 0,
            voiced_total: 0,
            frames_in_speech: 0,
            levels: std::collections::VecDeque::with_capacity(NOISE_WINDOW_FRAMES + 1),
            noise_floor: 0.0,
            sens: Sensitivity::HIGH,
        }
    }

    pub fn set_sensitivity(&mut self, sens: Sensitivity) {
        self.sens = sens;
    }

    pub fn is_speaking(&self) -> bool {
        self.in_speech
    }

    /// Level that counts as someone starting to talk.
    fn start_threshold(&self) -> f32 {
        (self.noise_floor * self.sens.start_mult).max(self.sens.min_start)
    }

    /// Level below which a frame counts as a pause (lower than start, so
    /// soft word endings don't cut a phrase short).
    fn end_threshold(&self) -> f32 {
        (self.noise_floor * self.sens.end_mult).max(self.sens.min_end)
    }

    /// Room noise = 10th percentile of the last few seconds of levels.
    /// Even during speech there are tiny gaps between words, so this keeps
    /// tracking the room instead of getting stuck.
    fn update_noise_floor(&mut self, level: f32) {
        self.levels.push_back(level);
        if self.levels.len() > NOISE_WINDOW_FRAMES {
            self.levels.pop_front();
        }
        let mut sorted: Vec<f32> = self.levels.iter().copied().collect();
        sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        self.noise_floor = sorted[sorted.len() / 10];
    }

    /// Push audio. Returns a finished phrase (f32, -1..1) when one completes.
    pub fn push(&mut self, samples: &[i16]) -> Option<Vec<f32>> {
        self.pending.extend_from_slice(samples);
        let mut finished = None;
        while self.pending.len() >= FRAME {
            let frame: Vec<i16> = self.pending.drain(..FRAME).collect();
            if let Some(phrase) = self.process_frame(frame) {
                finished = Some(phrase); // at most one per push in practice
            }
        }
        finished
    }

    fn process_frame(&mut self, frame: Vec<i16>) -> Option<Vec<f32>> {
        let level = crate::audio::rms_level(&frame);
        self.update_noise_floor(level);
        if self.levels.len() < CALIBRATION_FRAMES {
            return None;
        }

        if !self.in_speech {
            let voiced = level > self.start_threshold();
            self.voiced_run = if voiced { self.voiced_run + 1 } else { 0 };
            self.pre_roll.push_back(frame);
            if self.pre_roll.len() > PRE_ROLL_FRAMES {
                self.pre_roll.pop_front();
            }
            if self.voiced_run >= START_FRAMES {
                self.in_speech = true;
                self.speech.clear();
                for f in self.pre_roll.drain(..) {
                    self.speech.extend_from_slice(&f);
                }
                self.frames_in_speech = self.speech.len() / FRAME;
                self.voiced_total = self.voiced_run;
                self.silent_run = 0;
            }
            return None;
        }

        self.speech.extend_from_slice(&frame);
        self.frames_in_speech += 1;
        if level > self.end_threshold() {
            self.silent_run = 0;
            self.voiced_total += 1;
        } else {
            self.silent_run += 1;
        }

        if self.silent_run >= END_SILENCE_FRAMES || self.frames_in_speech >= MAX_FRAMES {
            let enough = self.voiced_total >= MIN_SPEECH_FRAMES;
            let pcm = std::mem::take(&mut self.speech);
            self.reset_state();
            if enough {
                return Some(pcm.iter().map(|&s| s as f32 / 32768.0).collect());
            }
        }
        None
    }

    fn reset_state(&mut self) {
        self.in_speech = false;
        self.voiced_run = 0;
        self.silent_run = 0;
        self.voiced_total = 0;
        self.frames_in_speech = 0;
        self.pre_roll.clear();
    }

    pub fn reset(&mut self) {
        self.pending.clear();
        self.speech.clear();
        self.levels.clear();
        self.noise_floor = 0.0;
        self.reset_state();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn silence(ms: usize) -> Vec<i16> {
        vec![0; SAMPLE_RATE * ms / 1000]
    }

    fn noise(ms: usize, amp: i16) -> Vec<i16> {
        // deterministic pseudo-noise
        let mut x: u32 = 12345;
        (0..SAMPLE_RATE * ms / 1000)
            .map(|_| {
                x = x.wrapping_mul(1_103_515_245).wrapping_add(12_345);
                (((x >> 16) as i32 % (2 * amp as i32 + 1)) - amp as i32) as i16
            })
            .collect()
    }

    fn voice(ms: usize) -> Vec<i16> {
        let n = SAMPLE_RATE * ms / 1000;
        (0..n)
            .map(|i| ((i as f32 * 2.0 * std::f32::consts::PI * 220.0 / SAMPLE_RATE as f32).sin() * 8000.0) as i16)
            .collect()
    }

    fn feed(seg: &mut Segmenter, pcm: &[i16]) -> Vec<Vec<f32>> {
        pcm.chunks(1024).filter_map(|c| seg.push(c)).collect()
    }

    #[test]
    fn silence_produces_nothing() {
        let mut s = Segmenter::new();
        assert!(feed(&mut s, &silence(3000)).is_empty());
    }

    #[test]
    fn quiet_background_noise_produces_nothing() {
        let mut s = Segmenter::new();
        assert!(feed(&mut s, &noise(3000, 150)).is_empty());
    }

    #[test]
    fn one_phrase_is_detected_after_pause() {
        let mut s = Segmenter::new();
        let mut pcm = silence(500);
        pcm.extend(voice(1500));
        pcm.extend(silence(1000));
        let out = feed(&mut s, &pcm);
        assert_eq!(out.len(), 1);
        let secs = out[0].len() as f32 / SAMPLE_RATE as f32;
        assert!(secs > 1.5 && secs < 2.8, "phrase length {secs}");
    }

    #[test]
    fn two_phrases_are_split() {
        let mut s = Segmenter::new();
        let mut pcm = silence(400);
        pcm.extend(voice(1000));
        pcm.extend(silence(1000));
        pcm.extend(voice(800));
        pcm.extend(silence(1000));
        assert_eq!(feed(&mut s, &pcm).len(), 2);
    }

    #[test]
    fn short_blip_is_ignored() {
        let mut s = Segmenter::new();
        let mut pcm = silence(300);
        pcm.extend(voice(100));
        pcm.extend(silence(1500));
        assert!(feed(&mut s, &pcm).is_empty());
    }

    fn mix(a: &[i16], b: &[i16]) -> Vec<i16> {
        a.iter().zip(b).map(|(&x, &y)| x.saturating_add(y)).collect()
    }

    #[test]
    fn loud_room_still_detects_pauses() {
        // Constant background noise well above the old fixed threshold.
        let mut s = Segmenter::new();
        let mut speech = silence(1000);
        speech.extend(voice(1200));
        speech.extend(silence(1200));
        speech.extend(voice(1000));
        speech.extend(silence(1200));
        let room = noise(speech.len() * 1000 / SAMPLE_RATE, 1500);
        let out = feed(&mut s, &mix(&speech, &room));
        assert_eq!(out.len(), 2, "expected two phrases in a noisy room");
        for p in &out {
            let secs = p.len() as f32 / SAMPLE_RATE as f32;
            assert!(secs < 3.0, "phrase too long: {secs}s");
        }
    }

    #[test]
    fn single_words_with_pauses_are_split() {
        // "Hello. Goodbye. Welcome. Weather." with ~1 s pauses.
        let mut s = Segmenter::new();
        let mut pcm = silence(500);
        for _ in 0..4 {
            pcm.extend(voice(500));
            pcm.extend(silence(1000));
        }
        assert_eq!(feed(&mut s, &pcm).len(), 4);
    }

    fn quiet_voice(ms: usize) -> Vec<i16> {
        // A soft or distant voice: about 1/20 the level of `voice`.
        voice(ms).iter().map(|s| s / 20).collect()
    }

    #[test]
    fn quiet_voice_heard_on_high_not_normal() {
        let mut pcm = silence(500);
        pcm.extend(quiet_voice(1200));
        pcm.extend(silence(1000));

        let mut normal = Segmenter::new();
        normal.set_sensitivity(Sensitivity::NORMAL);
        assert!(feed(&mut normal, &pcm).is_empty());

        let mut high = Segmenter::new(); // default is HIGH
        assert_eq!(feed(&mut high, &pcm).len(), 1);
    }

    #[test]
    fn first_word_is_not_clipped() {
        // The phrase returned should include audio from before detection kicked in.
        let mut s = Segmenter::new();
        let mut pcm = silence(1000);
        pcm.extend(voice(1000));
        pcm.extend(silence(800));
        let out = feed(&mut s, &pcm);
        let secs = out[0].len() as f32 / SAMPLE_RATE as f32;
        assert!(secs >= 1.0 + 0.4, "pre-roll missing: {secs}s");
    }

    #[test]
    fn long_speech_is_cut_at_max() {
        // 20 s of non-stop talking (words with tiny 100 ms gaps).
        let mut s = Segmenter::new();
        let mut pcm = silence(400);
        for _ in 0..40 {
            pcm.extend(voice(400));
            pcm.extend(silence(100));
        }
        let out = feed(&mut s, &pcm);
        assert!(!out.is_empty());
        assert!(out[0].len() <= MAX_FRAMES * FRAME);
    }
}
