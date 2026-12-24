// When an unlocked vault locks by itself (docs/APP-UI.md "Lock"), the same rule
// on every device; the Apple apps' is apple/Shared/Core/AutoLock.swift.
package com.vulti.engine

object AutoLock {
    /** Idle this long, an unlocked vault locks: the same on every device, with no setting. */
    const val AFTER_MS = 15 * 60_000L

    /**
     * How much longer than that an ask on screen holds it off, whoever asks and
     * however often: a bot's ask for logins stays open this long, and the next
     * one must not keep an unattended vault open for ever.
     */
    const val ASK_MS = LOGIN_ASK_MS

    /**
     * Whether a vault idle for [idleMs] locks now. [flow]: in the middle of
     * something with another device (a pair, a share, a sync moving data);
     * [ask]: another device, a member or a bot waits for an answer here.
     */
    fun due(idleMs: Long, flow: Boolean, ask: Boolean): Boolean =
        !flow && idleMs > if (ask) AFTER_MS + ASK_MS else AFTER_MS
}
