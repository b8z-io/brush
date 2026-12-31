use jni::objects::{Global, JClass, JStaticMethodID};
use jni::signature::{Primitive, ReturnType};
use jni::sys::jint;
use jni::{EnvUnowned, JavaVM, jni_sig, jni_str};
use lazy_static::lazy_static;
use std::os::fd::FromRawFd;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::RwLock;
use tokio::fs::File;
use tokio::sync::mpsc::Sender;

// Written for jni 0.22 (attach_current_thread takes a closure; Global<T> refs).

lazy_static! {
    static ref SAVE_DIR: RwLock<Option<PathBuf>> = RwLock::new(None);
    static ref VM: RwLock<Option<Arc<JavaVM>>> = RwLock::new(None);
    static ref CHANNEL: RwLock<Option<Sender<Option<File>>>> = RwLock::new(None);
    static ref START_FILE_PICKER: RwLock<Option<JStaticMethodID>> = RwLock::new(None);
    static ref FILE_PICKER_CLASS: RwLock<Option<Global<JClass<'static>>>> = RwLock::new(None);
}

fn jni_error(e: jni::errors::Error) -> std::io::Error {
    std::io::Error::other(format!("JNI error: {e:?}"))
}

/// Where [`save_file`] puts files.
pub fn set_save_dir(dir: PathBuf) {
    *SAVE_DIR.write().unwrap() = Some(dir);
}

pub(crate) async fn save_file(default_name: &str, data: &[u8]) -> std::io::Result<()> {
    let dir = SAVE_DIR
        .read()
        .unwrap()
        .clone()
        .ok_or_else(|| std::io::Error::other("There is nowhere to save files"))?;
    tokio::fs::create_dir_all(&dir).await?;
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |t| t.as_secs());
    let (stem, extension) = default_name
        .rsplit_once('.')
        .unwrap_or((default_name, "bin"));
    // Under another name until it is whole, so a listing never shows half a file.
    let part = dir.join(format!("{stem}_{now}.part"));
    tokio::fs::write(&part, data).await?;
    tokio::fs::rename(&part, dir.join(format!("{stem}_{now}.{extension}"))).await
}

/// Must be called from `JNI_OnLoad`: `FindClass` only sees the app's classes from a
/// thread with the app class loader, so the class and method are cached here.
#[allow(unused)]
pub fn jni_initialize(vm: Arc<JavaVM>) {
    vm.attach_current_thread(|env| -> jni::errors::Result<()> {
        let class = env.find_class(jni_str!("com/splats/app/FilePicker"))?;
        let method =
            env.get_static_method_id(&class, jni_str!("startFilePicker"), jni_sig!("()V"))?;
        let class = env.new_global_ref(class)?;
        *FILE_PICKER_CLASS
            .write()
            .expect("Failed to write JNI data.") = Some(class);
        *START_FILE_PICKER
            .write()
            .expect("Failed to write JNI data.") = Some(method);
        Ok(())
    })
    .expect("Failed to look up com.splats.app.FilePicker");
    *VM.write().unwrap() = Some(vm);
}

#[allow(unused)]
pub(crate) async fn pick_file() -> std::io::Result<File> {
    let (sender, mut receiver) = tokio::sync::mpsc::channel(1);
    {
        let channel = CHANNEL.write();
        if let Ok(mut channel) = channel {
            *channel = Some(sender);
        } else {
            return Err(std::io::Error::new(
                std::io::ErrorKind::Other,
                "Failed to initialize file picker channel",
            ));
        }
    }

    // Call method. Be sure this is scoped so we drop all guards before waiting.
    {
        let java_vm = VM
            .read()
            .unwrap()
            .clone()
            .expect("Failed to initialize Java VM");

        java_vm
            .attach_current_thread(|env| -> jni::errors::Result<()> {
                let class = FILE_PICKER_CLASS
                    .read()
                    .expect("Failed to initialize FilePicker class");
                let method = START_FILE_PICKER
                    .read()
                    .expect("Failed to initialize FilePicker method");

                // SAFETY: This is safe as long as we cached the method in the right way, and
                // this matches the Java side. Not much more we can do here.
                unsafe {
                    env.call_static_method_unchecked(
                        class.as_ref().expect("Failed to get class reference"),
                        method.as_ref().expect("Failed to get method reference"),
                        ReturnType::Primitive(Primitive::Void),
                        &[],
                    )
                }?;
                Ok(())
            })
            .map_err(jni_error)?;
    }
    let file = receiver.recv().await.ok_or_else(|| {
        std::io::Error::new(
            std::io::ErrorKind::Other,
            "Failed to receive file picker result",
        )
    });

    match file {
        Ok(Some(file)) => Ok(file),
        Ok(None) => Err(std::io::Error::new(
            std::io::ErrorKind::NotFound,
            "No file selected",
        )),
        Err(e) => Err(e),
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_splats_app_FilePicker_onFilePickerResult<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
) {
    let file = if fd < 0 {
        None
    } else {
        // Convert the raw file descriptor into a Rust File
        // SAFETY: Pray that JNI gets us a valid file. It will be open
        // when passed to us.
        Some(unsafe { tokio::fs::File::from_raw_fd(fd) })
    };

    // Channel can be gone before the callback if other parts of pick_file fail.
    if let Ok(ch) = CHANNEL.read() {
        if let Some(ch) = ch.as_ref() {
            ch.try_send(file)
                .expect("Failed to send file picking result");
        }
    }
}
