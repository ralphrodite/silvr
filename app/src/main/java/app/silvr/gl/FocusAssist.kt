package app.silvr.gl

/** Optional tap-to-focus edge peaking overlay in the live viewfinder. */
enum class FocusAssistMode(
    val label: String,
    val showPeaking: Boolean,
) {
    Off("Off", showPeaking = false),
    Peaking("Peaking", showPeaking = true);

    fun next(): FocusAssistMode = entries[(ordinal + 1) % entries.size]
}
