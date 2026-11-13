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

    // ---- v21: the live players table is the usage source that does not
    // scroll out — the v20 phone test failed because only event-log lines
    // were parsed (all long-lived players' events had scrolled past).
    // Fixture lines are verbatim from Connor's Pixel dumps in telemetry.

    private val pixelIdleRow =
        "  AudioPlaybackConfiguration piid:19455 deviceIds:[] " +
            "type:android.media.MediaPlayer u/pid:10353/20116 state:idle " +
            "attr:AudioAttributes: usage=USAGE_UNKNOWN content=CONTENT_TYPE_UNKNOWN " +
            "flags=0x800(FLAG_MUTE_HAPTIC)  tags= bundle=null sessionId:7281 " +
            "mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x0, sampleRate=0}"

    private val pixelStartedSpeechRow =
        "  AudioPlaybackConfiguration piid:51231 deviceIds:[] " +
            "type:android.media.AudioTrack u/pid:10165/2199 state:started " +
            "attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_SPEECH " +
            "flags=0x800  tags= bundle=null sessionId:10438 " +
            "mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x100, sampleRate=24000}"

    private val soundPoolRow =
        "  AudioPlaybackConfiguration piid:143 deviceIds:[] " +
            "type:android.media.SoundPool u/pid:10288/2404 state:idle " +
            "attr:AudioAttributes: usage=USAGE_ASSISTANCE_SONIFICATION " +
            "content=CONTENT_TYPE_SONIFICATION flags=0x800(FLAG_MUTE_HAPTIC)  " +
            "tags= bundle=null sessionId:0 mutedState:none"

    @Test
    fun `players table rows map sessionId to usage`() {
        val m = AudioFlingerCoverage.PlayerEvents.parse(pixelIdleRow)
        assertEquals(1, m.size)
        assertEquals("USAGE_UNKNOWN" to "CONTENT_TYPE_UNKNOWN", m[7281])
    }

    @Test
    fun `started players table row maps the reply session`() {
        val m = AudioFlingerCoverage.PlayerEvents.parse(pixelStartedSpeechRow)
        assertEquals("USAGE_MEDIA" to "CONTENT_TYPE_SPEECH", m[10438])
    }

    @Test
    fun `started beats idle for the same session`() {
        val idle = pixelStartedSpeechRow.replace("state:started", "state:idle")
            .replace("USAGE_MEDIA", "USAGE_UNKNOWN")
            .replace("CONTENT_TYPE_SPEECH", "CONTENT_TYPE_UNKNOWN")
        val m = AudioFlingerCoverage.PlayerEvents.parse("$idle\n$pixelStartedSpeechRow")
        assertEquals("USAGE_MEDIA" to "CONTENT_TYPE_SPEECH", m[10438])
        // and the reverse order must behave the same
        val m2 = AudioFlingerCoverage.PlayerEvents.parse("$pixelStartedSpeechRow\n$idle")
        assertEquals("USAGE_MEDIA" to "CONTENT_TYPE_SPEECH", m2[10438])
    }

    @Test
    fun `soundpool shared session 0 skipped from table`() {
        val m = AudioFlingerCoverage.PlayerEvents.parse(soundPoolRow)
        assertFalse(m.containsKey(0))
        assertTrue(m.isEmpty())
    }

    @Test
    fun `aaudio session -1 joins by uid and not as a session`() {
        // Verbatim from the v22 af_dump (14:15Z): the Google voice reply.
        val line = "11-13 08:08:33:158 new player piid:3719 uid/pid:10185/15836 " +
            "package:com.google.android.googlequicksearchbox type:AAudio " +
            "attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_UNKNOWN " +
            "source=DEFAULT flags=0x0 tags= bundle=null session:-1"
        val players = AudioFlingerCoverage.PlayerEvents.parsePlayers(line)
        assertEquals(1, players.size)
        assertEquals(-1, players.single().session)
        assertEquals(10185, players.single().uid)
        assertEquals("com.google.android.googlequicksearchbox", players.single().pkg)
        assertEquals("AAudio", players.single().type)
        // The session map must not grow a -1 key (that is not a track session).
        assertTrue(AudioFlingerCoverage.PlayerEvents.parse(line).isEmpty())
        val joined = AudioFlingerCoverage.PlayerEvents.match(players, session = 5585, uid = 10185)
        assertEquals("USAGE_MEDIA", joined?.usage)
        assertEquals("CONTENT_TYPE_UNKNOWN", joined?.content)
        // A different uid must not inherit the Google player's usage.
        assertNull(AudioFlingerCoverage.PlayerEvents.match(players, session = 5609, uid = 10345))
    }

    @Test
    fun `package uid list parses pm output`() {
        val m = AudioFlingerCoverage.PackageUids.parse(
            "package:com.google.android.googlequicksearchbox uid:10185\n" +
                "package:com.google.android.youtube uid:10217\n",
        )
        assertEquals("com.google.android.googlequicksearchbox", m[10185])
        assertEquals("com.google.android.youtube", m[10217])
    }

    @Test
    fun `table rows and event log mix without clobbering`() {
        val m = AudioFlingerCoverage.PlayerEvents.parse(
            "$ttsLine\n$pixelIdleRow\n$pixelStartedSpeechRow\n$sonifLine",
        )
        assertEquals("USAGE_MEDIA" to "CONTENT_TYPE_SPEECH", m[273])
        assertEquals("USAGE_UNKNOWN" to "CONTENT_TYPE_UNKNOWN", m[7281])
        assertEquals("USAGE_MEDIA" to "CONTENT_TYPE_SPEECH", m[10438])
        assertEquals("USAGE_ASSISTANCE_SONIFICATION", m[274]?.first)
    }
}
