//! JNI bridge for `dev.tinyvoice.asr.TinyAsr`. Text comes out ready to append: a piece starts with a space when it must
//! be separated from the piece before it.

use std::any::Any;
use std::panic::{AssertUnwindSafe, catch_unwind};

use jni::JNIEnv;
use jni::objects::{JClass, JFloatArray, JObject, JObjectArray, JString};
use jni::sys::{jfloat, jint, jlong, jobjectArray, jstring};
use tinyasr::{DEFAULT_BEAM, Event, Models, Options, Session, Transcription, Word};

/// Appends `words` to `out`, spaced; `first`: nothing was written before them.
fn append(out: &mut String, words: &[Word], first: &mut bool) {
    for w in words {
        if !*first && !w.join {
            out.push(' ');
        }
        out.push_str(&w.text);
        // a line break comes as a word of its own: nothing separates it from the next one
        *first = w.text.ends_with('\n');
    }
}

pub struct Live {
    session: Session<'static>,
    first: bool,
    partial: String,
}

impl Live {
    pub fn new(models: &'static Models, lang: &str) -> Result<Live, String> {
        // the end-of-turn pass and the re-decodes are spaced to fit slow phones
        let opt = Options { low_cpu: true, ..Options::default() };
        Ok(Live { session: Session::new(models, lang, opt)?, first: true, partial: String::new() })
    }

    /// Final text to append, and the text that is not final yet.
    fn update(&mut self, events: Vec<Event>) -> (String, &str) {
        let mut committed = String::new();
        for e in events {
            match e {
                Event::Commit(w) => {
                    append(&mut committed, &w, &mut self.first);
                    self.partial.clear();
                }
                Event::Partial { open, tail } => {
                    self.partial.clear();
                    let mut first = self.first;
                    append(&mut self.partial, &open, &mut first);
                    append(&mut self.partial, &tail, &mut first);
                }
                // only sent with a paragraph model, which live sessions are not given
                Event::Replace(_) | Event::Eou { .. } => {}
            }
        }
        (committed, &self.partial)
    }

    pub fn push(&mut self, pcm: &[f32]) -> (String, &str) {
        let events = self.session.push(pcm);
        self.update(events)
    }

    pub fn finish(&mut self) -> String {
        let events = self.session.finish();
        self.update(events).0
    }
}

pub struct Recording {
    t: Transcription<'static>,
    first: bool,
}

impl Recording {
    pub fn new(models: &'static Models, lang: &str) -> Result<Recording, String> {
        Ok(Recording { t: Transcription::new(models, lang, DEFAULT_BEAM)?, first: true })
    }

    /// Feeds audio (none: the end) and returns the text decoded meanwhile.
    pub fn push(&mut self, pcm: Option<&[f32]>) -> String {
        match pcm {
            Some(pcm) => self.t.push(pcm),
            None => self.t.finish(),
        }
        let mut out = String::new();
        for words in self.t.by_ref() {
            append(&mut out, &words, &mut self.first);
        }
        out
    }
}

/// Pins the calling thread to the fastest cores and returns how many of them to use (tinyasr.h: mixing big and little
/// cores is slower than the big ones alone). The library's threads inherit the pinning.
fn pin_to_big_cores() -> usize {
    let caps: Vec<u32> = (0..libc::CPU_SETSIZE as usize)
        .map_while(|i| std::fs::read_to_string(format!("/sys/devices/system/cpu/cpu{i}/cpu_capacity")).ok())
        .map(|s| s.trim().parse().unwrap_or(0))
        .collect();
    let max = caps.iter().copied().max().unwrap_or(0);
    let big: Vec<usize> = (0..caps.len()).filter(|&i| max > 0 && caps[i] * 10 >= max * 9).collect();
    if big.is_empty() {
        return 1;
    }
    // SAFETY: cpu_set_t is plain data and every index is below CPU_SETSIZE.
    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        big.iter().for_each(|&i| libc::CPU_SET(i, &mut set));
        libc::sched_setaffinity(0, size_of::<libc::cpu_set_t>(), &set);
    }
    big.len().min(4)
}

pub fn load(asr: &str, vad: &str, para: Option<&str>) -> Result<Models, String> {
    let mut m = Models::load_file(asr, vad)?;
    m.set_para_file(para.map(std::path::Path::new))?;
    m.set_threads(pin_to_big_cores());
    Ok(m)
}

/// Runs `body`; an error or a panic becomes a Java RuntimeException.
fn guard<T>(env: &mut JNIEnv, default: T, body: impl FnOnce(&mut JNIEnv) -> Result<T, String>) -> T {
    let error = match catch_unwind(AssertUnwindSafe(|| body(env))) {
        Ok(Ok(v)) => return v,
        Ok(Err(e)) => e,
        Err(p) => panic_text(&*p),
    };
    // a Java exception that is already pending is the real cause
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/RuntimeException", error);
    }
    default
}

fn panic_text(p: &(dyn Any + Send)) -> String {
    let s = p.downcast_ref::<String>().map(String::as_str).or(p.downcast_ref::<&str>().copied());
    format!("tinyasr: {}", s.unwrap_or("panic"))
}

fn err(e: impl std::fmt::Display) -> String {
    e.to_string()
}

fn string(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    Ok(env.get_string(s).map_err(err)?.into())
}

fn samples(env: &mut JNIEnv, pcm: &JFloatArray, n: jint) -> Result<Vec<f32>, String> {
    let mut v = vec![0.0; n.max(0) as usize];
    env.get_float_array_region(pcm, 0, &mut v).map_err(err)?;
    Ok(v)
}

fn handle<T>(v: T) -> jlong {
    Box::into_raw(Box::new(v)) as jlong
}

/// # Safety: `h` came from `handle::<T>`, was not freed, and only one thread uses it.
unsafe fn get<'a, T>(h: jlong) -> Result<&'a mut T, String> {
    unsafe { (h as *mut T).as_mut() }.ok_or_else(|| "tinyasr: closed".into())
}

/// # Safety: as for [`get`]; `h` is not used again.
unsafe fn free<T>(h: jlong) {
    if h != 0 {
        drop(unsafe { Box::from_raw(h as *mut T) });
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_load(
    mut env: JNIEnv, _: JClass, asr: JString, vad: JString, para: JString,
) -> jlong {
    guard(&mut env, 0, |env| {
        let (asr, vad) = (string(env, &asr)?, string(env, &vad)?);
        let para = if para.is_null() { None } else { Some(string(env, &para)?) };
        load(&asr, &vad, para.as_deref()).map(handle)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_free(mut env: JNIEnv, _: JClass, models: jlong) {
    guard(&mut env, (), |_| Ok(unsafe { free::<Models>(models) }))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_liveNew(mut env: JNIEnv, _: JClass, models: jlong, lang: JString) -> jlong {
    guard(&mut env, 0, |env| {
        let lang = string(env, &lang)?;
        Live::new(unsafe { get::<Models>(models)? }, &lang).map(handle)
    })
}

/// Returns {final text to append, text that is not final yet}.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_livePush(
    mut env: JNIEnv, _: JClass, live: jlong, pcm: JFloatArray, n: jint,
) -> jobjectArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let pcm = samples(env, &pcm, n)?;
        let (committed, partial) = unsafe { get::<Live>(live)? }.push(&pcm);
        let out: JObjectArray = env.new_object_array(2, "java/lang/String", JObject::null()).map_err(err)?;
        for (i, s) in [committed.as_str(), partial].into_iter().enumerate() {
            let s = env.new_string(s).map_err(err)?;
            env.set_object_array_element(&out, i as i32, s).map_err(err)?;
        }
        Ok(out.into_raw())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_liveFinish(mut env: JNIEnv, _: JClass, live: jlong) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let text = unsafe { get::<Live>(live)? }.finish();
        Ok(env.new_string(text).map_err(err)?.into_raw())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_liveFree(mut env: JNIEnv, _: JClass, live: jlong) {
    guard(&mut env, (), |_| Ok(unsafe { free::<Live>(live) }))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_recordingNew(mut env: JNIEnv, _: JClass, models: jlong, lang: JString) -> jlong {
    guard(&mut env, 0, |env| {
        let lang = string(env, &lang)?;
        Recording::new(unsafe { get::<Models>(models)? }, &lang).map(handle)
    })
}

/// `pcm` null: the end of the recording.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_recordingPush(
    mut env: JNIEnv, _: JClass, recording: jlong, pcm: JFloatArray, n: jint,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let pcm = if pcm.is_null() { None } else { Some(samples(env, &pcm, n)?) };
        let text = unsafe { get::<Recording>(recording)? }.push(pcm.as_deref());
        Ok(env.new_string(text).map_err(err)?.into_raw())
    })
}

/// Seconds of the recording decoded so far.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_recordingPosition(mut env: JNIEnv, _: JClass, recording: jlong) -> jfloat {
    guard(&mut env, 0.0, |_| Ok(unsafe { get::<Recording>(recording)? }.t.position()))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_tinyvoice_asr_TinyAsr_recordingFree(mut env: JNIEnv, _: JClass, recording: jlong) {
    guard(&mut env, (), |_| Ok(unsafe { free::<Recording>(recording) }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn w(text: &str, join: bool) -> Word {
        Word { text: text.into(), start: 0.0, end: 0.0, join }
    }

    #[test]
    fn pieces_are_spaced_across_calls() {
        let (mut out, mut first) = (String::new(), true);
        append(&mut out, &[w("Ciao,", false), w("mondo.", false)], &mut first);
        append(&mut out, &[w("Poi", false), w("\n\n", true), w("Basta.", false)], &mut first);
        append(&mut out, &[w("好", false), w("的", true)], &mut first);
        assert_eq!(out, "Ciao, mondo. Poi\n\nBasta. 好的");
    }
}
