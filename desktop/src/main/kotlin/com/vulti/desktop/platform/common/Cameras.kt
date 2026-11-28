// Shared by the Windows and Linux cameras (Platform.openCamera): one camera
// open at a time in this process, and the short reason the last open failed.
//
// The lease: leaving Scan and coming back stops one camera thread and opens
// the next at once. The old one lets the device go within a frame or so (its
// frame() call has to return first), and until then a webcam is usually busy
// (V4L2 EBUSY, Media Foundation "in use"). openCamera therefore waits briefly
// for the previous camera's close instead of failing.
//
// Logging: one line, "camera: <reason>", never a device path's contents or a
// frame.
package com.vulti.desktop.platform.common

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

object Cameras {
    private val log = Logger.getLogger("vulti")
    private val device = Semaphore(1)

    /** How long an open waits for the previous camera to let go. */
    const val LEASE_WAIT_MS = 2_000L

    /** Why the last openCamera returned null ("no camera", "permission denied ..."), for PlatformCheck. */
    @Volatile var lastProblem: String? = null
        private set

    /** Held while a camera is open. [release] is idempotent. */
    class Lease internal constructor(private val sem: Semaphore) {
        private val held = AtomicBoolean(true)
        fun release() { if (held.compareAndSet(true, false)) sem.release() }
    }

    /** The device lease, or null if the previous camera did not close within [waitMs] (or the wait was interrupted). */
    fun lease(waitMs: Long = LEASE_WAIT_MS): Lease? = try {
        if (device.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) Lease(device) else null
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }

    /** Records and logs why there is no camera; returns null for `return Cameras.none(...)`. */
    fun <T> none(reason: String): T? {
        lastProblem = reason
        log.info("camera: $reason")
        return null
    }

    /** An open succeeded. */
    fun opened() { lastProblem = null }
}
