// Small settings that are not about any vault: the auto-lock time, which
// help sheets have opened by themselves, the Get rate limit's counts, the
// daily reminder's switch ("Remind me about unsynced passwords", on by
// default) and when it last fired, when a member's logins last came, the
// iroh trial's switch and its counts (IrohTrial, below). Never
// a vault's name, tag or anything that says which vault was opened.
package com.vulti.desktop.core

import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import java.nio.file.Files
import java.nio.file.Path

class Prefs(private val file: Path) {
    private var values: MutableMap<String, Any?> = load()

    private fun load(): MutableMap<String, Any?> = try {
        if (Files.isRegularFile(file)) Json.parseObject(Files.readString(file)).toMutableMap() else mutableMapOf()
    } catch (e: Exception) {
        mutableMapOf()
    }

    @Synchronized fun string(key: String): String? = values[key] as? String
    @Synchronized fun int(key: String, default: Int): Int = (values[key] as? Number)?.toInt() ?: default
    @Synchronized fun long(key: String, default: Long): Long = (values[key] as? Number)?.toLong() ?: default
    @Synchronized fun bool(key: String): Boolean = values[key] == true
    @Synchronized fun bool(key: String, default: Boolean): Boolean = values[key] as? Boolean ?: default

    @Synchronized fun set(key: String, value: Any?) {
        if (values[key] == value) return
        if (value == null) values.remove(key) else values[key] = value
        Fs.writeAtomic(file, Json.write(values as JsonObject).toByteArray())
    }
}

/**
 * Seconds since boot, counting sleep, for the Get rate limit (GetThrottle):
 * changing the date does nothing, and after a restart the wait starts again.
 * Linux: /proc/uptime (CLOCK_BOOTTIME). Windows: GetTickCount64. Elsewhere
 * (macOS, development): the JVM's monotonic clock.
 */
object BootClock {
    private val os = System.getProperty("os.name").orEmpty().lowercase()

    fun seconds(): Double {
        if (os.startsWith("linux")) {
            try { return Files.readString(Path.of("/proc/uptime")).trim().substringBefore(' ').toDouble() } catch (_: Exception) {}
        }
        if (os.startsWith("windows")) {
            try { return com.sun.jna.platform.win32.Kernel32.INSTANCE.GetTickCount64() / 1000.0 } catch (_: Throwable) {}
        }
        return System.nanoTime() / 1e9
    }
}

/**
 * iroh beside tailcat, on trial (APP-PROTOCOL.md "Over iroh"): this
 * computer's switch and its count of which of the two connected first, in
 * its settings; nothing here is in a vault or synced.
 */
object IrohTrial {
    const val OFF = "net.iroh.off"

    /**
     * When the app starts, before anything connects: the switch as it was
     * left (a change takes effect here, at the next start) and where the
     * count is kept.
     */
    fun start(prefs: Prefs) {
        com.vulti.engine.Iroh.off = prefs.bool(OFF)
        com.vulti.engine.NetTrial.counts = object : com.vulti.engine.NetTrial.Counts {
            override fun get(key: String): Int = prefs.int(key, 0)
            @Synchronized override fun add(key: String) = prefs.set(key, prefs.int(key, 0) + 1)
            @Synchronized override fun clear(keys: List<String>) = keys.forEach { prefs.set(it, null) }
        }
    }

    /** The two count lines under the switch. */
    fun lines(): List<String> = com.vulti.engine.NetTrial.Way.values().reversed().map { com.vulti.engine.NetTrial.line(it) }
}
