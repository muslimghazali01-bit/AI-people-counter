package com.peoplecounter.ai

import android.content.Context
import android.content.SharedPreferences

/**
 * Thread-safe SharedPreferences storage for calibration & auth settings.
 * Keeps UI slider drags completely lock-free and instantaneous.
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun load(): CalibrationSettings {
        synchronized(lock) {
            val d = CalibrationSettings()
            return CalibrationSettings(
                lineOrientation = prefs.getString("line_orientation", d.lineOrientation) ?: d.lineOrientation,
                linePosPct = prefs.getInt("line_pos_pct", d.linePosPct),
                invertDirection = prefs.getBoolean("invert_direction", d.invertDirection),
                roiTopPct = prefs.getInt("roi_top_pct", d.roiTopPct),
                roiBottomPct = prefs.getInt("roi_bottom_pct", d.roiBottomPct),
                roiLeftPct = prefs.getInt("roi_left_pct", d.roiLeftPct),
                roiRightPct = prefs.getInt("roi_right_pct", d.roiRightPct),
                showBoxes = prefs.getBoolean("show_boxes", d.showBoxes),
                showRoi = prefs.getBoolean("show_roi", d.showRoi),
                confidenceThreshold = prefs.getFloat("confidence_threshold", d.confidenceThreshold),
                cameraZoom = prefs.getFloat("camera_zoom", d.cameraZoom),
                useFrontCamera = prefs.getBoolean("use_front_camera", d.useFrontCamera),
                maxCapacity = prefs.getInt("max_capacity", d.maxCapacity),
                webServerEnabled = prefs.getBoolean("web_server_enabled", d.webServerEnabled),
                webPort = prefs.getInt("web_port", d.webPort),
                webUsername = prefs.getString("web_username", d.webUsername) ?: d.webUsername,
                webPassword = prefs.getString("web_password", d.webPassword) ?: d.webPassword,
                viewerUsername = prefs.getString("viewer_username", d.viewerUsername) ?: d.viewerUsername,
                viewerPassword = prefs.getString("viewer_password", d.viewerPassword) ?: d.viewerPassword
            ).sanitized()
        }
    }

    fun save(settings: CalibrationSettings): CalibrationSettings {
        val clean = settings.sanitized()
        synchronized(lock) {
            prefs.edit()
                .putString("line_orientation", clean.lineOrientation)
                .putInt("line_pos_pct", clean.linePosPct)
                .putBoolean("invert_direction", clean.invertDirection)
                .putInt("roi_top_pct", clean.roiTopPct)
                .putInt("roi_bottom_pct", clean.roiBottomPct)
                .putInt("roi_left_pct", clean.roiLeftPct)
                .putInt("roi_right_pct", clean.roiRightPct)
                .putBoolean("show_boxes", clean.showBoxes)
                .putBoolean("show_roi", clean.showRoi)
                .putFloat("confidence_threshold", clean.confidenceThreshold)
                .putFloat("camera_zoom", clean.cameraZoom)
                .putBoolean("use_front_camera", clean.useFrontCamera)
                .putInt("max_capacity", clean.maxCapacity)
                .putBoolean("web_server_enabled", clean.webServerEnabled)
                .putInt("web_port", clean.webPort)
                .putString("web_username", clean.webUsername)
                .putString("web_password", clean.webPassword)
                .putString("viewer_username", clean.viewerUsername)
                .putString("viewer_password", clean.viewerPassword)
                .apply()
        }
        return clean
    }

    companion object {
        private const val PREFS_NAME = "smart_people_settings"
    }
}
