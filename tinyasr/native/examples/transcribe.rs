//! Checks the bridge without a phone: `transcribe <model.tzf> <silero_vad.onnx> <lang> <16 kHz mono f32le file>...`
use std::time::Instant;
use tinyasr_jni::{Live, Recording, load};

fn main() {
    let a: Vec<String> = std::env::args().skip(1).collect();
    let t = Instant::now();
    let models = Box::leak(Box::new(load(&a[0], &a[1], None).unwrap()));
    println!("load {:.2}s", t.elapsed().as_secs_f32());
    for f in &a[3..] {
        let pcm: Vec<f32> = std::fs::read(f).unwrap().chunks_exact(4).map(|b| f32::from_le_bytes(b.try_into().unwrap())).collect();
        let secs = pcm.len() as f32 / 16000.0;
        let t = Instant::now();
        let mut r = Recording::new(models, &a[2]).unwrap();
        let mut text = String::new();
        pcm.chunks(16000).for_each(|c| text += &r.push(Some(c)));
        text += &r.push(None);
        println!("{f} {secs:.1}s\n  file {:.2}s: {text}", t.elapsed().as_secs_f32());
        let t = Instant::now();
        let mut l = Live::new(models, &a[2]).unwrap();
        let mut text = String::new();
        pcm.chunks(1600).for_each(|c| text += &l.push(c).0);
        text += &l.finish();
        println!("  live {:.2}s: {text}", t.elapsed().as_secs_f32());
    }
}
