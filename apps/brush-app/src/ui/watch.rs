//! Notices training that has stopped while the app stays open: an error on a background
//! thread, or no step for a while. Says so on screen and leaves a note for the launcher.

use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use brush_process::message::{ProcessMessage, TrainMessage};

/// Counted in ticks rather than by the clock: Android can freeze the whole process while
/// it is out of sight, and then this thread does not tick either.
const TICK: Duration = Duration::from_secs(5);
const STALLED_AFTER: u32 = 24;

struct Watch {
    file: Option<PathBuf>,
    ctx: Option<egui::Context>,
    /// Steps are expected: training has begun, and is neither paused nor over.
    expecting: bool,
    ticks: u32,
    stalled: bool,
    failed: bool,
    iter: u32,
    splats: u32,
    news: Option<News>,
}

pub enum News {
    Failed(String),
    Stalled(String),
}

static WATCH: Mutex<Watch> = Mutex::new(Watch {
    file: None,
    ctx: None,
    expecting: false,
    ticks: 0,
    stalled: false,
    failed: false,
    iter: 0,
    splats: 0,
    news: None,
});

fn watch() -> MutexGuard<'static, Watch> {
    WATCH.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Starts watching; `file` is where the note goes.
pub fn start(file: PathBuf) {
    watch().file = Some(file);
    let spawned = std::thread::Builder::new()
        .name("watch".to_owned())
        .spawn(|| {
            loop {
                std::thread::sleep(TICK);
                tick();
            }
        });
    if let Err(error) = spawned {
        log::error!("Cannot watch training: {error}");
    }
}

fn tick() {
    let mut watch = watch();
    if !watch.expecting || watch.stalled {
        return;
    }
    watch.ticks += 1;
    if watch.ticks < STALLED_AFTER {
        return;
    }
    watch.stalled = true;
    let text = format!(
        "No training step for {} s, after step {} with {} splats",
        TICK.as_secs() * u64::from(STALLED_AFTER),
        watch.iter,
        watch.splats
    );
    let memory = memory();
    log::error!("{text}\n{memory}");
    if let Some(file) = &watch.file {
        let _ = std::fs::write(file, format!("{text}\n{memory}\n"));
    }
    watch.news = Some(News::Stalled(text));
    let ctx = watch.ctx.clone();
    drop(watch);
    if let Some(ctx) = ctx {
        ctx.request_repaint();
    }
}

/// From /proc, as asking the GPU would wait behind whatever is stuck.
fn memory() -> String {
    let lines = |path: &str, keys: &[&str]| {
        std::fs::read_to_string(path)
            .unwrap_or_default()
            .lines()
            .filter(|line| keys.iter().any(|key| line.starts_with(key)))
            .map(|line| line.split_whitespace().collect::<Vec<_>>().join(" "))
            .collect::<Vec<_>>()
            .join(", ")
    };
    format!(
        "{}; phone: {}",
        lines("/proc/self/status", &["VmRSS", "VmSwap", "Threads"]),
        lines("/proc/meminfo", &["MemTotal", "MemAvailable"])
    )
}

/// A new source is being opened.
pub fn connect(ctx: egui::Context) {
    let mut watch = watch();
    watch.ctx = Some(ctx);
    watch.expecting = false;
    watch.stalled = false;
    watch.news = None;
}

pub fn message(message: &anyhow::Result<ProcessMessage>) {
    let mut watch = watch();
    match message {
        Ok(ProcessMessage::SplatsUpdated { num_splats, .. }) => watch.splats = *num_splats,
        Ok(ProcessMessage::TrainMessage(TrainMessage::TrainStep { iter, .. })) => {
            watch.iter = *iter;
            watch.ticks = 0;
            watch.expecting = !watch.failed;
            if std::mem::take(&mut watch.stalled) {
                // Only slow after all, so there is nothing to report.
                watch.news = None;
                if let Some(file) = &watch.file {
                    let _ = std::fs::remove_file(file);
                }
            }
        }
        Ok(ProcessMessage::TrainMessage(TrainMessage::DoneTraining)) | Err(_) => {
            watch.expecting = false;
        }
        _ => {}
    }
}

pub fn paused(paused: bool) {
    let mut watch = watch();
    watch.expecting = !paused;
    watch.ticks = 0;
}

/// Something panicked. The first panic is the cause; others often follow from it.
pub fn failed(info: &str, trace: &str) {
    let mut watch = watch();
    watch.expecting = false;
    if let Some(file) = &watch.file {
        let before = if watch.failed {
            std::fs::read_to_string(file).unwrap_or_default()
        } else {
            String::new()
        };
        let place = format!("step {}, {} splats", watch.iter, watch.splats);
        let _ = std::fs::write(
            file,
            format!("{before}{info}\n{place}; {}\n{trace}\n", memory()),
        );
    }
    if !watch.failed {
        watch.failed = true;
        watch.news = Some(News::Failed(info.to_owned()));
    }
    let ctx = watch.ctx.clone();
    drop(watch);
    if let Some(ctx) = ctx {
        ctx.request_repaint();
    }
}

/// What to show, once.
pub fn news() -> Option<News> {
    watch().news.take()
}
