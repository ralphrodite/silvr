package app.silvr.sound

/**
 * Optional drop-in recordings for each film camera's shutter and wind.
 *
 * Silvr ships without bundled proprietary shutter recordings. When uncompressed 48 kHz 16-bit mono
 * WAV files matching [file] are placed under `app/src/main/assets/sounds/` (for example
 * `sounds/shutter_slr_whole.wav`), [ShutterSounds] loads and plays them automatically; otherwise
 * shutter releases fall back to Android's system shutter sound while retaining each format's
 * mechanical haptic pattern ([ShutterFeel]).
 */
enum class ShutterRecording(
    val kind: ShutterKind,
    val clip: ShutterClip,
    /** Expected asset base name under `assets/sounds/` without `.wav`. */
    val file: String,
) {
    SubminiatureWhole(ShutterKind.Subminiature, ShutterClip.Whole, "shutter_sub_whole"),
    SubminiatureOpen(ShutterKind.Subminiature, ShutterClip.Open, "shutter_sub_open"),
    SubminiatureClose(ShutterKind.Subminiature, ShutterClip.Close, "shutter_sub_close"),
    SubminiatureWind(ShutterKind.Subminiature, ShutterClip.Wind, "shutter_sub_wind"),
    LeafWhole(ShutterKind.LeafCompact, ShutterClip.Whole, "shutter_leaf_whole"),
    LeafOpen(ShutterKind.LeafCompact, ShutterClip.Open, "shutter_leaf_open"),
    LeafClose(ShutterKind.LeafCompact, ShutterClip.Close, "shutter_leaf_close"),
    LeafWind(ShutterKind.LeafCompact, ShutterClip.Wind, "shutter_leaf_wind"),
    SlrWhole(ShutterKind.FocalPlaneSlr, ShutterClip.Whole, "shutter_slr_whole"),
    SlrOpen(ShutterKind.FocalPlaneSlr, ShutterClip.Open, "shutter_slr_open"),
    SlrClose(ShutterKind.FocalPlaneSlr, ShutterClip.Close, "shutter_slr_close"),
    SlrWind(ShutterKind.FocalPlaneSlr, ShutterClip.Wind, "shutter_slr_wind"),
    MediumWhole(ShutterKind.MediumFormatSlr, ShutterClip.Whole, "shutter_medium_whole"),
    MediumOpen(ShutterKind.MediumFormatSlr, ShutterClip.Open, "shutter_medium_open"),
    MediumClose(ShutterKind.MediumFormatSlr, ShutterClip.Close, "shutter_medium_close"),
    MediumWind(ShutterKind.MediumFormatSlr, ShutterClip.Wind, "shutter_medium_wind"),
    LargeWhole(ShutterKind.LargeFormatLeaf, ShutterClip.Whole, "shutter_large_whole"),
    LargeOpen(ShutterKind.LargeFormatLeaf, ShutterClip.Open, "shutter_large_open"),
    LargeClose(ShutterKind.LargeFormatLeaf, ShutterClip.Close, "shutter_large_close"),
    ;

    val assetPath: String get() = "$ASSET_DIR/$file.wav"

    companion object {
        const val ASSET_DIR = "sounds"

        fun of(kind: ShutterKind, clip: ShutterClip): ShutterRecording? =
            entries.firstOrNull { it.kind == kind && it.clip == clip }
    }
}
