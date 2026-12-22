package app.silvr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.silvr.capture.ContactSheet
import app.silvr.capture.ContactSheetOptions
import app.silvr.capture.ContactSheetPaper
import app.silvr.capture.RollEntry
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.engine.NegsCatalog
import app.silvr.engine.NegsEngine
import app.silvr.film.Border
import app.silvr.film.BorderAssets
import app.silvr.film.Recipe
import app.silvr.gl.FocusAssistMode
import app.silvr.gl.LumaMeterMode
import app.silvr.settings.Aspect
import app.silvr.settings.SettingsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DeviceServicesAndAssetsTest {

    @Test
    fun settingsStorePersistsFocusAssistAndLumaMeterAndRestoresOriginal(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SettingsStore(context)
        val original = store.settings.first()
        try {
            store.update {
                it.copy(
                    focusAssist = FocusAssistMode.Peaking,
                    lumaMeter = LumaMeterMode.Graph,
                )
            }
            val updated = store.settings.first()
            assertEquals(FocusAssistMode.Peaking, updated.focusAssist)
            assertEquals(LumaMeterMode.Graph, updated.lumaMeter)
        } finally {
            store.update { original }
        }
    }

    @Test
    fun compositeShaderAndBorderAssetsLoadCleanlyOnDevice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val composite = context.assets.open("shaders/composite.frag").bufferedReader().use { it.readText() }
        assertTrue(composite.contains("uniform float uFocusPeak"))
        assertTrue(composite.contains("uniform vec3 uFocusAccent"))
        assertTrue(composite.contains("focusEdge("))

        val film120 = BorderAssets.load(context, Border.Film, Aspect.FourThree, "kodak_portra_400", photoPortrait = true)
        val film35 = BorderAssets.load(context, Border.Film35, Aspect.ThreeTwo, "kodak_portra_400", photoPortrait = false)
        assertNotNull("Expected 120 film border texture to load", film120)
        assertNotNull("Expected 35mm border texture to load", film35)
    }

    @Test
    fun negsEngineRendersSyntheticFrameWithFilm35BorderOnDeviceHardware(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = NegsEngine(context)
        assertTrue("Expected native libnegs.so to be packaged", engine.available)

        val workDir = File(context.cacheDir, "android_test_negs_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val catalog = NegsCatalog(engine.catalog(), engine.dataDir)
            assertTrue("Expected non-empty film catalog", catalog.profiles.values.any { !it.paper })

            val filmId = if ("kodak_portra_400" in catalog.profiles) "kodak_portra_400" else catalog.profiles.values.first { !it.paper }.id
            val paper = catalog.paperFor(filmId)
            val src = File(workDir, "input.jpg")
            val bmp = createBitmap(240, 160)
            try {
                Canvas(bmp).drawPaint(
                    Paint().apply {
                        shader = LinearGradient(0f, 0f, 240f, 160f, Color.rgb(40, 75, 115), Color.rgb(215, 175, 130), Shader.TileMode.CLAMP)
                    },
                )
                src.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            } finally {
                bmp.recycle()
            }

            val recipe = Recipe(film = filmId, aspect = Aspect.ThreeTwo, border = Border.Film35)
            val preview = File(workDir, "preview.rgba")
            val out35 = File(workDir, "out_35mm.jpg")
            val rendered = engine.render(
                input = src,
                film = filmId,
                paper = paper,
                params = recipe.params(catalog, raw = false),
                preview = preview,
                limitPreview = true,
            )
            assertTrue(rendered.width > 0 && rendered.height > 0)
            engine.save(rendered.id, out35, border = Border.Film35.negs)
            assertTrue("Expected non-empty 35mm framed JPEG", out35.exists() && out35.length() > 1024L)
            val decoded = BitmapFactory.decodeFile(out35.absolutePath)
            assertNotNull("Expected saved 35mm JPEG to decode cleanly", decoded)
            decoded?.recycle()
        } finally {
            engine.stop()
            workDir.deleteRecursively()
        }
    }

    @Test
    fun contactSheetRendersDarkroomAndArchivalPapersOnDevice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val workDir = File(context.cacheDir, "android_test_sheet_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val entries = List(2) { idx ->
                val shotDir = File(workDir, "shot_$idx").apply { mkdirs() }
                val shot = Shot(shotDir)
                val frame = createBitmap(160, 120)
                try {
                    Canvas(frame).drawColor(if (idx == 0) Color.rgb(180, 95, 65) else Color.rgb(70, 120, 165))
                    shot.cameraJpeg.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                } finally {
                    frame.recycle()
                }
                val info = ShotInfo(
                    recipe = Recipe(film = if (idx == 0) "kodak_portra_400" else "ilford_hp5_plus_400"),
                    takenAt = 1_730_000_000_000L + idx * 1000L,
                    front = false,
                )
                shot.write(info)
                RollEntry(shot, info)
            }

            for (paper in ContactSheetPaper.entries) {
                val outFile = File(workDir, "sheet_${paper.name}.jpg")
                val ok = ContactSheet.renderToFile(
                    context = context,
                    entries = entries,
                    catalog = null,
                    options = ContactSheetOptions(paper = paper, columns = 2, showNotes = true),
                    outFile = outFile,
                )
                assertTrue("Expected ContactSheet render for ${paper.name}", ok)
                val decoded = BitmapFactory.decodeFile(outFile.absolutePath)
                assertNotNull(decoded)
                assertEquals(ContactSheet.DEFAULT_CANVAS_WIDTH, decoded!!.width)
                decoded.recycle()
            }
        } finally {
            workDir.deleteRecursively()
        }
    }
}
