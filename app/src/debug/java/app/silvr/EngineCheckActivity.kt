package app.silvr

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import app.silvr.engine.NegsEngine
import app.silvr.ui.SilvrTheme
import app.silvr.ui.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Debug builds only: the Phase 2 engine check, driven from adb.
 *
 *   adb shell am start -n app.silvr/.EngineCheckActivity [--es input <path>] [--es film <id>] [--es paper <id>]
 *
 * Starts the engine, reads its catalog, develops the input three ways (first render, warm
 * render, quick slider-drag preview), saves the full-size JPEG and logs each step with the
 * tag EngineCheck. The engine is left running so its peak memory can be read afterwards.
 */
class EngineCheckActivity : ComponentActivity() {
    private val lines = mutableStateListOf<String>()
    private lateinit var engine: NegsEngine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = NegsEngine(applicationContext)
        setContent {
            SilvrTheme {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(Space.x6).verticalScroll(rememberScrollState())) {
                    Text("Engine check", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                    lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(top = Space.x2)) }
                }
            }
        }
        val dir = File(filesDir, "check").apply { mkdirs() }
        val input = intent.getStringExtra("input")?.let(::File)
            ?: dir.listFiles()?.firstOrNull { it.name.startsWith("input") }
        val film = intent.getStringExtra("film") ?: "kodak_portra_400"
        val paper = intent.getStringExtra("paper") ?: app.silvr.engine.NegsCatalog.DEFAULT_PAPER
        // e.g. --es params '{"io":{"photo_long_side_px":4096}}' to develop a small photo at phone size.
        val params = intent.getStringExtra("params")?.let { org.json.JSONObject(it) } ?: org.json.JSONObject()
        lifecycleScope.launch { run(dir, input, film, paper, params) }
    }

    private fun log(text: String) {
        Log.i(TAG, text)
        lines += text
    }

    private suspend fun <T> timed(label: String, block: suspend () -> T): T {
        val start = SystemClock.elapsedRealtime()
        val result = block()
        log("$label: ${SystemClock.elapsedRealtime() - start} ms")
        return result
    }

    private suspend fun run(dir: File, input: File?, film: String, paper: String, params: org.json.JSONObject) {
        try {
            log("engine binary: ${engine.executable} (${if (engine.available) "${engine.executable.length() / 1_000_000} MB" else "missing"})")
            val data = timed("unpack data") { withContext(Dispatchers.IO) { engine.dataDir } }
            log("data: ${data.walkTopDown().filter { it.isFile }.sumOf { it.length() } / 1_000_000} MB")
            val catalog = timed("start + catalog") { engine.catalog() }
            log("profiles: ${catalog.getJSONArray("profiles").length()}, protocol ${catalog.optInt("protocol")}")
            if (input == null || !input.exists()) {
                log("no input: push one to files/check/input.<ext> or pass --es input <path>")
                return
            }
            log("input: ${input.name} (${input.length() / 1_000_000} MB), $film on $paper, params $params")
            val first = timed("first render") { engine.render(input, film, paper, params) }
            log("  backend ${first.backend}, working ${first.outputWidth}×${first.outputHeight}, preview ${first.width}×${first.height}, engine ${first.elapsedMs.toInt()} ms, raw ${first.raw}")
            val brighter = org.json.JSONObject(params.toString())
            val camera = org.json.JSONObject((params.optJSONObject("camera") ?: org.json.JSONObject()).toString())
            brighter.put("camera", camera.put("exposure_compensation_ev", camera.optDouble("exposure_compensation_ev", 0.0) + 0.3))
            val warm = timed("warm render (exposure +0.3)") { engine.render(input, film, paper, brighter) }
            log("  engine ${warm.elapsedMs.toInt()} ms")
            val out = File(dir, "out.jpg")
            timed("save full-size JPEG") { engine.save(warm.id, out) }
            log("saved ${out.name}: ${out.length() / 1000} KB")
            val quick = timed("slider preview (scale 0.25)") { engine.render(input, film, paper, brighter, interactiveScale = 0.25f, preview = File(engine.scratch, "quick.rgba")) }
            log("  preview ${quick.width}×${quick.height}, engine ${quick.elapsedMs.toInt()} ms")
            withContext(Dispatchers.IO) { NegsEngine.readPreview(warm.previewPath, warm.width, warm.height) }.recycle()
            log("DONE")
        } catch (e: Exception) {
            log("FAILED: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "EngineCheck"
    }
}
