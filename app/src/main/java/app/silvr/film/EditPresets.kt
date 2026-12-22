package app.silvr.film

import app.silvr.R
import app.silvr.engine.NegsCatalog

/** Built-in darkroom recipe presets shared across the Editor and Batch Look sheets. */
data class EditPreset(
    val id: String,
    val label: String,
    val summary: String,
    val icon: Int,
    val transform: (Recipe, NegsCatalog) -> Recipe,
) {
    /** Applies this preset onto [target]; preserves exposure & warmth balances when [keepBalance] is true. */
    fun applyTo(target: Recipe, catalog: NegsCatalog, keepBalance: Boolean = false): Recipe {
        val next = transform(target, catalog)
        return if (!keepBalance) {
            next
        } else {
            next.copy(
                rating = target.rating,
                whiteBalance = target.whiteBalance,
                temperature = target.temperature,
                wbTint = target.wbTint,
                printWarmth = target.printWarmth,
                printTint = target.printTint,
            )
        }
    }

    /** Extracts a portable [UserRecipe] snapshot matching [current] with this preset applied. */
    fun toUserRecipe(current: Recipe, catalog: NegsCatalog): UserRecipe =
        UserRecipe(id = "preset-$id", name = label, recipe = transform(current, catalog))
}

val BUILT_IN_PRESETS = listOf(
    EditPreset(
        id = "warm_portrait",
        label = "Warm Portrait",
        summary = "Portra 400 · Warm +3 · Soft grain",
        icon = R.drawable.ic_wb_sunny,
    ) { r, c ->
        val id = if (c.profiles.containsKey("kodak_portra_400")) "kodak_portra_400" else r.film
        r.copy(film = id, paper = null, developmentTime = if (id != r.film) null else r.developmentTime, printWarmth = 3f, printTint = 0f, grain = 0.75f, halation = 0.6f)
    },
    EditPreset(
        id = "crisp_street",
        label = "Crisp Street",
        summary = "Ektar 100 · Cool -1 · Fine grain",
        icon = R.drawable.ic_tune,
    ) { r, c ->
        val id = if (c.profiles.containsKey("kodak_ektar_100")) "kodak_ektar_100" else r.film
        r.copy(film = id, paper = null, developmentTime = if (id != r.film) null else r.developmentTime, printWarmth = -1f, printTint = 0f, grain = 0.6f, halation = 0.4f)
    },
    EditPreset(
        id = "classic_mono",
        label = "Classic Mono",
        summary = "Monochrome stock · Balanced grain",
        icon = R.drawable.ic_filter_b_and_w,
    ) { r, c ->
        val bw = c.profiles.values.firstOrNull { !it.paper && it.bw }?.id ?: r.film
        r.copy(film = bw, paper = null, developmentTime = if (bw != r.film) null else r.developmentTime, grain = 1.0f, halation = 0.5f)
    },
    EditPreset(
        id = "soft_highlight",
        label = "Soft Highlight",
        summary = "Warm glow · Lifted halation",
        icon = R.drawable.ic_flare,
    ) { r, _ ->
        r.copy(grain = 0.85f, halation = 1.6f, printWarmth = 2f)
    },
)
