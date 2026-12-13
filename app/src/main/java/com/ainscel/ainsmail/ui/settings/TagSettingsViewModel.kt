package com.ainscel.ainsmail.ui.settings

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.ManualTagAddOutcome
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TagWord
import com.ainscel.ainsmail.ui.ShownTick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** 标签管理页与本地库的轻量端口，不把 Room / DAO 泄漏进 UI 包。 */
class TagSettingsPort(
    val observeCatalog: () -> Flow<TagCatalog>,
    val ensureSeeded: suspend () -> Unit,
    val addWord: suspend (String, MailType, TagPool) -> ManualTagAddOutcome,
    val deleteWord: suspend (String) -> Boolean,
)

@Immutable
sealed interface TagAddError {
    data object Blank : TagAddError
    data class Duplicate(
        val existingName: String,
        val existingType: MailType,
        val existingPool: TagPool,
    ) : TagAddError
    data object Failed : TagAddError
}

@Immutable
sealed interface TagSettingsNotice {
    val tick: Long

    data class Added(override val tick: Long, val name: String) : TagSettingsNotice
    data class Deleted(override val tick: Long, val name: String) : TagSettingsNotice
    data class Failed(override val tick: Long) : TagSettingsNotice
}

@Immutable
data class TagSettingsUiState(
    val selectedType: MailType = MailType.Important,
    val activeWords: List<TagWord> = emptyList(),
    val pendingWords: List<TagWord> = emptyList(),
    val staleWords: List<TagWord> = emptyList(),
    val addingPool: TagPool? = null,
    val saving: Boolean = false,
    val addError: TagAddError? = null,
    val notice: TagSettingsNotice? = null,
)

class TagSettingsViewModel(
    private val port: TagSettingsPort,
) : ViewModel() {
    var state by mutableStateOf(TagSettingsUiState())
        private set

    private var catalog = TagCatalog(emptyList())
    private var nextTick = 0L
    private val shownNotice = ShownTick()

    init {
        viewModelScope.launch {
            try {
                port.ensureSeeded()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "ensure_seeded ${error.javaClass.simpleName}: ${error.message}")
            }
        }
        viewModelScope.launch {
            port.observeCatalog().collect { latest ->
                catalog = latest
                publish()
            }
        }
    }

    fun claimNoticeTick(tick: Long): Boolean = shownNotice.claim(tick)

    fun openAddDialog(pool: TagPool) {
        if (pool == TagPool.Stale) return
        state = state.copy(addingPool = pool, addError = null)
    }

    fun dismissAddDialog() {
        if (state.addingPool == null && state.addError == null) return
        state = state.copy(addingPool = null, addError = null)
    }

    fun clearAddError() {
        if (state.addError != null) state = state.copy(addError = null)
    }

    fun selectType(type: MailType) {
        if (state.selectedType == type) return
        state = state.copy(selectedType = type, addingPool = null, addError = null)
        publish()
    }

    fun addWord(rawName: String) {
        if (state.saving) return
        val pool = state.addingPool ?: return
        val type = state.selectedType
        state = state.copy(saving = true, addError = null)
        viewModelScope.launch {
            try {
                val outcome = try {
                    port.addWord(rawName, type, pool)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "add_word ${error.javaClass.simpleName}: ${error.message}")
                    state = state.copy(addError = TagAddError.Failed)
                    return@launch
                }
                when (outcome) {
                    is ManualTagAddOutcome.Added -> {
                        state = state.copy(
                            addingPool = null,
                            addError = null,
                            notice = TagSettingsNotice.Added(++nextTick, outcome.word.name),
                        )
                    }
                    ManualTagAddOutcome.Blank -> {
                        state = state.copy(addError = TagAddError.Blank)
                    }
                    is ManualTagAddOutcome.Duplicate -> {
                        val word = outcome.existing
                        state = state.copy(
                            addError = TagAddError.Duplicate(
                                existingName = word.name,
                                existingType = word.type,
                                existingPool = word.pool,
                            ),
                        )
                    }
                    ManualTagAddOutcome.StaleDisallowed -> {
                        state = state.copy(addError = TagAddError.Failed)
                    }
                }
            } finally {
                state = state.copy(saving = false)
            }
        }
    }

    fun deleteWord(wordName: String) {
        if (state.saving) return
        state = state.copy(saving = true)
        viewModelScope.launch {
            try {
                val ok = try {
                    port.deleteWord(wordName)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "delete_word ${error.javaClass.simpleName}: ${error.message}")
                    false
                }
                state = state.copy(
                    notice = if (ok) {
                        TagSettingsNotice.Deleted(++nextTick, wordName)
                    } else {
                        TagSettingsNotice.Failed(++nextTick)
                    },
                )
            } finally {
                state = state.copy(saving = false)
            }
        }
    }

    private fun publish() {
        val type = state.selectedType
        val active = ArrayList<TagWord>()
        val pending = ArrayList<TagWord>()
        val stale = ArrayList<TagWord>()
        for (word in catalog.words) {
            if (word.type != type) continue
            when (word.pool) {
                TagPool.Active -> active.add(word)
                TagPool.Pending -> pending.add(word)
                TagPool.Stale -> stale.add(word)
            }
        }
        state = state.copy(
            activeWords = active,
            pendingWords = pending,
            staleWords = stale,
        )
    }

    companion object {
        private const val TAG = "AinsmailTags"

        fun factory(port: TagSettingsPort): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return TagSettingsViewModel(port) as T
                }
            }
        }
    }
}
