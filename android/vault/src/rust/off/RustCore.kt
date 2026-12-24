package com.vulti.engine

/**
 * Which code answers where the core (Rust) has taken over from the Kotlin there was. Both are compiled; the
 * build takes this file from src/rust/on or src/rust/off (-Pvulti.rust=on or off).
 */
object RustCore {
    /** Off, but the desktop's tests can turn it on without another build. */
    val sites: Boolean = System.getProperty("vulti.test") == "1" && System.getProperty("vulti.rust") == "on"
    val imports: Boolean = sites
}
