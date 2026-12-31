use flate2::read::GzDecoder;
use jni::{
    JNIEnv,
    objects::{JObject, JShortArray, JString},
    sys::jstring,
};
use std::{collections::BTreeMap, fs::File, io::Read, ptr::null_mut};
use tinyasr::{Event, Files, Models, Session, Vad, VadState, lid};

fn unpack(path: String) -> Option<Vec<u8>> {
    let mut bytes = Vec::new();
    GzDecoder::new(File::open(path).ok()?)
        .read_to_end(&mut bytes)
        .ok()?;
    Some(bytes)
}

#[derive(Default)]
struct Transcript {
    text: String,
    committed: usize,
    session_start: usize,
}

impl Transcript {
    fn update(&mut self, events: Vec<Event>) -> bool {
        let mut changed = false;
        for event in events {
            if matches!(event, Event::Replace(_)) {
                self.committed = self.session_start;
            }
            match event {
                Event::Commit(words) | Event::Replace(words) => {
                    self.text.truncate(self.committed);
                    self.append(words);
                    self.committed = self.text.len();
                }
                Event::Partial { open, tail } => {
                    self.text.truncate(self.committed);
                    self.append(open);
                    self.append(tail);
                }
                _ => continue,
            }
            changed = true;
        }
        changed
    }

    fn append(&mut self, words: Vec<tinyasr::Word>) {
        for word in words {
            if !self.text.is_empty() && !word.join {
                self.text.push(' ');
            }
            self.text.push_str(&word.text);
        }
    }

    fn preview(&self) -> &str {
        let start = self
            .text
            .ceil_char_boundary(self.text.len().saturating_sub(1024));
        &self.text[start..]
    }
}

fn base(code: &str) -> &str {
    code.split(['-', '_']).next().unwrap_or(code)
}

fn select_language<'a>(languages: &[&'a str], codes: &[String], scores: &[f32]) -> Option<&'a str> {
    // Restriction folds unsupported languages into "other". A weak runner-up
    // can otherwise switch the decoder and lose the entire utterance.
    let scores = codes.iter().zip(scores);
    if scores
        .clone()
        .any(|(code, &score)| code == "other" && score >= 0.8)
    {
        return None;
    }
    scores
        .filter_map(|(code, &score)| {
            languages
                .iter()
                .find(|&&lang| lang == base(code))
                .map(|&lang| (lang, score))
        })
        .max_by(|a, b| a.1.total_cmp(&b.1))
        .map(|(lang, _)| lang)
}

#[derive(Default)]
struct VoiceActivity {
    quiet: usize,
    speaking: bool,
}

impl VoiceActivity {
    fn observe(&mut self, p: f32) -> bool {
        let voiced = p > 0.5 || (self.speaking && p > 0.35);
        if voiced {
            self.speaking = true;
            self.quiet = 0;
        } else {
            self.quiet += 1;
        }
        voiced
    }

    fn take_pause(&mut self, multilingual: bool) -> bool {
        // TinyASR retains audio until it commits words. Recycle a single-language
        // session after 10 s of silence, including silence before the first word.
        let paused = if multilingual {
            self.speaking && self.quiet >= 20
        } else {
            self.quiet >= 313
        };
        if paused {
            *self = Self::default();
        }
        paused
    }
}

struct Router {
    lid: Option<lid::Model>,
    vad: Vad,
    state: VadState,
    pending: Vec<f32>,
    voiced: Vec<f32>,
    activity: VoiceActivity,
}

impl Router {
    fn new(path: Option<String>, vad: &[u8]) -> Option<Self> {
        let lid = if let Some(path) = path {
            let mut model = lid::Model::from_bytes(&unpack(path)?).ok()?;
            model.set_threads(2);
            Some(model)
        } else {
            None
        };
        Some(Self {
            lid,
            vad: Vad::from_onnx(vad).ok()?,
            state: VadState::new(),
            pending: Vec::new(),
            voiced: Vec::new(),
            activity: VoiceActivity::default(),
        })
    }

    // Silero consumes 32 ms blocks. Keep short hesitations inside one utterance.
    fn pause(&mut self, audio: &[f32]) -> bool {
        self.pending.extend_from_slice(audio);
        while self.pending.len() >= 512 {
            let p = self.vad.chunk(&mut self.state, &self.pending[..512]);

            if self.activity.observe(p) && self.lid.is_some() && self.voiced.len() < 32000 {
                self.voiced.extend_from_slice(&self.pending[..512]);
            }
            self.pending.drain(..512);
        }
        self.activity.take_pause(self.lid.is_some())
    }

    fn detect<'a>(&self, languages: &[&'a str]) -> Option<&'a str> {
        // A click or a very short word should not cause a language switch.
        if self.voiced.len() < 8 * 512 {
            return None;
        }
        let lid = self.lid.as_ref()?;
        let probs = lid.predict_parallel(&self.voiced, lid::Mode::Fast);
        select_language(languages, lid.languages(), &lid.restrict(&probs, languages))
    }
}

fn read(
    env: &mut JNIEnv,
    source: &JObject,
    samples: &mut Vec<i16>,
    audio: &mut Vec<f32>,
) -> Option<()> {
    let frame = env
        .call_method(source, "get", "()Ljava/lang/Object;", &[])
        .ok()?
        .l()
        .ok()?;
    if frame.is_null() {
        return None;
    }
    let frame = env.auto_local(JShortArray::from(frame));
    samples.resize(env.get_array_length(&*frame).ok()? as usize, 0);
    env.get_short_array_region(&*frame, 0, samples).ok()?;
    audio.clear();
    audio.extend(samples.iter().map(|&s| f32::from(s) / 32768.0));
    Some(())
}

fn show(env: &mut JNIEnv, preview: &JObject, lang: &str, text: &str) -> Option<()> {
    let lang = env.auto_local(env.new_string(lang).ok()?);
    let text = env.auto_local(env.new_string(text).ok()?);
    env.call_method(
        preview,
        "accept",
        "(Ljava/lang/Object;Ljava/lang/Object;)V",
        &[(&*lang).into(), (&*text).into()],
    )
    .ok()?;
    Some(())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_transcribe(
    mut env: JNIEnv,
    _: JObject,
    packs: JString,
    detector: JString,
    identifier: JString,
    source: JObject,
    preview: JObject,
) -> jstring {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let packs: String = env.get_string(&packs).ok()?.into();
        let packs: BTreeMap<String, String> = serde_json::from_str(&packs).ok()?;
        let languages: Vec<_> = packs.keys().map(String::as_str).collect();
        let vad = unpack(env.get_string(&detector).ok()?.into())?;
        let lid_path = if languages.len() > 1 {
            Some(env.get_string(&identifier).ok()?.into())
        } else {
            None
        };
        let mut router = Router::new(lid_path, &vad)?;
        let mut transcript = Transcript::default();
        let mut samples = Vec::new();
        let mut audio = Vec::new();
        let mut prefix = Vec::new();
        let mut cache: Vec<(&str, Models)> = Vec::new();
        let mut lang = *languages.first()?;
        let mut finished = false;
        while !finished {
            prefix.clear();
            let mut paused = false;
            if router.lid.is_some() {
                router.voiced.clear();
                // Keep 250 ms before speech and classify once enough speech arrives.
                loop {
                    read(&mut env, &source, &mut samples, &mut audio)?;
                    finished = audio.is_empty();
                    if finished {
                        break;
                    }
                    paused = router.pause(&audio);
                    prefix.extend_from_slice(&audio);
                    if paused || prefix.len() >= 32000 {
                        break;
                    }
                    if !router.activity.speaking && prefix.len() > 4000 {
                        prefix.drain(..prefix.len() - 4000);
                    }
                }
                if !router.activity.speaking && !paused {
                    break;
                }
                lang = router.detect(&languages).unwrap_or(lang);
            }
            let path = packs.get(lang)?.as_str();
            // Keep a bilingual pair warm, evicting the least recently used pack.
            if let Some(index) = cache.iter().position(|(key, _)| *key == path) {
                let entry = cache.remove(index);
                cache.push(entry);
            } else {
                if cache.len() == 2 {
                    cache.remove(0);
                }
                let mut models = Models::load(Files {
                    asr: &unpack(path.to_owned())?,
                    vad: &vad,
                })
                .ok()?;
                models.set_threads(2);
                cache.push((path, models));
            }
            let models = &cache.last()?.1;
            transcript.session_start = transcript.committed;
            let codes: Vec<_> = models
                .langs()
                .into_iter()
                .filter(|code| base(code) == lang)
                .collect();
            if codes.is_empty() {
                return None;
            }
            let mut session = Session::new(models, &codes, Default::default());
            if !prefix.is_empty() {
                transcript.update(session.push(&prefix));
                show(&mut env, &preview, lang, transcript.preview())?;
            }
            while !paused && !finished {
                read(&mut env, &source, &mut samples, &mut audio)?;
                finished = audio.is_empty();
                if finished {
                    break;
                }
                paused = router.pause(&audio);
                if transcript.update(session.push(&audio)) {
                    show(&mut env, &preview, lang, transcript.preview())?;
                }
            }
            // Let the end-of-turn pass reconcile live words before closing the session.
            transcript.update(session.push(&vec![0.0; 32000]));
            transcript.update(session.finish());
            transcript.text.truncate(transcript.committed);
            if !finished {
                show(&mut env, &preview, lang, transcript.preview())?;
            }
        }
        Some(env.new_string(transcript.text).ok()?.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn word(text: &str) -> tinyasr::Word {
        tinyasr::Word {
            text: text.into(),
            start: 0.,
            end: 0.,
            join: text == "!",
        }
    }

    #[test]
    fn uncertain_speech_keeps_the_previous_language() {
        let codes = ["en".into(), "fr".into(), "other".into()];
        let choose = |scores: &[f32]| select_language(&["en", "fr"], &codes, scores);
        assert_eq!(choose(&[0.06, 0.09, 0.85]), None);
        assert_eq!(choose(&[0.02, 0.35, 0.63]), Some("fr"));
    }

    #[test]
    fn single_language_silence_recycles_sessions_even_without_speech() {
        let mut activity = VoiceActivity::default();
        let mut silence = |blocks| {
            (0..blocks)
                .filter(|_| {
                    activity.observe(0.0);
                    activity.take_pause(false)
                })
                .count()
        };
        assert_eq!(silence(312), 0);
        assert_eq!(silence(1), 1);
        assert_eq!(silence(313 * 3), 3);
    }

    #[test]
    fn only_multilingual_speech_splits_on_short_pauses() {
        for multilingual in [false, true] {
            let mut activity = VoiceActivity::default();
            for _ in 0..312 {
                activity.observe(0.0);
            }
            assert!(!activity.take_pause(multilingual));
            activity.observe(0.9);
            for _ in 0..20 {
                activity.observe(0.0);
            }
            assert_eq!(activity.take_pause(multilingual), multilingual);
        }
    }

    #[test]
    fn replacement_preserves_prior_language() {
        let mut transcript = Transcript::default();
        transcript.update(vec![Event::Commit(vec![word("Bonjour.")])]);
        transcript.session_start = transcript.committed;
        transcript.update(vec![
            Event::Commit(vec![word("Test")]),
            Event::Replace(vec![word("Tests.")]),
        ]);
        assert_eq!(transcript.text, "Bonjour. Tests.");
    }

    #[test]
    fn revisions_replace_only_unconfirmed_words() {
        let mut transcript = Transcript::default();
        transcript.update(vec![Event::Partial {
            open: vec![word("Run")],
            tail: vec![word("text")],
        }]);
        assert_eq!(transcript.text, "Run text");
        transcript.update(vec![
            Event::Commit(vec![word("Run")]),
            Event::Partial {
                open: vec![],
                tail: vec![word("tests")],
            },
        ]);
        assert_eq!(transcript.text, "Run tests");
        transcript.update(vec![Event::Commit(vec![word("tests"), word("!")])]);
        assert_eq!(transcript.text, "Run tests!");
    }
}
