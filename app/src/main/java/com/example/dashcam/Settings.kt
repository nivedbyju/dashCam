package com.example.dashcam

import android.content.Context
import androidx.preference.PreferenceManager

/** Typed access to the values saved by the Settings screen (keys match res/xml/preferences.xml). */
class Settings(ctx: Context) {
    private val p = PreferenceManager.getDefaultSharedPreferences(ctx.applicationContext)

    private fun str(k: String, d: String) = p.getString(k, d) ?: d
    private fun int(k: String, d: Int) = str(k, d.toString()).toIntOrNull() ?: d

    val cameraMode get() = str("camera_mode", "both")      // both | back | front
    val resolution get() = str("resolution", "FHD")        // UHD | FHD | HD | SD
    val fps get() = int("fps", 30)
    val bitrateMbps get() = int("bitrate", 0)              // 0 = auto
    val audio get() = p.getBoolean("audio", true)

    val storageMode get() = str("storage", "auto")         // auto | internal
    val capGb get() = int("cap_gb", 20)
    val segmentMinutes get() = int("segment_min", 3)
    val onPowerLost get() = str("power_lost", "keep")   // keep | stop | parking
    val parkingContinuous get() = p.getBoolean("parking_continuous", false)
    val keepScreen get() = str("keep_screen", "bright")   // off | dim | bright
    val stopAfterClip get() = str("after_clip", "continue") == "stop"

    val overlayTime get() = p.getBoolean("overlay_time", true)
    val overlaySpeed get() = p.getBoolean("overlay_speed", true)
    val overlayCoords get() = p.getBoolean("overlay_coords", false)
    val speedUnit get() = str("speed_unit", "kmh")
    val overlayText get() = str("overlay_text", "")
    val overlayTop get() = str("overlay_pos", "bottom") == "top"
    val anyOverlay get() = overlayTime || overlaySpeed || overlayCoords || overlayText.isNotBlank()

    val impactEnabled get() = p.getBoolean("impact_enabled", true)
    val impactG get() = p.getInt("impact_x10", 25) / 10f
    val autoStart get() = p.getBoolean("auto_start", false)

    val parkingAuto get() = p.getBoolean("parking_auto", false)
    val parkingAutoMinutes get() = int("parking_auto_min", 10)
    val parkingG get() = p.getInt("parking_x10", 3) / 10f
    val parkingRecordSec get() = int("parking_record_sec", 30)
}
