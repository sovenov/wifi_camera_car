package local.videowifi.viewer

import android.content.Context
import android.content.pm.ActivityInfo

internal val PREVIEW_FPS_RANGE = 1..30

internal enum class Orientation(val label: String, val request: Int) {
    AUTO("Автоматически", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
    PORTRAIT("Вертикально", ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT),
    LANDSCAPE("Горизонтально", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE),
}

internal class Preferences(context: Context) {
    private val store = context.getSharedPreferences("viewer", Context.MODE_PRIVATE)

    var enabled
        get() = store.getBoolean("enabled", true)
        set(value) { store.edit().putBoolean("enabled", value).apply() }

    var keepConnection
        get() = store.getBoolean("keep_connection", true)
        set(value) { store.edit().putBoolean("keep_connection", value).apply() }

    var dark
        get() = store.getBoolean("dark", true)
        set(value) { store.edit().putBoolean("dark", value).apply() }

    var stretch
        get() = store.getBoolean("stretch", false)
        set(value) { store.edit().putBoolean("stretch", value).apply() }

    var showTechnicalDetails
        get() = store.getBoolean("show_technical_details", true)
        set(value) { store.edit().putBoolean("show_technical_details", value).apply() }

    var showSpeed
        get() = store.getBoolean("show_speed", false)
        set(value) { store.edit().putBoolean("show_speed", value).apply() }

    var fixedFps
        get() = store.getBoolean("fixed_fps", false)
        set(value) { store.edit().putBoolean("fixed_fps", value).apply() }

    var previewFps
        get() = store.getInt("preview_fps", 12).coerceIn(PREVIEW_FPS_RANGE)
        set(value) { store.edit().putInt("preview_fps", value.coerceIn(PREVIEW_FPS_RANGE)).apply() }

    val previewFpsLimit get() = if (fixedFps) previewFps else null

    var mirrorX
        get() = store.getBoolean("mirror_x", false)
        set(value) { store.edit().putBoolean("mirror_x", value).apply() }

    var mirrorY
        get() = store.getBoolean("mirror_y", false)
        set(value) { store.edit().putBoolean("mirror_y", value).apply() }

    var orientation
        get() = Orientation.entries.firstOrNull { it.name == store.getString("orientation", "") } ?: Orientation.AUTO
        set(value) { store.edit().putString("orientation", value.name).apply() }

    var camera
        get() = CameraRequest(
            CameraMode.entries.firstOrNull { it.name == store.getString("protocol", "") } ?: CameraMode.AUTO,
            store.getString("address", "").orEmpty(),
        )
        set(value) {
            store.edit().putString("protocol", value.mode.name).putString("address", value.address).apply()
        }
}
