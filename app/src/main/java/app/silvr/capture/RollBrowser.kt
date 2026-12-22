package app.silvr.capture

import app.silvr.film.UserRecipe

/** Filter chips for the Visual Film Roll Grid (docs/plan-video-mode.md Step 3). */
enum class RollFilter(val label: String) {
    All("ALL"),
    Favorites("FAVORITES"),
    Clips("CLIPS"),
    RawHdr("RAW HDR"),
    Film("FILM"),
}

/** One editable/browsable frame on the film roll alongside its persisted metadata. */
data class RollEntry(
    val shot: Shot,
    val info: ShotInfo,
    val modifiedAt: Long = 0L,
    val hasRaw: Boolean = false,
) {
    val isHdr: Boolean get() = info.rawGainEv > 0f || info.brackets.isNotEmpty()
    val filmId: String get() = info.recipe.film

    /** A video clip (developing, failed or developed) rather than a photo. */
    val isClip: Boolean get() = info.clip != null
}

/** Pure-Kotlin roll loading, filtering, and batch-look helpers. */
object RollBrowser {
    /**
     * [shot] as a roll entry; null without info, or for a photo with no image to develop. A clip
     * stays whatever is left of it: a developed clip has deleted its RAW frames, and a failed one
     * keeps them for Retry, so neither has a [Shot.source].
     */
    fun loadEntry(shot: Shot): RollEntry? {
        val info = shot.read() ?: return null
        if (shot.source == null && info.clip == null) return null
        return RollEntry(shot, info, modifiedAt = shot.modifiedAt, hasRaw = shot.hasRaw)
    }

    fun loadEntries(roll: Roll): List<RollEntry> = roll.shots().mapNotNull(::loadEntry)

    /**
     * Most recently modified photo (>2 s after capture), falling back to [currentShotId] or newest.
     * Clips are left out: a clip's record changes as it develops, and a look can't come from one.
     */
    fun findLastEdited(entries: List<RollEntry>, currentShotId: String): RollEntry? {
        val photos = photosOnly(entries)
        return photos.filter { it.modifiedAt > it.info.takenAt + 2000L }
            .maxByOrNull { it.modifiedAt }
            ?: photos.firstOrNull { it.shot.id == currentShotId }
            ?: photos.firstOrNull()
    }

    fun filterEntries(
        entries: List<RollEntry>,
        filter: RollFilter,
        filmId: String? = null,
    ): List<RollEntry> = entries.filter { entry ->
        when (filter) {
            RollFilter.All -> true
            RollFilter.Favorites -> entry.info.favorite
            RollFilter.Clips -> entry.isClip
            RollFilter.RawHdr -> !entry.isClip && entry.isHdr
            RollFilter.Film -> filmId == null || entry.filmId == filmId
        }
    }

    /** The clips among [entries], in order: the roll grid's Clips tab. */
    fun filterClips(entries: List<RollEntry>): List<RollEntry> = entries.filter { it.isClip }

    /** The photos among [entries], in order: what Apply look and Contact sheet work on. */
    fun photosOnly(entries: List<RollEntry>): List<RollEntry> = entries.filterNot { it.isClip }

    /** Distinct film stock ids present in [entries], ordered by most recent appearance. */
    fun distinctFilmIds(entries: List<RollEntry>): List<String> =
        entries.map { it.filmId }.distinct()

    /**
     * Stamps [look] onto each shot in [targets] while preserving every shot's own framing
     * (`aspect`, `straighten`, `zoom`), `fromCameraJpeg`, and capture metadata. Returns shots
     * that were successfully updated and are ready to re-develop. Clips are skipped: a clip is
     * never developed again, so a look can't reach it.
     */
    fun applyLookToShots(targets: List<Shot>, look: UserRecipe): List<Shot> {
        val updated = ArrayList<Shot>(targets.size)
        for (shot in targets) {
            if (shot.source == null || shot.isClip) continue
            shot.update { it.copy(recipe = look.applyLookTo(it.recipe), error = null, needsDevelop = true) } ?: continue
            updated += shot
        }
        return updated
    }
}
