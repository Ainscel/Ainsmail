package com.ainscel.ainsmail.ui.settings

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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
sealed interface TagSettingsNotice {
    val tick: Long

    data class Added(override val tick: Long, val name: String) : TagSettingsNotice
    data class Blank(override val tick: Long) : TagSettingsNotice
    data class Duplicate(
        override val tick: Long,
        val existingName: String,
        val existingType: MailType,
        val existingPool: TagPool,
    ) : TagSettingsNotice
    data class Deleted(override val tick: Long, val name: String) : TagSettingsNotice
    data class Failed(override val tick: Long) : TagSettingsNotice
}

@Immutable
data class TagSettingsUiState(
    val selectedType: MailType = MailType.Important,
    val activeWords: List<TagWord> = emptyList(),
    val pendingWords: List<TagWord> = emptyList(),
    val staleWords: List<TagWord> = emptyList(),
    val notice: TagSettingsNotice? = null,
)

class TagSettingsViewModel(
    private val port: TagSettingsPort,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    var state by mutableStateOf(TagSettingsUiState())
        private set

    private var catalog = TagCatalog(emptyList())
    private var nextTick = 0L
    private val shownNotice = ShownTick()

    init {
        viewModelScope.launch(io) {
            runCatching { port.ensureSeeded() }.onFailure { if (it is CancellationException) throw it }
        }
        viewModelScope.launch {
            port.observeCatalog().collect { latest ->
                catalog = latest
                publish()
            }
        }
    }

    fun claimNoticeTick(tick: Long): Boolean = shownNotice.claim(tick)

    fun selectType(type: MailType) {
        if (state.selectedType == type) return
        state = state.copy(selectedType = type)
        publish()
    }

    fun addWord(rawName: String, pool: TagPool, onAdded: () -> Unit) {
        val type = state.selectedType
        viewModelScope.launch {
            val outcome = try {
                port.addWord(rawName, type, pool)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                state = state.copy(notice = TagSettingsNotice.Failed(++nextTick))
                return@launch
            }
            when (outcome) {
                is ManualTagAddOutcome.Added -> {
                    onAdded()
                    state = state.copy(notice = TagSettingsNotice.Added(++nextTick, outcome.word.name))
                }
                ManualTagAddOutcome.Blank -> {
                    state = state.copy(notice = TagSettingsNotice.Blank(++nextTick))
                }
                is ManualTagAddOutcome.Duplicate -> {
                    val word = outcome.existing
                    state = state.copy(
                        notice = TagSettingsNotice.Duplicate(
                            tick = ++nextTick,
                            existingName = word.name,
                            existingType = word.type,
                            existingPool = word.pool,
                        ),
                    )
                }
                ManualTagAddOutcome.StaleDisallowed -> {
                    state = state.copy(notice = TagSettingsNotice.Failed(++nextTick))
                }
            }
        }
    }

    fun deleteWord(word: TagWord) {
        viewModelScope.launch {
            val ok = try {
                port.deleteWord(word.name)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            state = state.copy(
                notice = if (ok) {
                    TagSettingsNotice.Deleted(++nextTick, word.name)
                } else {
                    TagSettingsNotice.Failed(++nextTick)
                },
            )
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
        fun factory(port: TagSettingsPort): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return TagSettingsViewModel(port, Dispatchers.IO) as T
                }
            }
        }
    }
}
