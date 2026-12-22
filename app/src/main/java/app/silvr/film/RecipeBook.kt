package app.silvr.film

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Named look saved by the user or imported via Silvr's recipe JSON format. */
data class UserRecipe(
    val id: String,
    val name: String,
    val recipe: Recipe,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    /**
     * Applies this look's colour, tone, grain, halation, paper, and border settings onto [target]
     * while preserving [target]'s per-shot framing ([Recipe.aspect], [Recipe.straighten], [Recipe.zoom])
     * and RAW/JPEG capture choice ([Recipe.fromCameraJpeg]).
     */
    fun applyLookTo(target: Recipe): Recipe = target.copy(
        film = recipe.film,
        paper = recipe.paper,
        rating = recipe.rating,
        whiteBalance = recipe.whiteBalance,
        temperature = recipe.temperature,
        wbTint = recipe.wbTint,
        printWarmth = recipe.printWarmth,
        printTint = recipe.printTint,
        grain = recipe.grain,
        halation = recipe.halation,
        border = if (recipe.border.fits(target.aspect)) recipe.border else Border.None,
        format = recipe.format,
        colorFilter = recipe.colorFilter,
        developmentTime = recipe.developmentTime,
        halationBoostEv = recipe.halationBoostEv,
        preflashExposure = recipe.preflashExposure,
        diffusion = recipe.diffusion,
        developerExhaustion = recipe.developerExhaustion,
        sharpen = recipe.sharpen,
        lensFalloff = recipe.lensFalloff,
        reciprocityFailure = recipe.reciprocityFailure,
        obliqueHalation = recipe.obliqueHalation,
        callierEffect = recipe.callierEffect,
    )

    fun toStorageJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("createdAtMs", createdAtMs)
        .put("recipe", recipe.toJson())

    companion object {
        fun fromStorageJson(o: JSONObject): UserRecipe = UserRecipe(
            id = o.optNonNullString("id").ifBlank { UUID.randomUUID().toString() },
            name = RecipeCodec.sanitizeName(o.optNonNullString("name")),
            recipe = Recipe.fromJson(o.getJSONObject("recipe")),
            createdAtMs = o.optLong("createdAtMs", 0L),
        )
    }
}

private fun JSONObject.optNonNullString(key: String): String =
    if (isNull(key)) "" else optString(key)

/** Portable JSON serializer for sharing Silvr recipes through the system clipboard or files. */
object RecipeCodec {
    private const val FORMAT_VERSION = 1
    const val MAX_NAME_LENGTH = 32

    fun sanitizeName(raw: String?, fallback: String = "Custom Look"): String {
        val cleaned = raw.orEmpty().trim().replace(Regex("\\s+"), " ")
        return (if (cleaned.isEmpty()) fallback else cleaned).take(MAX_NAME_LENGTH)
    }

    fun encode(userRecipe: UserRecipe): String = JSONObject()
        .put("silvr_recipe", FORMAT_VERSION)
        .put("name", sanitizeName(userRecipe.name))
        .put("recipe", userRecipe.recipe.toJson())
        .toString(2)

    fun decode(
        raw: String,
        validFilms: Set<String>? = null,
        validPapers: Set<String>? = null,
    ): Result<UserRecipe> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Clipboard is empty" }
        val root = JSONObject(trimmed)

        val (name, recipeJson) = when {
            root.has("recipe") -> {
                val inner = root.optJSONObject("recipe")
                    ?: throw IllegalArgumentException("Recipe JSON is malformed")
                sanitizeName(root.optNonNullString("name"), fallback = "Imported Look") to inner
            }
            root.optNonNullString("film").trim().isNotEmpty() -> {
                val rootFilm = root.optNonNullString("film").trim()
                sanitizeName(root.optNonNullString("name"), fallback = rootFilm) to root
            }
            else -> throw IllegalArgumentException("Not a valid Silvr recipe")
        }

        val film = recipeJson.optNonNullString("film").trim()
        require(film.isNotEmpty()) { "Recipe is missing a film stock" }
        if (validFilms != null) {
            require(film in validFilms) { "Unknown film stock \"$film\"" }
        }

        val parsed = Recipe.fromJson(recipeJson)
        val sanitizedPaper = parsed.paper?.takeIf { p -> validPapers == null || p in validPapers }
        val recipe = if (sanitizedPaper != parsed.paper) parsed.copy(paper = sanitizedPaper) else parsed
        UserRecipe(
            id = UUID.randomUUID().toString(),
            name = name,
            recipe = recipe,
        )
    }
}

/**
 * Atomic file-backed library of saved [UserRecipe] looks in app storage (`recipes.json`).
 * Keeps newest/recently updated names first and enforces case-insensitive unique names.
 */
class RecipeBookStore(private val file: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "recipes.json"))

    private val lock = Any()
    private val _recipes = MutableStateFlow(load())
    val recipes: StateFlow<List<UserRecipe>> = _recipes.asStateFlow()

    fun save(name: String, recipe: Recipe): UserRecipe = synchronized(lock) {
        val cleanName = RecipeCodec.sanitizeName(name)
        val entry = UserRecipe(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            recipe = recipe,
        )
        val next = listOf(entry) + _recipes.value.filterNot { it.name.equals(cleanName, ignoreCase = true) }
        persist(next)
        _recipes.value = next
        entry
    }

    fun delete(id: String) {
        synchronized(lock) {
            val next = _recipes.value.filterNot { it.id == id }
            if (next.size == _recipes.value.size) return@synchronized
            persist(next)
            _recipes.value = next
        }
    }

    private fun load(): List<UserRecipe> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(file.readText())
            buildList {
                for (i in 0 until array.length()) {
                    runCatching { add(UserRecipe.fromStorageJson(array.getJSONObject(i))) }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persist(list: List<UserRecipe>) {
        file.parentFile?.mkdirs()
        val array = JSONArray()
        list.forEach { array.put(it.toStorageJson()) }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(array.toString(2))
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }
}
