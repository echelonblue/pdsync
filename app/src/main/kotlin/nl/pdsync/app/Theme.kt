package nl.pdsync.app

import android.app.UiModeManager
import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

enum class ThemeChoice(val label: String, val nightMode: Int) {
    SYSTEM("System", UiModeManager.MODE_NIGHT_AUTO),
    DAY("Day", UiModeManager.MODE_NIGHT_NO),
    NIGHT("Night", UiModeManager.MODE_NIGHT_YES),
}

// Its own file: signing out clears the sync settings, not the look of the app.
private fun Context.uiPrefs() = getSharedPreferences("ui", Context.MODE_PRIVATE)

var Context.themeChoice: ThemeChoice
    get() = ThemeChoice.entries.firstOrNull { it.name == uiPrefs().getString("theme", null) } ?: ThemeChoice.SYSTEM
    set(value) {
        uiPrefs().edit().putString("theme", value.name).apply()
        // Android applies and remembers this for the whole app, system dialogs and splash screen included.
        getSystemService(UiModeManager::class.java).setApplicationNightMode(value.nightMode)
    }

/** True black, so that an AMOLED screen switches those pixels off. Cards and dialogs stay just visible. */
private val night = darkColorScheme(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0A0A0A),
    surfaceContainer = Color(0xFF0E0E0E),
    surfaceContainerHigh = Color(0xFF141414),
    surfaceContainerHighest = Color(0xFF1A1A1A),
)

@Composable
fun PDSyncTheme(content: @Composable () -> Unit) {
    MaterialTheme(if (isSystemInDarkTheme()) night else lightColorScheme(), content = content)
}
