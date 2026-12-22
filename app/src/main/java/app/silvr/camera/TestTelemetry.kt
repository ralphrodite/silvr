package app.silvr.camera

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.storage.StorageManager
import java.io.File

/** Heat, battery and storage readings for the adb test logs (the video and RAW recording tests). */
internal class TestTelemetry(private val context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)

    /** PowerManager's thermal status (0 none … 6 shutdown), or -1 if unknown. */
    fun thermalStatus(): Int = power?.currentThermalStatus ?: -1

    /** Forecast thermal headroom 10 s ahead (1.0 is throttling), or null before Android 11. */
    fun headroom(): Float? = if (Build.VERSION.SDK_INT >= 30) power?.getThermalHeadroom(10) else null

    /**
     * Bytes the app can still write where [dir] lives (StorageManager's allocatable bytes, which
     * counts cache the system would clear), or the file system's usable space if that fails.
     */
    @SuppressLint("UsableSpace") // only the fallback, when StorageManager can't answer
    fun freeBytes(dir: File): Long {
        val storage = context.getSystemService(StorageManager::class.java)
        return runCatching { storage!!.getAllocatableBytes(storage.getUuidForPath(dir)) }.getOrElse { dir.usableSpace }
    }

    /** The battery's temperature in °C, or NaN if the system doesn't say. */
    fun batteryCelsius(): Float {
        val intent = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f
    }
}
