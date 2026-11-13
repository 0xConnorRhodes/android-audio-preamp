package com.connor.audiopreamp

/**
 * AAudio mmap / exclusive mode skips AudioFlinger's mixer, so neither the
 * session-0 DynamicsProcessing nor a per-session one can hear it. The Google
 * voice reply on the Pixel is that path (MMAP_PLAYBACK, DIRECT|MMAP_NOIRQ,
 * player session -1).
 *
 * `aaudio.mmap_policy=1` (NEVER) is the AOSP switch onto the legacy path,
 * but the property type `aaudio_config_prop` is settable by `vendor_init`
 * only. Shell (Shizuku, uid 2000) gets SELinux `set` denied, and AOSP's own
 * docs require `adb root` plus an audioserver restart. There is no binder
 * setter. [forceCommand] still runs so the readback and the command's own
 * stderr land in telemetry; a non-root app cannot make this stick.
 * Values are digits only — they get interpolated into `sh -c`.
 */
object AaudioPolicy {
    const val PROP_MMAP = "aaudio.mmap_policy"
    const val PROP_EXCLUSIVE = "aaudio.mmap_exclusive_policy"

    /** AAudio's AAUDIO_POLICY_NEVER. */
    const val NEVER = "1"

    data class Reading(val mmap: String, val exclusive: String)

    fun applied(after: Reading): Boolean =
        after.mmap.trim() == NEVER && after.exclusive.trim() == NEVER

    fun forceCommand(): String =
        "setprop $PROP_MMAP $NEVER 2>&1; setprop $PROP_EXCLUSIVE $NEVER 2>&1"

    /**
     * Put the properties back. An empty previous value clears the property
     * (AAudio treats a missing or empty value as the platform default).
     * A non-digit previous value is skipped rather than handed to the shell.
     */
    fun restoreCommand(mmap: String, exclusive: String): String =
        "${one(PROP_MMAP, mmap)}; ${one(PROP_EXCLUSIVE, exclusive)}"

    private fun one(prop: String, raw: String): String {
        val v = raw.trim()
        if (v.any { !it.isDigit() }) return ":"
        return if (v.isEmpty()) "setprop $prop ''" else "setprop $prop $v"
    }
}
