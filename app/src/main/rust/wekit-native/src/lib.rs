//! JNI entry points

#![allow(clippy::not_unsafe_ptr_arg_deref, clippy::missing_safety_doc)]


mod audio_utils;
mod crash_handler;
mod crash_triggerer;
mod logging;
mod native_hook;
mod telegram_sticker;
mod utils;

use std::ffi::CString;

use crash_handler::{install_crash_handler, uninstall_crash_handler};
use crash_triggerer::trigger_test_crash;

use jni::{
    sys::{
        JNI_FALSE, JNI_TRUE, JNI_VERSION_1_6, JNIEnv as RawJNIEnv, JavaVM, jboolean, jint, jlong,
        jobject, jstring,
    },
};
use libc::c_void;

use crate::utils::with_jstring;

fn native_error_string(env: *mut RawJNIEnv, result: Result<(), String>) -> jstring {
    match result {
        Ok(()) => std::ptr::null_mut(),
        Err(message) => unsafe {
            let fns = *env;
            let c_str = CString::new(message)
                .unwrap_or_else(|_| CString::new("native conversion failed").unwrap());
            ((*fns).v1_6.NewStringUTF)(env, c_str.as_ptr())
        },
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// JNI exports
// ─────────────────────────────────────────────────────────────────────────────

/// Install the native crash handler.
///
/// Registered from `JNI_OnLoad`; no `Java_*` export, so `dlsym` cannot use the
/// module package name as a fingerprint.
///
/// Java signature: `(Ljava/lang/String;)Z`
pub extern "C" fn crash_install_native(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    crash_log_dir: jstring,
) -> jboolean {
    with_jstring(env, crash_log_dir, |dir| {
        if install_crash_handler(dir) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

/// Uninstall the native crash handler.
///
/// Java signature: `()V`
pub extern "C" fn crash_uninstall_native(
    _env: *mut RawJNIEnv,
    _thiz: jobject,
) {
    uninstall_crash_handler();
}

/// Trigger a deliberate test crash.
///
/// Java signature: `(I)V`
pub extern "C" fn crash_trigger_test_native(
    _env: *mut RawJNIEnv,
    _thiz: jobject,
    crash_type: jint,
) {
    trigger_test_crash(crash_type);
}

/// Convert a Markdown string to HTML.
///
/// Java signature: `(Ljava/lang/String;)Ljava/lang/String;`
pub unsafe extern "C" fn markdown_convert_to_html_native(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    markdown_string: jstring,
) -> jstring {
    let result = with_jstring(env, markdown_string, |md_text| {
        markdown::to_html_with_options(md_text, &markdown::Options::gfm())
    });

    match result {
        Ok(html) => unsafe {
            let fns = *env;
            let c_str = CString::new(html).unwrap_or_default();
            ((*fns).v1_6.NewStringUTF)(env, c_str.as_ptr())
        },
        Err(_) => std::ptr::null_mut(),
    }
}

pub extern "C" fn audio_any_to_silk(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    any_path: jstring,
    silk_path: jstring,
) -> jboolean {
    logi!("converting any to silk...");
    with_jstring(env, any_path, |any| {
        with_jstring(env, silk_path, |silk| {
            logi!("converting {} to {}", any, silk);
            match audio_utils::any_to_silk(any, silk) {
                Ok(_) => {
                    logi!("any_to_silk succeeded");
                    JNI_TRUE
                }
                Err(err) => {
                    logi!("any_to_silk failed: {:?}", err);
                    JNI_FALSE
                }
            }
        })
    })
}

pub extern "C" fn audio_silk_to_pcm(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    silk_path: jstring,
    pcm_path: jstring,
) -> jboolean {
    logi!("converting silk to pcm...");
    with_jstring(env, silk_path, |silk| {
        with_jstring(env, pcm_path, |pcm| {
            logi!("converting {} to {}", silk, pcm);
            match audio_utils::silk_to_pcm(silk, pcm, 24000) {
                Ok(_) => {
                    logi!("silk_to_pcm succeeded");
                    JNI_TRUE
                }
                Err(err) => {
                    logi!("silk_to_pcm failed: {:?}", err);
                    JNI_FALSE
                }
            }
        })
    })
}

pub extern "C" fn audio_pcm_to_mp3(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    pcm_path: jstring,
    mp3_path: jstring,
) -> jboolean {
    logi!("converting pcm to mp3...");
    with_jstring(env, pcm_path, |pcm| {
        with_jstring(env, mp3_path, |mp3| {
            logi!("converting {} to {}", pcm, mp3);
            if audio_utils::pcm_to_mp3(pcm, mp3, 24000, 128) {
                logi!("pcm_to_mp3 succeeded");
                JNI_TRUE
            } else {
                logi!("pcm_to_mp3 failed");
                JNI_FALSE
            }
        })
    })
}

pub extern "C" fn audio_get_duration_ms(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    path: jstring,
) -> jlong {
    logi!("reading audio duration...");
    with_jstring(env, path, |p| match audio_utils::get_audio_duration_ms(p) {
        Ok(val) => {
            logi!("get_audio_duration_ms succeeded: {val}");
            val
        }
        Err(err) => {
            loge!("get_audio_duration_ms failed: {:?}", err);
            0
        }
    })
}

pub extern "C" fn sticker_tgs_to_gif(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    input_path: jstring,
    output_path: jstring,
) -> jstring {
    let result = with_jstring(env, input_path, |input| {
        with_jstring(env, output_path, |output| {
            telegram_sticker::tgs_to_gif(input, output)
        })
    });
    native_error_string(env, result)
}

pub extern "C" fn sticker_webm_to_gif(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    input_path: jstring,
    output_path: jstring,
    remove_rounded_canvas_mask: jboolean,
) -> jstring {
    let result = with_jstring(env, input_path, |input| {
        with_jstring(env, output_path, |output| {
            telegram_sticker::webm_to_gif(input, output, remove_rounded_canvas_mask != JNI_FALSE)
        })
    });
    native_error_string(env, result)
}

/// 立即安装 native 反检测钩子，不必等下次启动微信。
///
/// Java 签名: `NativeAntiDetection.nativeEnable(Ljava/lang/String;)Z`
/// 入参是换行分隔的隐藏 token 列表（模块包名、APK 路径、数据目录…）。
pub extern "C" fn anti_detection_enable(
    env: *mut RawJNIEnv,
    _thiz: jobject,
    tokens: jstring,
) -> jboolean {
    with_jstring(env, tokens, |payload| {
        let list: Vec<Vec<u8>> = payload
            .split('\n')
            .map(|line| line.trim_end_matches('\r').as_bytes().to_vec())
            .filter(|token| !token.is_empty())
            .collect();
        if crate::native_hook::enable_from_java(list) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

/// 运行期关闭 native 反检测（不卸载 trampoline，只关总开关，效果等同未安装）。
pub extern "C" fn anti_detection_disable(
    _env: *mut RawJNIEnv,
    _thiz: jobject,
) -> jboolean {
    crate::native_hook::disable_from_java();
    JNI_TRUE
}

/// Required JNI library entry point.
///
/// Registers the crash-handler natives instead of exporting
/// `Java_com_AARCNoa_zhiyou_*` symbols, so `libwechatnormsg.so` cannot find the
/// module by `dlsym`-ing its JNI name. Returns the JNI version we target even if
/// registration fails: the rest of the library (audio/markdown/hooks) must keep
/// loading.
#[unsafe(no_mangle)]
pub extern "C" fn JNI_OnLoad(vm: *mut JavaVM, _reserved: *mut c_void) -> jint {
    unsafe {
        let jvm = jni::JavaVM::from_raw(vm);
        let result = jvm.attach_current_thread(|env| -> jni::errors::Result<()> {
            let mut failed = 0u32;

            macro_rules! register_class {
                ($class:literal, [$($name:literal, $sig:literal, $fun:path),* $(,)?]) => {{
                    match env.find_class(jni::jni_str!($class)) {
                        Ok(class) => {
                            let methods = [
                                $(jni::NativeMethod::from_raw_parts(
                                    jni::jni_str!($name),
                                    jni::jni_str!($sig),
                                    $fun as *mut c_void,
                                )),*
                            ];
                            match env.register_native_methods(class, &methods) {
                                Ok(()) => crate::logi!("jni: {} registered", $class),
                                Err(err) => {
                                    crate::logw!("jni: {} registration failed: {:?}", $class, err);
                                    failed += 1;
                                }
                            }
                        }
                        Err(err) => {
                            crate::logw!("jni: {} class not found: {:?}", $class, err);
                            failed += 1;
                        }
                    }
                }};
            }

            register_class!(
                "com/AARCNoa/zhiyou/utils/crash/NativeCrashHandler",
                [
                    "installNative", "(Ljava/lang/String;)Z", crash_install_native,
                    "uninstallNative", "()V", crash_uninstall_native,
                    "triggerTestCrashNative", "(I)V", crash_trigger_test_native,
                ]
            );
            register_class!(
                "com/AARCNoa/zhiyou/utils/AudioUtils",
                [
                    "anyToSilk", "(Ljava/lang/String;Ljava/lang/String;)Z", audio_any_to_silk,
                    "silkToPcm", "(Ljava/lang/String;Ljava/lang/String;)Z", audio_silk_to_pcm,
                    "pcmToMp3", "(Ljava/lang/String;Ljava/lang/String;)Z", audio_pcm_to_mp3,
                    "getDurationMs", "(Ljava/lang/String;)J", audio_get_duration_ms,
                ]
            );
            register_class!(
                "com/AARCNoa/zhiyou/utils/TelegramStickerConverter",
                [
                    "tgsToGifNative", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    sticker_tgs_to_gif,
                    "webmToGifNative", "(Ljava/lang/String;Ljava/lang/String;Z)Ljava/lang/String;",
                    sticker_webm_to_gif,
                ]
            );
            register_class!(
                "com/AARCNoa/zhiyou/features/items/chat/MarkdownRendering",
                [
                    "convertMarkdownToHtmlNative", "(Ljava/lang/String;)Ljava/lang/String;",
                    markdown_convert_to_html_native,
                ]
            );
            register_class!(
                "com/AARCNoa/zhiyou/features/items/system/NativeAntiDetection",
                [
                    "nativeEnable", "(Ljava/lang/String;)Z", anti_detection_enable,
                    "nativeDisable", "()V", anti_detection_disable,
                ]
            );

            if failed > 0 {
                crate::logw!("jni: {} class(es) failed to register", failed);
            }
            Ok(())
        });
        if let Err(err) = result {
            crate::logw!("jni: register natives failed: {err:?}");
        }
    }
    JNI_VERSION_1_6
}
