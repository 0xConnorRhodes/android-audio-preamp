package com.connor.audiopreamp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerEventsTest {

    private val ttsLine =
        "11-12 19:43:05:439 new player piid:231 uid/pid:10165/2199 " +
            "type:android.media.AudioTrack attr:AudioAttributes: usage=USAGE_MEDIA " +
            "content=CONTENT_TYPE_SPEECH flags=0x800 tags= bundle=null session:273"

    private val sonifLine =
        "11-12 19:43:05:439 new player piid:232 uid/pid:1000/1000 " +
            "type:android.media.SoundPool attr:AudioAttributes: " +
            "usage=USAGE_ASSISTANCE_SONIFICATION content=CONTENT_TYPE_SONIFICATION " +
            "flags=0x800 tags= bundle=null session:274"

    @Test
    fun `parses usage and content per session`() {
        val m = AudioFlingerCoverage.PlayerEvents.parse(ttsLine)
        assertEquals(1, m.size)
        assertEquals("USAGE_MEDIA" to "CONTENT_TYPE_SPEECH", m[273])
    }

    @Test
    fun `multiple sessions and later lines win`() {
        val newer = ttsLine.replace("piid:231", "piid:999")
            .replace("session:273", "session:273")
            .replace("USAGE_MEDIA", "USAGE_GAME")
        val m = AudioFlingerCoverage.PlayerEvents.parse("$ttsLine\n$sonifLine\n$newer")
        assertEquals(2, m.size)
        assertEquals("USAGE_GAME", m[273]?.first)
        assertEquals("USAGE_ASSISTANCE_SONIFICATION", m[274]?.first)
    }

    @Test
    fun `session 0 and garbage skipped`() {
        val m = AudioFlingerCoverage.PlayerEvents.parse("new player piid:1 usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC session:0\njunk\n\n$ttsLine")
        assertEquals(1, m.size)
        assertFalse(m.containsKey(0))
    }

    @Test
    fun `empty input yields empty map`() {
        assertTrue(AudioFlingerCoverage.PlayerEvents.parse("").isEmpty())
    }
}
