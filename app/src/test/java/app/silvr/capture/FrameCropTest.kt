package app.silvr.capture

import app.silvr.settings.Aspect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameCropTest {
    private fun crop(w: Int, h: Int, aspect: Aspect, angle: Float = 0f, zoom: Float = 1f) = Developer.frameCrop(w, h, aspect, angle, zoom)

    @Test
    fun zoomCropsTheCentreLikeTheViewfinder() {
        // 2x on a photo already at its frame's shape: the middle half each way.
        val c = crop(3000, 4000, Aspect.FourThree, zoom = 2f)!!
        assertEquals(0.5, c.getDouble("width"), 1e-6)
        assertEquals(0.5, c.getDouble("height"), 1e-6)
        assertEquals(0.25, c.getDouble("x"), 1e-6)
        assertEquals(0.25, c.getDouble("y"), 1e-6)
        // With a 2:3 frame too, the frame's shape stays.
        val framed = crop(3000, 4000, Aspect.ThreeTwo, zoom = 2f)!!
        assertEquals(0.5, framed.getDouble("height"), 1e-6)
        assertEquals((2.0 / 3.0) / 0.75 / 2, framed.getDouble("width"), 1e-4)
    }

    @Test
    fun portraitFourThreePhotoToThreeTwo() {
        // 3056×4080 is 3:4; a 2:3 frame keeps the full height and trims the sides.
        val c = crop(3000, 4000, Aspect.ThreeTwo)!!
        assertEquals(1.0, c.getDouble("height"), 1e-6)
        assertEquals((2.0 / 3.0) / 0.75, c.getDouble("width"), 1e-4)
        assertEquals((1 - c.getDouble("width")) / 2, c.getDouble("x"), 1e-6)
        assertEquals(0.0, c.getDouble("y"), 1e-6)
    }

    @Test
    fun heldSidewaysTheFrameTurnsToo() {
        // A landscape photo gets a landscape 3:2 crop: full width, trimmed top and bottom.
        val c = crop(4000, 3000, Aspect.ThreeTwo)!!
        assertEquals(1.0, c.getDouble("width"), 1e-6)
        assertEquals((4.0 / 3.0) / 1.5, c.getDouble("height"), 1e-4)
    }

    @Test
    fun fiveFourCropsBothOrientationsToFourByFiveAndFiveByFour() {
        // Portrait 3:4 -> 4:5 keeps full width and trims 1/32 off top and bottom (15/16 height).
        val portrait = crop(3000, 4000, Aspect.FiveFour)!!
        assertEquals(1.0, portrait.getDouble("width"), 1e-6)
        assertEquals(0.9375, portrait.getDouble("height"), 1e-6)
        assertEquals(0.0, portrait.getDouble("x"), 1e-6)
        assertEquals(0.03125, portrait.getDouble("y"), 1e-6)
        assertEquals(4.0 / 5.0, portrait.getDouble("width") * 3000 / (portrait.getDouble("height") * 4000), 1e-5)

        // Landscape 4:3 -> 5:4 keeps full height and trims 1/32 off each side (15/16 width).
        val landscape = crop(4000, 3000, Aspect.FiveFour)!!
        assertEquals(0.9375, landscape.getDouble("width"), 1e-6)
        assertEquals(1.0, landscape.getDouble("height"), 1e-6)
        assertEquals(0.03125, landscape.getDouble("x"), 1e-6)
        assertEquals(0.0, landscape.getDouble("y"), 1e-6)
        assertEquals(5.0 / 4.0, landscape.getDouble("width") * 4000 / (landscape.getDouble("height") * 3000), 1e-5)

        // Digital zoom scales the 5:4 frame around centre.
        val zoomed = crop(3000, 4000, Aspect.FiveFour, zoom = 2f)!!
        assertEquals(0.5, zoomed.getDouble("width"), 1e-6)
        assertEquals(0.9375 / 2.0, zoomed.getDouble("height"), 1e-6)
    }

    @Test
    fun squareAndMatchingFrames() {
        val square = crop(3000, 4000, Aspect.Square)!!
        assertEquals(1.0, square.getDouble("width"), 1e-6)
        assertEquals(0.75, square.getDouble("height"), 1e-6)
        assertNull(crop(3000, 4000, Aspect.FourThree)) // already 3:4: nothing to crop
        assertNull(crop(3056, 4080, Aspect.FourThree)) // 4:3 RAW after 8px border trim stays uncropped
        assertNull(crop(2984, 3984, Aspect.FourThree)) // POCO 4000x3000 after 8px border trim stays uncropped
        assertNull(crop(0, 4000, Aspect.ThreeTwo))
    }

    @Test
    fun straighteningShrinksTheFrameToStayInsideTheTurnedPhoto() {
        for (angle in listOf(-10f, -2.5f, 3f, 7.5f)) {
            val c = crop(3000, 4000, Aspect.FourThree, angle)!!
            assertEquals(angle.toDouble(), c.getDouble("angle"), 1e-6)
            val w = c.getDouble("width")
            val h = c.getDouble("height")
            assertEquals((1 - w) / 2, c.getDouble("x"), 1e-6) // still centred
            assertEquals(0.75, w * 3000 / (h * 4000), 1e-3) // still 3:4 (portrait 4:3)
            // Its corners, turned back into the photo, stay inside it.
            val rad = Math.toRadians(angle.toDouble())
            val a = w * 3000 / 2
            val b = h * 4000 / 2
            val cos = Math.abs(Math.cos(rad))
            val sin = Math.abs(Math.sin(rad))
            assertTrue("angle $angle", a * cos + b * sin <= 1500 + 1e-3)
            assertTrue("angle $angle", a * sin + b * cos <= 2000 + 1e-3)
            // And it's the largest such frame: one of the two limits is reached.
            assertTrue("angle $angle", Math.max((a * cos + b * sin) / 1500, (a * sin + b * cos) / 2000) > 0.999)
        }
    }

    @Test
    fun noStraighteningNoShrinking() {
        assertEquals(1f, Developer.straightenScale(3000, 4000, 1f, 1f, 0f), 0f)
        assertNull(crop(3000, 4000, Aspect.FourThree, 0f))
    }
}
