package app.silvr.capture

import app.silvr.camera.CameraController
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

class RapidCaptureAndDevelopTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun finalizeCapturedOutputsPromotesRawWhenJpegFailedInDualCapture() {
        val shot = Shot(temp.newFolder("shot-raw-only-left"))
        val rawPart = File(shot.dir, "raw.dng.part").also { writeBayerDng(it, exposureGain = 1.0) }
        val jpegPart = File(shot.dir, "camera.jpg.part").also {
            // Truncated JPEG stream (SOI + payload without EOI marker)
            it.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
        }

        val promoted = CameraController.finalizeCapturedOutputs(
            rawPart = rawPart,
            rawTarget = shot.raw,
            jpegPart = jpegPart,
            jpegTarget = shot.cameraJpeg,
            mirror = false,
        )

        assertTrue(promoted)
        assertTrue(shot.raw.isFile && shot.raw.length() >= 64L)
        assertFalse(shot.cameraJpeg.exists())
        assertFalse(rawPart.exists())
        assertFalse(jpegPart.exists())
        assertEquals(shot.raw, shot.source)
    }

    @Test
    fun finalizeCapturedOutputsPromotesJpegAndMirrorsRawFallbackHandling() {
        // Case 1: Truncated RAW + valid JPEG falls back cleanly to camera.jpg
        val shotJpeg = Shot(temp.newFolder("shot-jpeg-fallback"))
        val badRawPart = File(shotJpeg.dir, "raw.dng.part").also { it.writeBytes(byteArrayOf(0x49, 0x49, 0x2A, 0x00)) }
        val goodJpegPart = File(shotJpeg.dir, "camera.jpg.part").also { writeMinimalJpeg(it) }

        assertTrue(
            CameraController.finalizeCapturedOutputs(
                rawPart = badRawPart,
                rawTarget = shotJpeg.raw,
                jpegPart = goodJpegPart,
                jpegTarget = shotJpeg.cameraJpeg,
                mirror = false,
            ),
        )
        assertFalse(shotJpeg.raw.exists())
        assertFalse(badRawPart.exists())
        assertTrue(shotJpeg.cameraJpeg.isFile)
        assertEquals(shotJpeg.cameraJpeg, shotJpeg.source)

        // Case 2: Both partial -> nothing promoted and shot.source stays null
        val shotEmpty = Shot(temp.newFolder("shot-both-failed"))
        val rawFail = File(shotEmpty.dir, "raw.dng.part").also { it.writeBytes(ByteArray(32)) }
        val jpegFail = File(shotEmpty.dir, "camera.jpg.part").also { it.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03)) }
        assertFalse(
            CameraController.finalizeCapturedOutputs(
                rawPart = rawFail,
                rawTarget = shotEmpty.raw,
                jpegPart = jpegFail,
                jpegTarget = shotEmpty.cameraJpeg,
                mirror = false,
            ),
        )
        assertNull(shotEmpty.source)

        // Case 3: Front camera mirror flips promoted DNG EXIF orientation (6 -> 5)
        val shotMirror = Shot(temp.newFolder("shot-mirror"))
        val mirrorRawPart = File(shotMirror.dir, "raw.dng.part").also { writeBayerDng(it, orientation = 6) }
        assertTrue(
            CameraController.finalizeCapturedOutputs(
                rawPart = mirrorRawPart,
                rawTarget = shotMirror.raw,
                jpegPart = null,
                jpegTarget = null,
                mirror = true,
            ),
        )
        assertEquals(5, readShortOrientation(shotMirror.raw))
    }

    @Test
    fun discardErroredPartsRemovesFailedSiblingsWhileKeepingSavedOutputs() {
        val dir = temp.newFolder("discard-parts")
        val rawPart = File(dir, "raw.dng.part").also { writeBayerDng(it) }
        val jpegPart = File(dir, "camera.jpg.part").also { writeMinimalJpeg(it) }

        // JPEG errored even after writing full bytes while RAW callback reported saved.
        CameraController.discardErroredParts(
            rawPart = rawPart,
            jpegPart = jpegPart,
            errors = 1,
            savedCount = 1,
            savedPaths = setOf(rawPart.absolutePath),
        )
        assertTrue(rawPart.exists())
        assertFalse(jpegPart.exists())

        // If no output succeeded at all (savedCount == 0), both staged files are discarded.
        val rawPart2 = File(dir, "raw2.dng.part").also { writeBayerDng(it) }
        val jpegPart2 = File(dir, "camera2.jpg.part").also { writeMinimalJpeg(it) }
        CameraController.discardErroredParts(
            rawPart = rawPart2,
            jpegPart = jpegPart2,
            errors = 1,
            savedCount = 0,
            savedPaths = emptySet(),
        )
        assertFalse(rawPart2.exists())
        assertFalse(jpegPart2.exists())
    }

    @Test
    fun burstTrackerHoldsNoKotlinSessionForALongExposure() {
        // Without negs a long exposure keeps its first frame: no 42 MB-a-frame session holds the others.
        val tracker = Developer.BurstTracker()
        val shot = Shot(temp.newFolder("shot-long"))
        val ref = writeBayerDng(shot.raw, exposureGain = 1.0)
        val second = writeBayerDng(File(shot.dir, "long-2.dng"), exposureGain = 1.0)

        tracker.onFrame(shot, ref, timeNs = 50_000_000L, iso = 800, longExposure = true)
        tracker.onFrame(shot, second, timeNs = 50_000_000L, iso = 800, longExposure = true)

        assertFalse(tracker.hasLiveSession(shot.id))
        assertEquals(2, tracker.exposuresFor(shot.id)?.size)
        val (session, _) = tracker.beginMerge(shot.id)
        assertNull(session)
        tracker.endMerge()
    }

    @Test
    fun burstTrackerDefersSecondBurstWhileMergingAndFallbackPreservesHeadroom() = runBlocking {
        val tracker = Developer.BurstTracker()
        val shot1 = Shot(temp.newFolder("shot-1"))
        val s1Ref = writeBayerDng(shot1.raw, exposureGain = 1.0)
        val s1M2 = writeBayerDng(File(shot1.dir, "bracket-m2.dng"), exposureGain = 0.25)

        tracker.onFrame(shot1, s1Ref, timeNs = 8_000_000L, iso = 200)
        tracker.onFrame(shot1, s1M2, timeNs = 2_000_000L, iso = 200)
        assertTrue(tracker.hasLiveSession(shot1.id))

        // Shot 1 begins merging: `merging` stays true while Shot 2 arrives right away.
        val (s1Session, _) = tracker.beginMerge(shot1.id)
        assertNotNull(s1Session)
        assertTrue(tracker.merging)

        val shot2 = Shot(temp.newFolder("shot-2"))
        val s2Ref = writeBayerDng(shot2.raw, exposureGain = 1.0)
        val s2M2 = writeBayerDng(File(shot2.dir, "bracket-m2.dng"), exposureGain = 0.25)
        val s2P2 = writeBayerDng(File(shot2.dir, "bracket-p2.dng"), exposureGain = 4.0)

        try {
            tracker.onFrame(shot2, s2Ref, timeNs = 8_000_000L, iso = 200)
            tracker.onFrame(shot2, s2M2, timeNs = 2_000_000L, iso = 200)
            tracker.onFrame(shot2, s2P2, timeNs = 32_000_000L, iso = 200)

            // Shot 2 must not allocate a concurrent RawMerge.Session while Shot 1 is merging,
            // but all three frame exposures must be preserved.
            assertFalse(tracker.hasLiveSession(shot2.id))
            assertEquals(3, tracker.exposuresFor(shot2.id)?.size)
        } finally {
            s1Session?.cancel()
            tracker.endMerge()
        }
        assertFalse(tracker.merging)

        val (s2Session, s2Exposures) = tracker.beginMerge(shot2.id)
        assertNull(s2Session)
        assertEquals(3, s2Exposures?.size)
        try {
            val brackets = listOf(s2M2, s2P2)
            val report = Developer.createFallbackMergeSession(shot2.raw, brackets, s2Exposures).finish()
            assertNotNull(report)
            assertEquals(RawMerge.HEADROOM_EV, report!!.gainEv, 0.15f)
        } finally {
            tracker.endMerge()
        }
    }

    @Test
    fun discardIncompleteBurstBracketsRemovesOrphansAndPreservesPrimaryShot() {
        val shot = Shot(temp.newFolder("shot-partial-burst"))
        shot.raw.writeBytes(byteArrayOf(1, 2, 3))
        shot.cameraJpeg.writeBytes(byteArrayOf(4, 5, 6))
        val m2 = File(shot.dir, "bracket-m2.dng").apply { writeBytes(byteArrayOf(7, 8)) }
        val stack2 = File(shot.dir, "stack-2.dng").apply { writeBytes(byteArrayOf(9, 10)) }
        val stack2Part = File(shot.dir, "stack-2.dng.part").apply { writeBytes(byteArrayOf(11, 12)) }

        CameraController.discardIncompleteBurstBrackets(
            shotDir = shot.dir,
            bracketNames = listOf("raw.dng", m2.name, stack2.name),
        )

        assertTrue(shot.raw.exists())
        assertTrue(shot.cameraJpeg.exists())
        assertFalse(m2.exists())
        assertFalse(stack2.exists())
        assertFalse(stack2Part.exists())
    }

    private fun writeMinimalJpeg(file: File) {
        file.writeBytes(
            byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(),
                0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x00, 0x00,
                0xFF.toByte(), 0xD9.toByte(),
            ),
        )
    }

    private fun writeBayerDng(file: File, exposureGain: Double = 1.0, orientation: Int = 1): File {
        val width = 384
        val height = 288
        val black = 64
        val white = 1023
        val pixels = ShortArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            val signal = if (x in 160 until 224 && y in 112 until 176) {
                1200.0
            } else {
                220.0 + 60.0 * sin(x / 19.0) * cos(y / 17.0)
            }
            (black + signal * exposureGain).toInt().coerceIn(0, white).toShort()
        }
        val entries = 12
        val ifdSize = 2 + entries * 12 + 4
        val blackAt = 8 + ifdSize
        val exposureAt = blackAt + 32
        val neutralAt = exposureAt + 8
        val stripAt = neutralAt + 24
        val buf = ByteBuffer.allocate(stripAt + pixels.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        buf.putShort(entries.toShort())
        fun entry(tag: Int, type: Int, count: Int, value: Int) {
            buf.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value)
        }
        entry(0x0100, 4, 1, width)
        entry(0x0101, 4, 1, height)
        entry(0x0102, 3, 1, 16)
        entry(0x0103, 3, 1, 1)
        entry(0x0111, 4, 1, stripAt)
        entry(0x0112, 3, 1, orientation)
        entry(0x828E, 1, 4, 0x02010100) // RGGB
        entry(0x829A, 5, 1, exposureAt)
        entry(0x8827, 3, 1, 200)
        entry(0xC61A, 5, 4, blackAt)
        entry(0xC61D, 4, 1, white)
        entry(0xC628, 5, 3, neutralAt)
        buf.putInt(0)
        repeat(4) { buf.putInt(black).putInt(1) }
        buf.putInt(1).putInt(125)
        repeat(3) { buf.putInt(10000).putInt(10000) }
        buf.position(stripAt)
        buf.asShortBuffer().put(pixels)
        file.writeBytes(buf.array())
        return file
    }

    private fun readShortOrientation(file: File): Int {
        val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val ifd0 = buf.getInt(4)
        val count = buf.getShort(ifd0).toInt() and 0xFFFF
        for (i in 0 until count) {
            val offset = ifd0 + 2 + i * 12
            if ((buf.getShort(offset).toInt() and 0xFFFF) == 0x0112) {
                return buf.getShort(offset + 8).toInt() and 0xFFFF
            }
        }
        return -1
    }

    @Test
    fun hdrBurstPlanSelectsBracketsOrFourFrameNightStack() {
        // Bright scene in Auto HDR: two frames at the metered exposure and a -2 EV highlight frame.
        val brightAuto = CameraController.hdrBurstPlan(
            t0 = 4_000_000L,
            iso0 = 100,
            forceNightStack = false,
        )
        assertEquals(listOf(0 to "", 0 to "stack-2", -2 to "stack-highlight-m2"), brightAuto)

        // Bright scene with forced Night Stack takes 3 zero-offset frames + 1 -2 EV highlight frame.
        val brightForcedNight = CameraController.hdrBurstPlan(
            t0 = 4_000_000L,
            iso0 = 100,
            forceNightStack = true,
        )
        assertEquals(
            listOf(0 to "", 0 to "stack-2", 0 to "stack-3", -2 to "stack-highlight-m2"),
            brightForcedNight,
        )

        // Dim scene in Auto HDR also chooses 3x0 EV + -2 EV highlight stack.
        val dimAuto = CameraController.hdrBurstPlan(
            t0 = 40_000_000L,
            iso0 = 1600,
            forceNightStack = false,
        )
        assertEquals(
            listOf(0 to "", 0 to "stack-2", 0 to "stack-3", -2 to "stack-highlight-m2"),
            dimAuto,
        )
    }
}
