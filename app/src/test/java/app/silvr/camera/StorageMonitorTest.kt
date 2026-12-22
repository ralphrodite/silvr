package app.silvr.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageMonitorTest {

    @Test
    fun bytesPerSecondMatchesBinned10BitRawPlusPcmMath() {
        // 2048x1536 @ 24 fps: 2048/4*5 * 1536 = 3,932,160 B + overhead per frame ≈ 94.5 MB/s + 192 KB/s audio.
        val bps24 = StorageMonitor.bytesPerSecond(2048, 1536, 24, includeAudio = true)
        val bps24Silent = StorageMonitor.bytesPerSecond(2048, 1536, 24, includeAudio = false)
        assertEquals(AudioSync.BYTES_PER_SECOND.toLong(), bps24 - bps24Silent)
        assertTrue("24 fps raw rate should be ~94.5 MB/s, got $bps24Silent", bps24Silent in 94_000_000L..95_000_000L)

        val bps30Silent = StorageMonitor.bytesPerSecond(2048, 1536, 30, includeAudio = false)
        assertTrue("30 fps raw rate should be ~118 MB/s, got $bps30Silent", bps30Silent in 117_500_000L..119_000_000L)
    }

    @Test
    fun dynamicReserveEnforces2GiBFloorAndScalesForLongClips() {
        val bitrate = 25_165_824 // ~25.2 Mbps (2048x1536 @ 24 fps)
        // Short clip (30 s): ~95 MB MP4 -> 1.5x + 512 MiB < 2 GiB, so floor applies.
        assertEquals(StorageMonitor.MIN_RESERVE_BYTES, StorageMonitor.reserveBytes(30_000L, bitrate))

        // Long clip (10 min = 600 s): ~1.9 GB MP4 -> 1.5x (~2.85 GB) + 512 MiB (~3.39 GB) > 2 GiB!
        val reserve10Min = StorageMonitor.reserveBytes(600_000L, bitrate)
        assertTrue("10-min clip reserve must exceed 2 GiB floor (got $reserve10Min)", reserve10Min > StorageMonitor.MIN_RESERVE_BYTES)
        val mp4 = StorageMonitor.estimatedMp4Bytes(600_000L, bitrate)
        assertEquals(mp4 + mp4 / 2L + StorageMonitor.PUBLISH_HEADROOM_BYTES, reserve10Min)
    }

    @Test
    fun remainingSecondsAccountsForGrowingReserveAndStopsCleanly() {
        val bitrate = 25_165_824
        val rawRate = StorageMonitor.bytesPerSecond(2048, 1536, 24, includeAudio = true)

        // At or below 2 GiB floor: 0 s left and auto-stop fires immediately.
        assertTrue(StorageMonitor.shouldAutoStop(StorageMonitor.MIN_RESERVE_BYTES, 0L, bitrate))
        assertEquals(0L, StorageMonitor.remainingSeconds(StorageMonitor.MIN_RESERVE_BYTES, rawRate, 0L, bitrate))

        // 32 GB free at start: ~5 minutes (~315 s) remaining.
        val rem32Gb = StorageMonitor.remainingSeconds(32_000_000_000L, rawRate, 0L, bitrate)
        assertTrue("32 GB free should allow ~300-325 s, got $rem32Gb", rem32Gb in 300L..325L)
        assertFalse(StorageMonitor.shouldAutoStop(32_000_000_000L, 0L, bitrate))

        // After 10 min already recorded (reserve ~3.39 GB), 3.0 GB free must already trigger auto-stop!
        val free3Gb = 3_000_000_000L
        assertTrue(StorageMonitor.shouldAutoStop(free3Gb, 600_000L, bitrate))
        assertEquals(0L, StorageMonitor.remainingSeconds(free3Gb, rawRate, 600_000L, bitrate))
    }

    @Test
    fun clipsStillToDevelopKeepTheirMp4sRoomFreeToo() {
        val bitrate = 25_000_000
        val rawRate = StorageMonitor.bytesPerSecond(2048, 1536, 24, includeAudio = true)
        // A 5-minute clip waiting to develop: ~943 MB of MP4 to write before its RAW goes.
        val waiting = StorageMonitor.estimatedMp4Bytes(300_000L, bitrate)
        val alone = StorageMonitor.reserveBytes(600_000L, bitrate)
        val withWaiting = StorageMonitor.reserveBytes(600_000L, bitrate, pendingMp4Bytes = waiting)
        val extra = withWaiting - alone
        assertTrue("1.5x the waiting MP4 on top (got $extra)", kotlin.math.abs(extra - (waiting + waiting / 2)) <= 1L)
        // The 2 GiB floor still holds when both are small.
        assertEquals(StorageMonitor.MIN_RESERVE_BYTES, StorageMonitor.reserveBytes(0L, bitrate, pendingMp4Bytes = 1_000L))

        // 3.5 GB free 10 minutes in: fine alone, but not with that clip's MP4 still to write.
        val free = 3_500_000_000L
        assertFalse(StorageMonitor.shouldAutoStop(free, 600_000L, bitrate))
        assertTrue(StorageMonitor.shouldAutoStop(free, 600_000L, bitrate, pendingMp4Bytes = waiting))
        assertEquals(0L, StorageMonitor.remainingSeconds(free, rawRate, 600_000L, bitrate, pendingMp4Bytes = waiting))

        // At the start with 32 GB free, the waiting clip costs about 1.4 GB of recording: ~14 s.
        val freeStart = 32_000_000_000L
        val lost = StorageMonitor.remainingSeconds(freeStart, rawRate, 0L, bitrate) -
            StorageMonitor.remainingSeconds(freeStart, rawRate, 0L, bitrate, pendingMp4Bytes = waiting)
        assertTrue("a waiting 5-minute clip should cost ~14 s of recording, cost $lost s", lost in 12L..17L)
    }
}
