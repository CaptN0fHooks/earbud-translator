//! Simple energy-based voice activity detection.
//!
//! Feed 16 kHz mono PCM16 in any chunk size. When someone finishes a phrase
//! (a short pause after speech), `push` returns that phrase as f32 samples,
//! ready for Whisper.

pub const SAMPLE_RATE: usize = 16_000;
const FRAME: usize = SAMPLE_RATE / 50; // 20 ms
const START_FRAMES: usize = 3; // 60 ms of voice to start
const END_SILENCE_FRAMES: usize = 35; // 700 ms pause ends a phrase
const PRE_ROLL_FRAMES: usize = 15; // keep 300 ms before speech started
const MIN_SPEECH_FRAMES: usize = 15; // ignore blips under 300 ms
const MAX_FRAMES: usize = 50 * 12; // force a cut at 12 s
const MIN_THRESHOLD: f32 = 0.012;

pub struct Segmenter {
    pending: Vec<i16>,
    pre_roll: std::collections::VecDeque<Vec<i16>>,
    speech: Vec<i16>,
    in_speech: bool,
    voiced_run: usize,
    silent_run: usize,
    voiced_total: usize,
    frames_in_speech: usize,
    noise_floor: f32,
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
            noise_floor: 0.005,
        }
    }

    pub fn is_speaking(&self) -> bool {
        self.in_speech
    }

    fn threshold(&self) -> f32 {
        (self.noise_floor * 3.0).max(MIN_THRESHOLD)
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
        let voiced = level > self.threshold();

        if !self.in_speech {
            // Track background noise only while nobody is talking.
            if !voiced {
                self.noise_floor = self.noise_floor * 0.95 + level * 0.05;
            }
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
        if voiced {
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
        let mut pcm = voice(1000);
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

    #[test]
    fn long_speech_is_cut_at_max() {
        let mut s = Segmenter::new();
        let out = feed(&mut s, &voice(20_000));
        assert!(!out.is_empty());
        assert!(out[0].len() <= MAX_FRAMES * FRAME);
    }
}
