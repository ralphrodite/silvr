package app.silvr.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer

/** A clip's muxer starts only once every track is in, and nothing written before then is lost or reordered. */
class MuxerGateTest {
    private class FakeSink : MuxerGate.Sink<String> {
        val log = ArrayList<String>()
        private var nextTrack = 0

        override fun addTrack(format: String): Int {
            log += "add $format"
            return nextTrack++
        }

        override fun start() {
            log += "start"
        }

        override fun write(track: Int, data: ByteBuffer, size: Int, ptsUs: Long, flags: Int) {
            val bytes = ByteArray(size).also { data.duplicate().get(it) }
            log += "write $track ${bytes.joinToString(",")} @$ptsUs"
        }

        override fun stop() {
            log += "stop"
        }
    }

    private fun bytes(vararg b: Int): ByteBuffer = ByteBuffer.wrap(ByteArray(b.size) { b[it].toByte() })

    @Test
    fun theMuxerWaitsForEveryTrackAndThenWritesWhatWasHeldInOrder() {
        val sink = FakeSink()
        val gate = MuxerGate(setOf(MuxerGate.Slot.Video, MuxerGate.Slot.Audio), sink)
        gate.add(MuxerGate.Slot.Audio, "aac")
        gate.write(MuxerGate.Slot.Audio, bytes(1, 2), 0L, 0)
        gate.write(MuxerGate.Slot.Audio, bytes(3), 21_333L, 0)
        assertFalse("the HEVC track isn't in yet", gate.started)
        assertEquals(listOf("add aac"), sink.log)

        gate.add(MuxerGate.Slot.Video, "hevc")
        assertTrue(gate.started)
        gate.write(MuxerGate.Slot.Video, bytes(9), 0L, 1)
        assertEquals(
            listOf("add aac", "add hevc", "start", "write 0 1,2 @0", "write 0 3 @21333", "write 1 9 @0"),
            sink.log,
        )
        assertTrue("a started muxer stops into a playable file", gate.stop())
        assertEquals("stop", sink.log.last())
    }

    @Test
    fun aHeldSampleIsACopySoTheEncoderMayReuseItsBuffer() {
        val sink = FakeSink()
        val gate = MuxerGate(setOf(MuxerGate.Slot.Video, MuxerGate.Slot.Audio), sink)
        val reused = bytes(5, 6)
        gate.write(MuxerGate.Slot.Audio, reused, 0L, 0)
        reused.put(0, 99)
        gate.add(MuxerGate.Slot.Audio, "aac")
        gate.add(MuxerGate.Slot.Video, "hevc")
        assertEquals("write 0 5,6 @0", sink.log.last())
    }

    @Test
    fun droppingATrackThatNeverCameStartsTheMuxerWithoutItsSamples() {
        val sink = FakeSink()
        val gate = MuxerGate(setOf(MuxerGate.Slot.Video, MuxerGate.Slot.Audio), sink)
        gate.write(MuxerGate.Slot.Audio, bytes(1), 0L, 0)
        gate.add(MuxerGate.Slot.Video, "hevc")
        gate.write(MuxerGate.Slot.Video, bytes(7), 0L, 0)
        gate.drop(MuxerGate.Slot.Audio)
        assertTrue(gate.started)
        assertEquals(listOf("add hevc", "start", "write 0 7 @0"), sink.log)
        gate.write(MuxerGate.Slot.Audio, bytes(2), 10L, 0)
        assertEquals("a dropped track's late samples go nowhere", "write 0 7 @0", sink.log.last())
    }

    @Test
    fun aTrackAddedTwiceIsAddedOnceAndOneAfterTheStartIsRefused() {
        val sink = FakeSink()
        val gate = MuxerGate(setOf(MuxerGate.Slot.Video), sink)
        gate.add(MuxerGate.Slot.Video, "hevc")
        gate.add(MuxerGate.Slot.Video, "hevc again")
        assertEquals(listOf("add hevc", "start"), sink.log)
        try {
            gate.add(MuxerGate.Slot.Audio, "aac")
            fail("a track after the start must be refused")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun heldSamplesPastTheLimitFailInsteadOfHoldingTheClipInMemory() {
        val gate = MuxerGate(setOf(MuxerGate.Slot.Video, MuxerGate.Slot.Audio), FakeSink(), maxPendingBytes = 3)
        gate.write(MuxerGate.Slot.Audio, bytes(1, 2), 0L, 0)
        try {
            gate.write(MuxerGate.Slot.Audio, bytes(3, 4), 1L, 0)
            fail("the HEVC track never came: holding more must fail")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun aMuxerThatNeverStartedStopsWithoutTouchingTheFile() {
        val sink = FakeSink()
        val gate = MuxerGate(setOf(MuxerGate.Slot.Video, MuxerGate.Slot.Audio), sink)
        gate.add(MuxerGate.Slot.Audio, "aac")
        assertFalse("no playable file without the video track", gate.stop())
        assertEquals(listOf("add aac"), sink.log)
        gate.add(MuxerGate.Slot.Video, "hevc")
        assertFalse("nothing starts once stopped", gate.started)
    }

    @Test
    fun droppingATrackAfterTheStopDoesntStartAReleasedMuxer() {
        val sink = FakeSink()
        val gate = MuxerGate(setOf(MuxerGate.Slot.Video, MuxerGate.Slot.Audio), sink)
        gate.add(MuxerGate.Slot.Video, "hevc")
        gate.stop()
        gate.drop(MuxerGate.Slot.Audio)
        assertFalse(gate.started)
        assertEquals(listOf("add hevc"), sink.log)
    }
}
