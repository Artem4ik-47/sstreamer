package dev.sstreamer.app

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("settings")

/** Which recognition model(s) the server should run for a session. */
enum class ModelChoice(val label: String, val models: List<String>) {
    PARAKEET("Parakeet", listOf("parakeet")),
    WHISPER("Whisper", listOf("whisper")),
    BOTH("Both", listOf("parakeet", "whisper")),
}

/** voiceProcessing = echo cancellation + noise suppression. Off by default so audio playing
 *  from the phone itself (video, music) is not removed as "echo". */
data class Settings(
    val url: String = "",
    val token: String = "",
    val voiceProcessing: Boolean = false,
    val model: ModelChoice = ModelChoice.PARAKEET,
    /** Shown in the Recordings list and to PCs watching this phone; blank = the phone's model name. */
    val deviceName: String = "",
) {
    val isComplete get() = url.isNotBlank() && token.isNotBlank()
}

const val DEVICE_NAME_MAX = 40

class Prefs(private val context: Context) {
    private val urlKey = stringPreferencesKey("url")
    private val tokenKey = stringPreferencesKey("token")
    private val voiceKey = booleanPreferencesKey("voice_processing")
    private val modelKey = stringPreferencesKey("model_choice")
    private val nameKey = stringPreferencesKey("device_name")

    val flow: Flow<Settings> = context.dataStore.data.map {
        Settings(
            it[urlKey].orEmpty(), it[tokenKey].orEmpty(), it[voiceKey] ?: false,
            ModelChoice.entries.firstOrNull { c -> c.name == it[modelKey] } ?: ModelChoice.PARAKEET,
            deviceName = it[nameKey].orEmpty(),
        )
    }

    suspend fun save(settings: Settings) {
        context.dataStore.edit {
            it[urlKey] = settings.url.trim()
            it[tokenKey] = settings.token.trim()
            it[voiceKey] = settings.voiceProcessing
            it[modelKey] = settings.model.name
            it[nameKey] = settings.deviceName.trim().take(DEVICE_NAME_MAX)
        }
    }
}
