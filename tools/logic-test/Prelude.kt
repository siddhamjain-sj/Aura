package dev.aura.assistant

// Minimal stand-ins for Android APIs so the Android-free sources can be
// exercised on a desktop JVM by tools/logic-test/run.sh.

class Context

class SharedPreferences {
    private val map = mutableMapOf<String, Any?>()

    fun getString(key: String, fallback: String?): String? = map[key] as? String ?: fallback
    fun getBoolean(key: String, fallback: Boolean): Boolean = map[key] as? Boolean ?: fallback
    fun getFloat(key: String, fallback: Float): Float = map[key] as? Float ?: fallback

    fun edit(): Editor = Editor(this)

    val all: Map<String, Any?> get() = map

    class Editor(private val prefs: SharedPreferences) {
        fun putString(key: String, value: String?): Editor {
            prefs.map[key] = value
            return this
        }

        fun putBoolean(key: String, value: Boolean): Editor {
            prefs.map[key] = value
            return this
        }

        fun remove(key: String): Editor {
            prefs.map.remove(key)
            return this
        }

        fun apply() = Unit
    }
}

const val MODE_PRIVATE = 0

object Manifest {
    const val permission = "test.permission"
}

object PackageManager {
    const val PERMISSION_GRANTED = 0
}

data class InstalledApp(val label: String, val packageName: String)

data class ToolResult(
    val spoken: String,
    val display: String = spoken,
    val triggersScan: Boolean = false,
    val needsPermission: String? = null
)

fun hasPermission(context: Context, permission: String): Boolean = true

// Shim for the Android-bound Agent so LocalBrain can be exercised here.
class Agent(private val context: Context) {
    fun shortcutFor(phrase: String): String? = null
    fun normalize(value: String): String = value.lowercase().trim()
    fun deviceStatus(): String = "Battery 80%. It is 9:00 AM."
}
