package com.ainscel.ainsmail.ui.settings

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.ainscel.ainsmail.data.prefs.AiPreferences
import com.ainscel.ainsmail.model.AI_AUTO_CLASSIFY_LIMIT_DEFAULT
import com.ainscel.ainsmail.model.AI_CONCURRENCY_DEFAULT
import com.ainscel.ainsmail.model.TokenUsageStats
import com.ainscel.ainsmail.security.SecretRead
import com.ainscel.ainsmail.ui.ShownTick
import com.ainscel.ainsmail.security.SecretStore
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class SecretsUiState(
    val loaded: Boolean = false,
    val loadFailed: Boolean = false,
    val apiKey: String = "",
    val model: String = SecretStore.DEFAULT_MODEL,
    val clientId: String = "",
    val revealKey: Boolean = false,
    val savedTick: Long = 0,
    val errorTick: Long = 0,
    val concurrency: Int = AI_CONCURRENCY_DEFAULT,
    val autoClassifyLimit: Int = AI_AUTO_CLASSIFY_LIMIT_DEFAULT,
    val tokenUsage: TokenUsageStats = TokenUsageStats(),
)

class SecretsViewModel(
    private val store: SecretStore,
    private val aiPrefs: AiPreferences,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    var state by mutableStateOf(
        SecretsUiState(
            concurrency = aiPrefs.concurrency.value,
            autoClassifyLimit = aiPrefs.autoClassifyLimit.value,
            tokenUsage = aiPrefs.tokenUsage.value,
        ),
    )
        private set

    private val shownSaved = ShownTick()
    private val shownError = ShownTick()

    fun claimSavedTick(tick: Long): Boolean = shownSaved.claim(tick)

    fun claimErrorTick(tick: Long): Boolean = shownError.claim(tick)

    init {
        viewModelScope.launch {
            val read = withContext(io) { store.read() }
            state = when (read) {
                is SecretRead.Ok -> state.copy(
                    loaded = true,
                    apiKey = read.secrets.deepSeekApiKey,
                    model = read.secrets.deepSeekModel,
                    clientId = read.secrets.googleClientId,
                )
                SecretRead.Missing -> state.copy(loaded = true)
                is SecretRead.Unreadable -> state.copy(loaded = true, loadFailed = true)
            }
        }
        viewModelScope.launch {
            aiPrefs.concurrency.collect { value ->
                if (state.concurrency != value) state = state.copy(concurrency = value)
            }
        }
        viewModelScope.launch {
            aiPrefs.autoClassifyLimit.collect { limit ->
                if (state.autoClassifyLimit != limit) state = state.copy(autoClassifyLimit = limit)
            }
        }
        viewModelScope.launch {
            aiPrefs.tokenUsage.collect { usage ->
                if (state.tokenUsage != usage) state = state.copy(tokenUsage = usage)
            }
        }
    }

    fun onEdit(edit: SecretsEdit) {
        when (edit) {
            is SecretsEdit.ApiKey -> state = state.copy(apiKey = edit.value)
            is SecretsEdit.Model -> state = state.copy(model = edit.value)
            is SecretsEdit.ClientId -> state = state.copy(clientId = edit.value)
            SecretsEdit.ToggleKey -> state = state.copy(revealKey = !state.revealKey)
            SecretsEdit.Save -> save()
            is SecretsEdit.Concurrency -> aiPrefs.setConcurrency(edit.value)
            is SecretsEdit.AutoClassifyLimit -> aiPrefs.setAutoClassifyLimit(edit.limit)
            SecretsEdit.ResetTokenUsage -> aiPrefs.resetTokenUsage()
        }
    }

    private fun save() {
        val current = state
        viewModelScope.launch {
            val read = withContext(io) {
                try {
                    store.write(
                        SecretStore.Secrets(
                            deepSeekApiKey = current.apiKey,
                            deepSeekModel = current.model,
                            googleClientId = current.clientId,
                        ),
                    )
                    store.read()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    SecretRead.Unreadable(error)
                }
            }
            state = when (read) {
                is SecretRead.Ok -> state.copy(
                    loaded = true,
                    loadFailed = false,
                    apiKey = read.secrets.deepSeekApiKey,
                    model = read.secrets.deepSeekModel,
                    clientId = read.secrets.googleClientId,
                    savedTick = state.savedTick + 1,
                )
                SecretRead.Missing -> state.copy(loadFailed = true, errorTick = state.errorTick + 1)
                is SecretRead.Unreadable -> state.copy(loadFailed = true, errorTick = state.errorTick + 1)
            }
        }
    }

    companion object {
        fun factory(store: SecretStore, aiPrefs: AiPreferences): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return SecretsViewModel(store, aiPrefs, Dispatchers.IO) as T
                }
            }
        }
    }
}

sealed interface SecretsEdit {
    data class ApiKey(val value: String) : SecretsEdit
    data class Model(val value: String) : SecretsEdit
    data class ClientId(val value: String) : SecretsEdit
    data object ToggleKey : SecretsEdit
    data object Save : SecretsEdit
    data class Concurrency(val value: Int) : SecretsEdit
    data class AutoClassifyLimit(val limit: Int) : SecretsEdit
    data object ResetTokenUsage : SecretsEdit
}
