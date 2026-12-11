//! The same calls for C (include/vulti_net.h), as the Apple apps link
//! them. Every call blocks its thread; a panic inside one is caught and
//! comes back as that call's failure.
//!
//! A node, a connection and a cancel are pointers the caller frees with
//! the matching `_free`, once no other thread is inside a call on them: a
//! `_close` (which any thread may call) ends the calls that are waiting.
//! A node is freed after every connection it made. Strings returned are
//! freed with `vn_string_free`.

use std::{
    cell::RefCell,
    ffi::{c_char, CStr, CString},
    panic::{catch_unwind, AssertUnwindSafe},
    ptr, slice,
    time::Duration,
};

use crate::{Cancel, Conn, Kind, Node, Options, TIMED_OUT};

fn ms(n: u32) -> Duration {
    Duration::from_millis(n as u64)
}

fn kind(n: u8) -> Kind {
    if n == 0 {
        Kind::Qr
    } else {
        Kind::Sync
    }
}

fn guard<T>(fallback: T, body: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(body)).unwrap_or(fallback)
}

thread_local! {
    /// Why the last start or dial on this thread failed.
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

fn noted<T>(r: crate::Result<T>) -> Option<T> {
    LAST_ERROR.with(|e| *e.borrow_mut() = r.as_ref().err().cloned().unwrap_or_default());
    r.ok()
}

/// Why the last `vn_node_start` or `vn_node_dial` on this thread failed
/// (empty: it did not). It may name the other device's key: debug logs only.
#[no_mangle]
pub extern "C" fn vn_last_error() -> *mut c_char {
    guard(ptr::null_mut(), || {
        let text = LAST_ERROR.with(|e| e.borrow().replace('\0', " "));
        CString::new(text).map_or(ptr::null_mut(), CString::into_raw)
    })
}

fn boxed<T>(value: Option<T>) -> *mut T {
    value.map_or(ptr::null_mut(), |v| Box::into_raw(Box::new(v)))
}

/// Writes a new 32-byte identity to `out`.
///
/// # Safety
/// `out` points to 32 writable bytes.
#[no_mangle]
pub unsafe extern "C" fn vn_key_generate(out: *mut u8) {
    guard((), || slice::from_raw_parts_mut(out, 32).copy_from_slice(&crate::key_generate()))
}

/// Null when it cannot start.
///
/// # Safety
/// `key` points to 32 bytes.
#[no_mangle]
pub unsafe extern "C" fn vn_node_start(key: *const u8, relay_only: bool) -> *mut Node {
    guard(ptr::null_mut(), || {
        let key: [u8; 32] = slice::from_raw_parts(key, 32).try_into().unwrap();
        boxed(noted(Node::start(&key, Options { relay_only })))
    })
}

/// The node's address, waiting up to `wait_ms` for its relay (0: only if
/// it has one now). Null with none.
///
/// # Safety
/// `node` came from `vn_node_start`.
#[no_mangle]
pub unsafe extern "C" fn vn_node_address(node: *const Node, wait_ms: u32) -> *mut c_char {
    guard(ptr::null_mut(), || match (*node).address(ms(wait_ms)) {
        Some(a) => CString::new(a).map_or(ptr::null_mut(), CString::into_raw),
        None => ptr::null_mut(),
    })
}

/// `kind`: 0 a QR session, 1 automatic sync. Null on failure, after
/// `wait_ms`, or when `cancel` (which may be null) is used.
///
/// # Safety
/// `node` came from `vn_node_start`; `address` is a C string; `cancel` is
/// null or came from `vn_cancel_new`.
#[no_mangle]
pub unsafe extern "C" fn vn_node_dial(
    node: *const Node,
    address: *const c_char,
    kind_: u8,
    wait_ms: u32,
    cancel: *const Cancel,
) -> *mut Conn {
    guard(ptr::null_mut(), || {
        let address = CStr::from_ptr(address).to_str().map_err(|_| "address: not text".to_string());
        boxed(noted(address.and_then(|a| (*node).dial(a, kind(kind_), ms(wait_ms), cancel.as_ref()))))
    })
}

/// The next connection of `kind` opened to this node. Null after
/// `wait_ms`, and at once when the node is closed (`vn_node_is_closed`).
///
/// # Safety
/// `node` came from `vn_node_start`.
#[no_mangle]
pub unsafe extern "C" fn vn_node_accept(node: *const Node, kind_: u8, wait_ms: u32) -> *mut Conn {
    guard(ptr::null_mut(), || boxed((*node).accept(kind(kind_), ms(wait_ms))))
}

/// # Safety
/// `node` came from `vn_node_start`.
#[no_mangle]
pub unsafe extern "C" fn vn_node_network_changed(node: *const Node) {
    guard((), || (*node).network_changed())
}

/// Closes the node's connections and ends its waiting calls.
///
/// # Safety
/// `node` came from `vn_node_start`.
#[no_mangle]
pub unsafe extern "C" fn vn_node_close(node: *const Node) {
    guard((), || (*node).close())
}

/// # Safety
/// `node` came from `vn_node_start`.
#[no_mangle]
pub unsafe extern "C" fn vn_node_is_closed(node: *const Node) -> bool {
    guard(true, || (*node).is_closed())
}

/// # Safety
/// `node` came from `vn_node_start` and is not used again.
#[no_mangle]
pub unsafe extern "C" fn vn_node_free(node: *mut Node) {
    if !node.is_null() {
        guard((), || {
            let node = Box::from_raw(node);
            node.close();
        })
    }
}

/// Bytes read; 0 at the end; -1 on an error (or closed); -2 when nothing
/// came within `wait_ms` (0: no limit).
///
/// # Safety
/// `conn` came from a dial or accept; `buf` points to `len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn vn_conn_read(conn: *const Conn, buf: *mut u8, len: usize, wait_ms: u32) -> isize {
    guard(-1, || match (*conn).read(slice::from_raw_parts_mut(buf, len), ms(wait_ms)) {
        Ok(n) => n as isize,
        Err(e) if e == TIMED_OUT => -2,
        Err(_) => -1,
    })
}

/// # Safety
/// `conn` came from a dial or accept; `data` points to `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn vn_conn_write(conn: *const Conn, data: *const u8, len: usize) -> bool {
    guard(false, || (*conn).write(slice::from_raw_parts(data, len)).is_ok())
}

/// No more writes from this side.
///
/// # Safety
/// `conn` came from a dial or accept.
#[no_mangle]
pub unsafe extern "C" fn vn_conn_close_write(conn: *const Conn) {
    guard((), || (*conn).close_write())
}

/// Closes the connection: a read waiting on it fails.
///
/// # Safety
/// `conn` came from a dial or accept.
#[no_mangle]
pub unsafe extern "C" fn vn_conn_close(conn: *const Conn) {
    guard((), || (*conn).close())
}

/// # Safety
/// `conn` came from a dial or accept.
#[no_mangle]
pub unsafe extern "C" fn vn_conn_is_direct(conn: *const Conn) -> bool {
    guard(false, || (*conn).is_direct())
}

/// # Safety
/// `conn` came from a dial or accept and is not used again.
#[no_mangle]
pub unsafe extern "C" fn vn_conn_free(conn: *mut Conn) {
    if !conn.is_null() {
        guard((), || drop(Box::from_raw(conn)))
    }
}

#[no_mangle]
pub extern "C" fn vn_cancel_new() -> *mut Cancel {
    guard(ptr::null_mut(), || Box::into_raw(Box::new(Cancel::new())))
}

/// # Safety
/// `cancel` came from `vn_cancel_new`.
#[no_mangle]
pub unsafe extern "C" fn vn_cancel(cancel: *const Cancel) {
    guard((), || (*cancel).cancel())
}

/// # Safety
/// `cancel` came from `vn_cancel_new`, no dial is using it, and it is not
/// used again.
#[no_mangle]
pub unsafe extern "C" fn vn_cancel_free(cancel: *mut Cancel) {
    if !cancel.is_null() {
        guard((), || drop(Box::from_raw(cancel)))
    }
}

/// # Safety
/// `s` came from a call here that returns a string, and is not used again.
#[no_mangle]
pub unsafe extern "C" fn vn_string_free(s: *mut c_char) {
    if !s.is_null() {
        guard((), || drop(CString::from_raw(s)))
    }
}
