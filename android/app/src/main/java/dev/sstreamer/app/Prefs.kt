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
) {
    val isComplete get() = url.isNotBlank() && token.isNotBlank()
}

class Prefs(private val context: Context) {
    private val urlKey = stringPreferencesKey("url")
    private val tokenKey = stringPreferencesKey("token")
    private val voiceKey = booleanPreferencesKey("voice_processing")
    private val modelKey = stringPreferencesKey("model_choice")

    val flow: Flow<Settings> = context.dataStore.data.map {
        Settings(
            it[urlKey].orEmpty(), it[tokenKey].orEmpty(), it[voiceKey] ?: false,
            ModelChoice.entries.firstOrNull { c -> c.name == it[modelKey] } ?: ModelChoice.PARAKEET,
        )
    }

    suspend fun save(settings: Settings) {
        context.dataStore.edit {
            it[urlKey] = settings.url.trim()
            it[tokenKey] = settings.token.trim()
            it[voiceKey] = settings.voiceProcessing
            it[modelKey] = settings.model.name
        }
    }
}
