package com.connor.audiopreamp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage parser against REAL dump shapes: the AVD (Android 15, Id-first
 * track rows) and the Pixel 9 Pro Fold (Android 16, Active-first rows). The
 * fixtures carry the same sections dumpAf() keeps after its grep pipeline.
 */
class AudioFlingerCoverageTest {

    /** AVD shape: two mixer threads, one chain-less; Id-first track rows. */
    private val avdDump = """
Output thread 0x78226b8078e0, name AudioOut_D, tid 562, type 0 (MIXER):
  I/O handle: 13
  Standby: no
  Sample rate: 48000 Hz
  Fast track availMask=0xfe
  AudioMixer tracks: 55 74
  2 Tracks of which 2 are active
    Type     Id Active Client Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB  R dB  VS dB   Server FrmCnt  FrmRdy F Underruns  Flushed BitPerfect InternalMute   Latency
             74    yes   5558     345      42 A  0x000 00000001 00000001  44100 11 10  1     0     0     0     0  000571F9   44100   32105 A         0        0      false        false  818.17 t
           S     55     no    590     177      15 S  0x600 00000001 00000003  48000  1   d  4   -17    -6    -6     0  000069C0   4512       0 f         0        0      false        false   89.55 k
  0 Effect Chains
  Local log:
   11-12 19:31:27.450 AT::remove    (0x7820d2864f48)    S     55     no    590     177      15 S  0x601 00000001 00000003  48000  1   d  4   -17    -6    -6     0  00005820   4512       0 f         0        0      false        false   78.11 k

Output thread 0x78226ad1f8e0, name AudioOut_15, tid 564, type 0 (MIXER):
  I/O handle: 21
  Standby: yes
  0 Effect Chains
    """ 

    /** Pixel shape: Active-first track rows, chain with a session-0 effect. */
    private val pixelDump = """
Output thread 0xb40000794c332790, name AudioOut_D, tid 1944, type 0 (MIXER):
  I/O handle: 13
  Standby: yes
  AudioStreamOut: 0xb40000781c3b3ce0 flags 0x6 (AUDIO_OUTPUT_FLAG_PRIMARY|AUDIO_OUTPUT_FLAG_FAST)
  1 Effect Chains
	Session State Registered Internal Enabled Suspended:
	    1 effects for session 0
	In buffer                               Out buffer                                 Active tracks:
	0xb4000076bc3a4220 -> 0xb4000076bc3f72a0   0xb4000076bc3f72a0 -> 0xb4000076bc3a4220   0
	Effect ID 3987:
  1 Tracks of which 1 are active
                                                          Active     Id Client(pid/uid) Session Port Id  S  Flags   Format Chn mask  SRate x ST Usg CT  G db  L dB  R dB  VS dB  PortVol dB  PortMuted   Server FrmCnt  FrmRdy F Underruns  Flushed BitPerfect InternalMute   Latency
                                                          yes     90   2199/10165     473      58  A  0x000 00000001 00000001  24000 3  1  1     0     0     0     0            0      false 00009080   4096    4096 A         0        0      false        false   62.33 k

Output thread 0xb40000794c0fa790, name AudioOut_15, tid 1955, type 0 (MIXER):
  I/O handle: 21
  Standby: no
  AudioStreamOut: 0xb40000781c3ad250 flags 0x8 (AUDIO_OUTPUT_FLAG_DEEP_BUFFER)
  1 Effect Chains
	Session State Registered Internal Enabled Suspended:
	    1 effects for session 0
	Effect ID 3987:
  2 Tracks of which 1 are active
                                                          Active     Id Client(pid/uid) Session Port Id  S  Flags   Format Chn mask  SRate x ST Usg CT  G db  L dB  R dB  VS dB  PortVol dB  PortMuted   Server FrmCnt  FrmRdy F Underruns  Flushed BitPerfect InternalMute   Latency
                                                          yes     91   5558/10345     465      57  S  0x201 00000001 00000001  44100 3  1  2     0     0     0     0            0      false 0001B640  22977   20108 A      5015        0      false        false   87.98 k
                                                          no     55   590/1000     177      15  S  0x600 00000001 00000003  48000 1  d  4   -17    -6    -6     0            0      false 000069C0   4512       0 f         0        0      false        false   89.55 k
    """

    @Test
    fun `avd dump parses both threads without session-0 chains`() {
        val c = AudioFlingerCoverage.parse(avdDump)
        assertNotNull(c)
        assertEquals(2, c!!.threads.size)
        assertFalse(c.classicMode)
        val d = c.threads.first { it.name == "AudioOut_D" }
        assertTrue(345 in d.sessions)
        assertTrue(177 in d.sessions)
    }

    @Test
    fun `avd session 345 is on a chain-less thread`() {
        val c = AudioFlingerCoverage.parse(avdDump)!!
        val t = AudioFlingerCoverage.locate(c, 345)
        assertTrue(t != null && !t.hasSession0Chain)
        assertEquals("AudioOut_D", t?.name)
    }

    @Test
    fun `pixel dump is classic mode with session-0 chains on both threads`() {
        val c = AudioFlingerCoverage.parse(pixelDump)
        assertNotNull(c)
        assertTrue(c!!.classicMode)
        assertEquals(2, c.threads.size)
        c.threads.forEach { assertTrue(it.name, it.hasSession0Chain) }
    }

    @Test
    fun `pixel track rows parse Active-first layout`() {
        val c = AudioFlingerCoverage.parse(pixelDump)!!
        // session 473 on AudioOut_D (primary), 465 on AudioOut_15 (deep buffer)
        assertEquals("AudioOut_D", AudioFlingerCoverage.threadOf(c, 473)?.name)
        assertEquals("AudioOut_15", AudioFlingerCoverage.threadOf(c, 465)?.name)
    }

    @Test
    fun `pixel session on a thread without the chain is catchable`() {
        // Only AudioOut_15 keeps the chain in this variant.
        val dump = pixelDump.replace(
            "Output thread 0xb40000794c332790, name AudioOut_D, tid 1944, type 0 (MIXER):\n  I/O handle: 13\n  Standby: yes\n  AudioStreamOut: 0xb40000781c3b3ce0 flags 0x6 (AUDIO_OUTPUT_FLAG_PRIMARY|AUDIO_OUTPUT_FLAG_FAST)\n  1 Effect Chains\n\tSession State Registered Internal Enabled Suspended:\n\t    1 effects for session 0",
            "Output thread 0xb40000794c332790, name AudioOut_D, tid 1944, type 0 (MIXER):\n  I/O handle: 13\n  Standby: yes\n  AudioStreamOut: 0xb40000781c3b3ce0 flags 0x6 (AUDIO_OUTPUT_FLAG_PRIMARY|AUDIO_OUTPUT_FLAG_FAST)\n  0 Effect Chains",
        )
        val c = AudioFlingerCoverage.parse(dump)!!
        assertTrue(c.classicMode)
        assertFalse(AudioFlingerCoverage.locate(c, 473)!!.hasSession0Chain) // primary: catchable
        assertTrue(AudioFlingerCoverage.locate(c, 465)!!.hasSession0Chain) // deep buffer: covered
    }

    @Test
    fun `session absent from track tables has no evidence`() {
        val c = AudioFlingerCoverage.parse(pixelDump)!!
        assertNull(AudioFlingerCoverage.locate(c, 99999))
    }

    @Test
    fun `historical track rows are ignored`() {
        assertNull(
            AudioFlingerCoverage.parseTrackRow(
                "11-12 19:27:59.629 removeTrack_l (0x7820d2864268)          58     no   2199     217      22 T  0x601 00000001 00000001  24000  3   1  1   -33     0     0     0  00010E78   4096       0 f       392        0      false        false   62.33 k",
            ),
        )
    }

    @Test
    fun `garbage yields null coverage`() {
        assertNull(AudioFlingerCoverage.parse(""))
        assertNull(AudioFlingerCoverage.parse("no thread headers here"))
        assertNull(AudioFlingerCoverage.parseTrackRow("junk"))
    }

    @Test
    fun `clean fixtures carry no unparsed rows`() {
        assertEquals(emptyList<String>(), AudioFlingerCoverage.parse(avdDump)!!.unparsedTrackRows)
        assertEquals(emptyList<String>(), AudioFlingerCoverage.parse(pixelDump)!!.unparsedTrackRows)
    }

    @Test
    fun `unparseable live-looking row is captured for diag`() {
        // An unknown platform layout: Active-first but a non-numeric session
        // column. Must parse to null AND be captured in unparsedTrackRows.
        val dump = """
Output thread 0x1, name AudioOut_D, tid 1, type 0 (MIXER):
  1 Tracks of which 1 are active
    Type     Id Active Client Session Port Id S  Flags
    yes 89 7825/10345 - 57 S  0x201
  0 Effect Chains
        """.trimIndent()
        val c = AudioFlingerCoverage.parse(dump)!!
        assertNull(AudioFlingerCoverage.parseTrackRow("yes 89 7825/10345 - 57 S  0x201"))
        assertEquals(1, c.unparsedTrackRows.size)
        assertTrue(c.unparsedTrackRows.single().contains("7825/10345"))
    }

    @Test
    fun `v22 pixel rows keep the session and not the uid`() {
        // Verbatim shapes from the 2026-11-13 14:15Z af_dump. The padded
        // `pid/ uid` column made v22 report these uids as sessions, so
        // usage (keyed by the real session) never matched.
        val primary = AudioFlingerCoverage.parseTrackRow(
            "S    104     no    7585/  10164    1937     205 S  0x600 00000001",
        )
        assertNotNull(primary)
        assertEquals(1937, primary!!.session)
        assertEquals(10164, primary.uid)
        assertEquals(7585, primary.pid)
        assertFalse(primary.active)

        val youtube = AudioFlingerCoverage.parseTrackRow(
            "415     no   10856/  10217     401    1060 P  0x400 00000001",
        )
        assertEquals(401, youtube!!.session)
        assertEquals(10217, youtube.uid)
        assertEquals(10856, youtube.pid)

        val reply = AudioFlingerCoverage.parseTrackRow(
            "yes    408   15836/  10185    5585    1047  r1 0x000",
        )
        assertEquals(5585, reply!!.session)
        assertEquals(10185, reply.uid)
        assertEquals(15836, reply.pid)
        assertTrue(reply.active)
    }

    @Test
    fun `v22 effect-client lines are not track rows`() {
        // Verbatim af_row_diag noise from the 14:08Z test: the DynamicsProcessing
        // client table ("Pid Priority Ctrl Locked"), not a track.
        val line = "18219        0  yes    yes      0      0"
        assertNull(AudioFlingerCoverage.parseTrackRow(line))
        assertFalse(AudioFlingerCoverage.looksLikeTrackRow(line))
    }

    @Test
    fun `mmap thread is a bypass and its session is not the uid`() {
        val dump = """
Output thread 0xb400007a634af480, name AudioMmapOut_45, tid 18814, type 5 (MMAP_PLAYBACK):
  AudioStreamOut: 0xb400007aa34786f0 flags 0x4001 (AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_MMAP_NOIRQ)
  1 Tracks of which 1 are active
    Active     Id Client(pid/uid) Session Port Id  S  Flags
    yes    408   15836/  10185    5585    1047  r1 0x000
  0 Effect Chains
        """.trimIndent()
        val c = AudioFlingerCoverage.parse(dump)!!
        val t = c.threads.single()
        assertEquals("AudioMmapOut_45", t.name)
        assertEquals("mmap", t.route)
        assertTrue(t.bypassesMixerEffects)
        assertEquals(setOf(5585), t.sessions)
        assertFalse(10185 in t.sessions)
    }

    @Test
    fun `phone noise rows are not flagged as unparsed rows`() {
        // Verbatim from the v20 af_row_diag event (2026-11-13 13:28Z):
        // these false positives drowned the diag channel.
        val noise = listOf(
            "Blocked in write: no",
            "Hw supports pause: no",
            "1     no    0       0     0    full     0          0",
            "2     no    0       0     0    full     0          0",
        )
        for (line in noise) {
            assertNull(AudioFlingerCoverage.parseTrackRow(line))
            assertFalse("$line looked like a track row", AudioFlingerCoverage.looksLikeTrackRow(line))
        }
    }

    @Test
    fun `service build stamp line is ignored by every parser`() {
        // dumpAf() now starts with "# preamp-svc SRCHASH:...". It must not
        // break section parsing or become a diag row.
        val dump = """
# preamp-svc SRCHASH:30cda2fee9bb...
Output thread 0x1, name AudioOut_D, tid 1, type 0 (MIXER):
  1 Tracks of which 1 are active
    Type     Id Active Client Session Port Id S  Flags
             55    yes   1000      55       5 A  0x000
  0 Effect Chains
        """.trimIndent()
        val c = AudioFlingerCoverage.parse(dump)!!
        assertEquals(1, c.threads.size)
        assertEquals(1, AudioFlingerCoverage.allSessions(c).size)
        assertEquals(emptyList<String>(), c.unparsedTrackRows)
        assertNull(AudioFlingerCoverage.PlayerEvents.parse(dump)[55])
    }
}
