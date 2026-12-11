// Share guest: where taking in shared logins has got to, for the picture on
// the phone (APP-UI.md "Sharing", "On the other person's phone").
package com.vulti.engine

data class ShareProgress(
    val step: Step,
    /** [Step.RECEIVING]: sites done so far, of [total]. */
    val done: Int = 0,
    val total: Int = 0,
    /** The owner's device, once it answered. */
    val owner: String? = null,
    /**
     * [Step.RECEIVING], after the logins: the shared files' blobs go over
     * ("Sending files to <name>", "Receiving files"); [done] of [total] files.
     */
    val files: Boolean = false,
) {
    enum class Step {
        /** Looking for the device that shows the code, on this network. */
        FINDING,
        /** Connected; the owner decides on their device ("Share with <name>?"). */
        WAITING,
        /** The logins are here; each site is locked to this device's key. */
        RECEIVING,
    }
}
