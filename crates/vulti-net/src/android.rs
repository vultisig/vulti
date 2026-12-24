//! Android only: iroh reads the current network's name servers from the
//! system through Java, which needs the app's Java machine and its
//! application context. The app hands them over once, before the first
//! node starts (`com.vulti.engine.IrohJni.init`, after
//! `System.loadLibrary("vulti_net")`). Without it iroh asks public name
//! servers instead, which some networks block.
use std::sync::Once;

static ONCE: Once = Once::new();

/// `IrohJni.init(context)`: true once the context is kept.
///
/// # Safety
/// Called by the Java machine with its own arguments.
#[no_mangle]
pub unsafe extern "system" fn Java_com_vulti_engine_IrohJni_init(
    env: *mut jni_sys::JNIEnv,
    _class: jni_sys::jclass,
    context: jni_sys::jobject,
) -> jni_sys::jboolean {
    if env.is_null() || context.is_null() {
        return 0;
    }
    let (Some(get_vm), Some(new_global)) = ((**env).GetJavaVM, (**env).NewGlobalRef) else {
        return 0;
    };
    let mut vm: *mut jni_sys::JavaVM = std::ptr::null_mut();
    if get_vm(env, &mut vm) != 0 || vm.is_null() {
        return 0;
    }
    // Kept for the life of the process, as the context itself is.
    let global = new_global(env, context);
    if global.is_null() {
        return 0;
    }
    ONCE.call_once(|| ndk_context::initialize_android_context(vm.cast(), global.cast()));
    1
}
