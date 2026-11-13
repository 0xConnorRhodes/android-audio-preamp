package com.connor.audiopreamp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AaudioPolicyTest {

    @Test
    fun `applied only when both properties read back as never`() {
        assertTrue(
            AaudioPolicy.applied(AaudioPolicy.Reading("1", "1")),
        )
        assertFalse(AaudioPolicy.applied(AaudioPolicy.Reading("", "1")))
        assertFalse(AaudioPolicy.applied(AaudioPolicy.Reading("2", "2")))
    }

    @Test
    fun `force command sets both properties to never`() {
        val cmd = AaudioPolicy.forceCommand()
        assertTrue(cmd.contains("setprop aaudio.mmap_policy 1"))
        assertTrue(cmd.contains("setprop aaudio.mmap_exclusive_policy 1"))
    }

    @Test
    fun `restore clears an unset previous value and keeps a digit`() {
        val cmd = AaudioPolicy.restoreCommand("", "2")
        assertTrue(cmd.contains("setprop aaudio.mmap_policy ''"))
        assertTrue(cmd.contains("setprop aaudio.mmap_exclusive_policy 2"))
    }

    @Test
    fun `restore refuses a non-digit previous value`() {
        val cmd = AaudioPolicy.restoreCommand("1; id", "2")
        assertFalse(cmd.contains("id"))
        assertFalse(cmd.contains("setprop aaudio.mmap_policy"))
        assertTrue(cmd.contains("setprop aaudio.mmap_exclusive_policy 2"))
    }
}
