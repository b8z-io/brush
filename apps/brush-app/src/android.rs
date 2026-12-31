use std::os::raw::c_void;
use std::sync::Arc;

use winit::platform::android::activity::AndroidApp;

use crate::ui::app::App;

/// Name of the hand-off file in the app's files dir (`Context.getFilesDir()`).
///
/// A launcher activity (Splat Studio's library or recorder) can write Brush CLI
/// arguments to it, one per line, before starting this activity, e.g.
///
/// ```text
/// /storage/emulated/0/Android/data/<pkg>/files/captures/capture_20261220_060436
/// --total-train-iters
/// 3000
/// --export-path
/// /storage/emulated/0/Android/data/<pkg>/files/splats/capture_20261220_060436
/// ```
///
/// The file is read once at startup and then removed, so the same arguments that
/// work for `brush <path> ...` on desktop work on Android. One argument per line
/// keeps paths with spaces intact.
const LAUNCH_ARGS_FILE: &str = "brush_args.txt";

fn take_launch_args(app: &AndroidApp) -> Option<brush_cli::Cli> {
    use clap::Parser;

    let path = app.internal_data_path()?.join(LAUNCH_ARGS_FILE);
    let text = std::fs::read_to_string(&path).ok()?;
    let _ = std::fs::remove_file(&path);

    let args =
        std::iter::once("brush").chain(text.lines().map(str::trim).filter(|line| !line.is_empty()));
    match brush_cli::Cli::try_parse_from(args) {
        Ok(cli) => {
            log::info!(
                "Launch args from {LAUNCH_ARGS_FILE}: source {:?}",
                cli.source
            );
            Some(cli)
        }
        Err(err) => {
            log::error!("Ignoring {LAUNCH_ARGS_FILE}: {err}");
            None
        }
    }
}

/// Where the last panic or stall is kept, for the launcher to show. A phone has no console.
const PANIC_FILE: &str = "brush_panic.txt";

fn keep_panics(app: &AndroidApp) {
    let Some(path) = app.internal_data_path().map(|dir| dir.join(PANIC_FILE)) else {
        return;
    };
    crate::ui::watch::start(path);
    let before = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let trace = std::backtrace::Backtrace::force_capture();
        log::error!("{info}");
        crate::ui::watch::failed(&info.to_string(), &trace.to_string());
        before(info);
    }));
}

#[allow(non_snake_case)]
#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: *mut jni::sys::JavaVM, _: *mut c_void) -> jni::sys::jint {
    // SAFETY: the JVM passes a valid JavaVM pointer to JNI_OnLoad.
    let vm_ref = Arc::new(unsafe { jni::JavaVM::from_raw(vm) });
    rrfd::android::jni_initialize(vm_ref);
    jni::sys::JNI_VERSION_1_6
}

#[unsafe(no_mangle)]
fn android_main(app: AndroidApp) {
    keep_panics(&app);
    // Splat Studio lists what is in here.
    if let Some(dir) = app.external_data_path() {
        rrfd::android::set_save_dir(dir.join("imported"));
    }
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(async {
            android_logger::init_once(
                android_logger::Config::default().with_max_level(log::LevelFilter::Info),
            );

            let init_process =
                take_launch_args(&app).and_then(|cli| brush_cli::build_process(&cli));

            brush_process::burn_init_setup().await;

            eframe::run_native(
                "Brush",
                eframe::NativeOptions {
                    // Build app display.
                    viewport: egui::ViewportBuilder::default(),
                    android_app: Some(app),
                    ..Default::default()
                },
                Box::new(move |cc| Ok(Box::new(App::new(cc, init_process)))),
            )
            .unwrap();
        });
}
