package app.silvr

import app.silvr.engine.NegsCatalog
import org.json.JSONObject
import java.io.File

/** A small negs catalog: a colour negative, a slide, a B&W film without a paper, and a paper. */
object TestCatalog {
    val json: JSONObject = JSONObject(
        """
        {"profiles": [
          {"id": "kodak_portra_400", "name": "Kodak Portra 400", "paper": false, "positive": false, "bw": false,
           "target_print": "kodak_portra_endura", "grain": {"rms_granularity": [1.0, 2.0, 3.0], "uniformity": [0.97, 0.97, 0.97]},
           "halation": {"halation_strength": [0.015, 0.005, 0.0], "halation_first_sigma_um": [65.0, 65.0, 65.0]}},
          {"id": "kodak_ektachrome_100", "name": "Kodak Ektachrome 100", "paper": false, "positive": true, "bw": false,
           "target_print": null, "grain": {"rms_granularity": [0.5, 0.5, 0.5]}},
          {"id": "kodak_vision3_500t", "name": "Kodak Vision3 500T", "paper": false, "positive": false, "bw": false,
           "target_print": "kodak_2383"},
          {"id": "ilford_hp5_plus", "name": "Ilford HP5 Plus", "paper": false, "positive": false, "bw": true, "target_print": null,
           "development_times": [6.5, 9.5, 14.0], "grain": {"rms_granularity": [15.0, 15.0, 15.0], "uniformity": [0.6, 0.6, 0.6]}},
          {"id": "kodak_portra_endura", "name": "Kodak Professional Portra Endura", "paper": true, "positive": false, "bw": false},
          {"id": "kodak_2383", "name": "Kodak Vision Color Print 2383", "paper": true, "positive": false, "bw": false}
        ]}
        """.trimIndent(),
    )

    fun catalog(dataDir: File? = null) = NegsCatalog(json, dataDir)
}
