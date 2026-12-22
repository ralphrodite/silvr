package app.silvr.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The adb video test picks its stream, frame rate and bitrate from what the camera offers. */
class VideoTestTest {
    @Test
    fun theThreeModesParseAndNothingElseDoes() {
        assertEquals(VideoTest.Mode(1080, 24), VideoTest.parse("1080p24"))
        assertEquals(VideoTest.Mode(1080, 30), VideoTest.parse(" 1080P30 "))
        assertEquals(VideoTest.Mode(2160, 30), VideoTest.parse("2160p30"))
        assertNull(VideoTest.parse("2160p60"))
        assertNull(VideoTest.parse("stop"))
        assertNull(VideoTest.parse(null))
    }

    @Test
    fun theStreamIsSixteenByNineLandscape() {
        // Some of the POCO X7 Pro's back-camera PRIVATE sizes (dumpsys, 2026-11-30).
        val poco = listOf(4096 to 3072, 3840 to 2160, 2560 to 1440, 1920 to 1440, 1920 to 1080, 1920 to 1088)
        assertEquals(1920 to 1080, VideoTest.streamSize(poco, VideoTest.Mode(1080, 30)))
        assertEquals(3840 to 2160, VideoTest.streamSize(poco, VideoTest.Mode(2160, 30)))
        assertNull(VideoTest.streamSize(listOf(4096 to 3072, 1920 to 1440), VideoTest.Mode(1080, 30)))
        assertEquals("2160p30", VideoTest.Mode(2160, 30).label)
    }

    @Test
    fun aLockedRangeMustBeListedExactly() {
        // The POCO's back camera: 14, 15-20, 20, 24, 14-30, 30.
        val poco = listOf(14 to 14, 15 to 20, 20 to 20, 24 to 24, 14 to 30, 30 to 30)
        assertTrue(VideoTest.lockedRangeOffered(poco, 24))
        assertTrue(VideoTest.lockedRangeOffered(poco, 30))
        assertFalse(VideoTest.lockedRangeOffered(poco, 60))
        assertFalse(VideoTest.lockedRangeOffered(listOf(15 to 30), 30))
    }

    @Test
    fun fourKGetsTheHigherBitrate() {
        assertEquals(20_000_000, VideoTest.bitrate(VideoTest.Mode(1080, 30)))
        assertEquals(50_000_000, VideoTest.bitrate(VideoTest.Mode(2160, 30)))
    }

    @Test
    fun aVideoSessionTriesTheVideoUseCaseFirstThenNone() {
        assertEquals(listOf(PreviewStream(videoUseCase = true), PreviewStream()), VideoTest.previewStreams(video = true))
        assertEquals(listOf(PreviewStream()), VideoTest.previewStreams(video = false))
    }

    @Test
    fun hlgFallsBackLastToThePlainStream() {
        assertEquals(listOf(PreviewStream(hlg = true), PreviewStream()), VideoTest.previewStreams(video = false, hlg = true))
        assertEquals(
            listOf(PreviewStream(videoUseCase = true, hlg = true), PreviewStream(hlg = true), PreviewStream()),
            VideoTest.previewStreams(video = true, hlg = true),
        )
        assertEquals("video-record use case, HLG10", PreviewStream(videoUseCase = true, hlg = true).describe())
        assertEquals("default", PreviewStream().describe())
    }

    @Test
    fun theHdrPropertyPicksAReading() {
        assertEquals(app.silvr.gl.HlgSource.Sampler, PreviewHdr.parse("hlg"))
        assertEquals(app.silvr.gl.HlgSource.Yuv, PreviewHdr.parse(" HLG-YUV "))
        assertNull(PreviewHdr.parse(""))
        assertNull(PreviewHdr.parse("pq"))
        assertEquals(3.2f, PreviewHdr.gain("3.2"))
        assertNull(PreviewHdr.gain("0"))
        assertNull(PreviewHdr.gain("NaN"))
        assertNull(PreviewHdr.gain(null))
    }

    @Test
    fun aFrameWiderThanThePictureFitsItsHeight() {
        // 9:16 in a 1000 x 1500 frame at (100, 200): 843.75 wide at full height, centred.
        val fit = VideoTest.letterbox(100f, 200f, 1100f, 1700f, 9f / 16f)
        assertArrayEquals(floatArrayOf(178.125f, 200f, 1021.875f, 1700f), fit, 0.01f)
    }

    @Test
    fun aFrameTallerThanThePictureFitsItsWidth() {
        // 9:16 in a 900 x 2000 frame: 1600 tall at full width, centred.
        val fit = VideoTest.letterbox(0f, 0f, 900f, 2000f, 9f / 16f)
        assertArrayEquals(floatArrayOf(0f, 200f, 900f, 1800f), fit, 0.01f)
    }
}
