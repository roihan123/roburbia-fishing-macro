package com.roihan123.roburbiamacro.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Kotlin screen rectangle (pixel coordinates in current display orientation).
 */
data class IntRect(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
) {
    val right: Int get() = x + w
    val bottom: Int get() = y + h
    val centerX: Float get() = x + w * 0.5f
    val centerY: Float get() = y + h * 0.5f
    val isValid: Boolean get() = w >= 10 && h >= 10

    fun toJson(): JSONArray = JSONArray().apply {
        put(x); put(y); put(w); put(h)
    }

    companion object {
        fun fromJson(arr: JSONArray?): IntRect? {
            if (arr == null || arr.length() < 4) return null
            val r = IntRect(arr.optInt(0), arr.optInt(1), arr.optInt(2), arr.optInt(3))
            return if (r.isValid) r else null
        }
    }
}

enum class InputBackend(val id: String, val displayName: String) {
    ACCESSIBILITY("accessibility", "Accessibility (Zero Setup)"),
    SHIZUKU("shizuku", "Shizuku (60 Hz Pro)");

    companion object {
        fun fromId(id: String?): InputBackend =
            entries.firstOrNull { it.id == id } ?: ACCESSIBILITY
    }
}

enum class CalibrationTarget(val title: String, val hint: String) {
    BUTTON("Action Button", "Drag a box around the circular CAST / REEL IN / HOOK! button"),
    BAR("Fish Water Bar", "Hook 1 fish so FISH ON! appears, then box the blue water bar"),
    CAST_BAR("Cast Power Bar", "Hold cast so the green→orange bar appears, then box it"),
    CATCH_CARD("Catch Card (Optional)", "Box the catch result card (or leave Auto)");
}

data class MacroConfig(
    val buttonRect: IntRect? = null,
    val barRect: IntRect? = null,
    val castBarRect: IntRect? = null,
    val catchCardRect: IntRect? = null,
    val inputBackend: InputBackend = InputBackend.ACCESSIBILITY,
    val castHoldSec: Float = 1.10f,
    val castTargetPct: Float = 0.95f,
    val postCatchDelaySec: Float = 1.6f,
    val biteTimeoutSec: Float = 35.0f,
    val kdBar: Float = 0.14f,
    val kdFish: Float = 0.07f,
    val gravityBias: Float = 0.012f,
    val requireRobloxFocus: Boolean = true,
    val oledDimmer: Boolean = false,
    val darkTheme: Boolean = true,
    val accentHex: String = "#3b82f6",
    val discordWebhookUrl: String = "",
    val discordSendCatches: Boolean = true,
    val discordHourlySummary: Boolean = true,
    val discordDisconnectAlert: Boolean = true,
    val saveLocalPhotos: Boolean = false,
    val maxLocalPhotos: Int = 100,
) {
    val isCalibrated: Boolean
        get() = buttonRect != null && barRect != null

    fun toJsonString(): String = JSONObject().apply {
        buttonRect?.let { put("button_rect", it.toJson()) }
        barRect?.let { put("bar_rect", it.toJson()) }
        castBarRect?.let { put("cast_bar_rect", it.toJson()) }
        catchCardRect?.let { put("catch_card_rect", it.toJson()) }
        put("input_backend", inputBackend.id)
        put("cast_hold_sec", castHoldSec.toDouble())
        put("cast_target_pct", castTargetPct.toDouble())
        put("post_catch_delay_sec", postCatchDelaySec.toDouble())
        put("bite_timeout_sec", biteTimeoutSec.toDouble())
        put("kd_bar", kdBar.toDouble())
        put("kd_fish", kdFish.toDouble())
        put("gravity_bias", gravityBias.toDouble())
        put("require_roblox_focus", requireRobloxFocus)
        put("oled_dimmer", oledDimmer)
        put("dark_theme", darkTheme)
        put("accent_hex", accentHex)
        put("discord_webhook_url", discordWebhookUrl)
        put("discord_send_catches", discordSendCatches)
        put("discord_hourly_summary", discordHourlySummary)
        put("discord_disconnect_alert", discordDisconnectAlert)
        put("save_local_photos", saveLocalPhotos)
        put("max_local_photos", maxLocalPhotos)
    }.toString()

    companion object {
        private const val PREFS_NAME = "roburbia_macro_prefs"
        private const val KEY_CONFIG_JSON = "config_json"

        fun fromJsonString(raw: String?): MacroConfig {
            if (raw.isNullOrBlank()) return MacroConfig()
            return try {
                val obj = JSONObject(raw)
                MacroConfig(
                    buttonRect = IntRect.fromJson(obj.optJSONArray("button_rect")),
                    barRect = IntRect.fromJson(obj.optJSONArray("bar_rect")),
                    castBarRect = IntRect.fromJson(obj.optJSONArray("cast_bar_rect")),
                    catchCardRect = IntRect.fromJson(obj.optJSONArray("catch_card_rect")),
                    inputBackend = InputBackend.fromId(obj.optString("input_backend", "accessibility")),
                    castHoldSec = obj.optDouble("cast_hold_sec", 1.10).toFloat(),
                    castTargetPct = obj.optDouble("cast_target_pct", 0.95).toFloat(),
                    postCatchDelaySec = obj.optDouble("post_catch_delay_sec", 1.6).toFloat(),
                    biteTimeoutSec = obj.optDouble("bite_timeout_sec", 35.0).toFloat(),
                    kdBar = obj.optDouble("kd_bar", 0.14).toFloat(),
                    kdFish = obj.optDouble("kd_fish", 0.07).toFloat(),
                    gravityBias = obj.optDouble("gravity_bias", 0.012).toFloat(),
                    requireRobloxFocus = obj.optBoolean("require_roblox_focus", true),
                    oledDimmer = obj.optBoolean("oled_dimmer", false),
                    darkTheme = obj.optBoolean("dark_theme", true),
                    accentHex = obj.optString("accent_hex", "#3b82f6"),
                    discordWebhookUrl = obj.optString("discord_webhook_url", ""),
                    discordSendCatches = obj.optBoolean("discord_send_catches", true),
                    discordHourlySummary = obj.optBoolean("discord_hourly_summary", true),
                    discordDisconnectAlert = obj.optBoolean("discord_disconnect_alert", true),
                    saveLocalPhotos = obj.optBoolean("save_local_photos", false),
                    maxLocalPhotos = obj.optInt("max_local_photos", 100),
                )
            } catch (_: Exception) {
                MacroConfig()
            }
        }

        fun load(context: Context): MacroConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return fromJsonString(prefs.getString(KEY_CONFIG_JSON, null))
        }

        fun save(context: Context, config: MacroConfig) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_CONFIG_JSON, config.toJsonString()).apply()
        }
    }
}

data class MacroSnapshot(
    val state: String = "PAUSED",
    val detail: String = "Calibrate Action Button & Fish Bar, then tap Play.",
    val buttonLabel: String = "NONE",
    val running: Boolean = false,
    val holdingTouch: Boolean = false,
    val activeBackend: String = "Accessibility",
    val casts: Int = 0,
    val hooks: Int = 0,
    val catches: Int = 0,
    val misses: Int = 0,
    val hourlyRate: Float = 0f,
    val fps: Float = 0f,
    val telemetryStatus: String = "Logs ready",
)
