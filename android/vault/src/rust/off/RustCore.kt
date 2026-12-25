package com.vulti.engine

/**
 * Which code answers where the core (Rust) has taken over from the Kotlin there was. Both are compiled; the
 * build takes this file from src/rust/on or src/rust/off (-Pvulti.rust=on or off).
 */
object RustCore {
    /** Off, but the desktop's tests can turn it on without another build. */
    private val on = System.getProperty("vulti.test") == "1" && System.getProperty("vulti.rust") == "on"
    /** The site rule (`sites.rs`). */
    val sites: Boolean = on
    /** The importer, and how a new login is made (`password_import.rs`). */
    val imports: Boolean = on
    /** The vault list (`list_model.rs`). */
    val list: Boolean = on
    /** What items are called and saved as (`item.rs`). */
    val items: Boolean = on
    /** The limit on locked lookups (`get_limit.rs`). */
    val limits: Boolean = on
    /** The joining screens' steps, and the names in them (`join_steps.rs`). */
    val joins: Boolean = on
    /** When a device's pin may change (`roster.rs`). */
    val roster: Boolean = on
    /** Scan card (`card_scan.rs`). */
    val cards: Boolean = on
    /** Placing imported one-time codes (`code_import.rs`). */
    val codes: Boolean = on
}
