package app.silvr.ui

import android.content.ContextWrapper
import app.silvr.TestCatalog
import app.silvr.capture.Shot
import app.silvr.engine.NegsEngine
import app.silvr.film.Border
import app.silvr.film.Recipe
import app.silvr.film.WhiteBalance
import app.silvr.settings.Aspect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EditorRendererTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun clearScratchRemovesLeftoverScratchFilesAndLeavesSiblingFilesAlone() {
        val negsDir = temp.newFolder("negs")
        val sibling = File(negsDir, "warm-up.jpg").apply { writeText("keep") }
        val editorDir = File(negsDir, "editor").apply { mkdirs() }
        listOf(
            "preview-1.rgba",
            "original-2.rgba",
            "thumb-3.rgba",
            "brightness_ref-4.png",
        ).forEach { name ->
            File(editorDir, name).writeText("stale")
        }

        EditorRenderer.clearScratch(editorDir)

        assertTrue(editorDir.isDirectory)
        assertTrue(editorDir.listFiles().isNullOrEmpty())
        assertTrue(sibling.exists())
    }

    @Test
    fun clearScratchCreatesMissingDirectory() {
        val editorDir = File(temp.root, "negs/editor")
        EditorRenderer.clearScratch(editorDir)
        assertTrue(editorDir.isDirectory)
        assertTrue(editorDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun startClearsLeftoverScratchFilesInEditorFolder() = runBlocking {
        val cacheDir = temp.newFolder("cache")
        val negsDir = File(cacheDir, "negs").apply { mkdirs() }
        val sibling = File(negsDir, "warm-up.jpg").apply { writeText("keep") }
        val editorDir = File(negsDir, "editor").apply { mkdirs() }
        File(editorDir, "preview-1.rgba").writeText("stale preview")
        File(editorDir, "thumb-2.rgba").writeText("stale thumb")

        val engine = NegsEngine(
            object : ContextWrapper(null) {
                override fun getCacheDir(): File = cacheDir
            },
        )
        val renderer = EditorRenderer(engine, TestCatalog.catalog(), Shot(temp.newFolder("shot")))

        val job = renderer.start(this, Dispatchers.Unconfined)
        try {
            assertTrue(editorDir.isDirectory)
            assertTrue(editorDir.listFiles().isNullOrEmpty())
            assertTrue(sibling.exists())
        } finally {
            job.cancel()
        }
    }

    @Test
    fun thumbnailLookKeyIgnoresFramingAndPerFilmDevelopmentTime() {
        val base = Recipe(
            film = "kodak_trix400_d76_8min",
            paper = "ilford_mgrc_deluxe_grade2",
            rating = 0.5f,
            developmentTime = 12f,
            aspect = Aspect.ThreeTwo,
            border = Border.White,
            straighten = 3.5f,
            zoom = 2.0f,
        )
        val tiltedAndCropped = base.copy(
            film = "ilford_hp5_plus",
            paper = null,
            developmentTime = 8f,
            aspect = Aspect.Square,
            border = Border.Keyline,
            straighten = -4.2f,
            zoom = 1.0f,
        )
        val keyA = EditorRenderer.thumbnailLookKey(base)
        val keyB = EditorRenderer.thumbnailLookKey(tiltedAndCropped)
        assertEquals(keyA, keyB)
        assertNull(keyA.developmentTime)
        assertEquals(0f, keyA.straighten, 0f)
        assertEquals(1f, keyA.zoom, 0f)
        assertNotEquals(keyA, EditorRenderer.thumbnailLookKey(base.copy(rating = 0.8f)))
    }

    @Test
    fun resolveNeutralSamplePairsBitmapWithItsOwnWhiteBalanceState() {
        val staleRecipe = Recipe(
            film = "kodak_portra_400",
            whiteBalance = WhiteBalance.AsShot,
            temperature = 5500f,
            wbTint = 1.0f,
        )
        val newRecipe = staleRecipe.copy(
            whiteBalance = WhiteBalance.Custom,
            temperature = 4300f,
            wbTint = 1.12f,
        )
        val staleWb = NeutralWbState(WhiteBalance.AsShot, 5500f, 1.0f)

        // RAW-only shot where rawImage hasn't re-decoded yet: sample pairs cameraImage with staleWb, not newRecipe.
        val rawSample = resolveNeutralSample(
            hasCameraJpeg = false,
            cameraImage = "raw-ref-old",
            cameraImageWb = staleWb,
            preview = "preview-new",
            previewRecipe = newRecipe,
            fallbackRecipe = newRecipe,
        )!!
        assertEquals("raw-ref-old", rawSample.image)
        assertEquals(staleWb, rawSample.wb)

        // When cameraImage is not yet decoded on a RAW-only shot, falls back to preview paired with previewRecipe.
        val previewFallback = resolveNeutralSample(
            hasCameraJpeg = false,
            cameraImage = null,
            cameraImageWb = null,
            preview = "preview-old",
            previewRecipe = staleRecipe,
            fallbackRecipe = newRecipe,
        )!!
        assertEquals("preview-old", previewFallback.image)
        assertEquals(staleWb, previewFallback.wb)

        // Shot with a camera JPEG ignores cameraImage (camera's own fixed WB) and uses preview paired with previewRecipe.
        val jpegShotSample = resolveNeutralSample(
            hasCameraJpeg = true,
            cameraImage = "camera-jpg",
            cameraImageWb = null,
            preview = "preview-stale",
            previewRecipe = staleRecipe,
            fallbackRecipe = newRecipe,
        )!!
        assertEquals("preview-stale", jpegShotSample.image)
        assertEquals(staleWb, jpegShotSample.wb)

        // No bitmap ready returns null cleanly.
        assertNull(
            resolveNeutralSample<String>(
                hasCameraJpeg = false,
                cameraImage = null,
                cameraImageWb = null,
                preview = null,
                previewRecipe = null,
                fallbackRecipe = newRecipe,
            ),
        )
    }
}
