package com.ainscel.ainsmail.ui.settings

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.ainscel.ainsmail.model.AI_AUTO_CLASSIFY_LIMIT_DEFAULT
import com.ainscel.ainsmail.model.AppliedTagMerge
import com.ainscel.ainsmail.model.HaltReason
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.ManualTagAddOutcome
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagCollectionConfig
import com.ainscel.ainsmail.model.TagCollectionScheme
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TagWord
import com.ainscel.ainsmail.model.effectiveBatchTagLimit
import com.ainscel.ainsmail.ui.ShownTick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** 标签 AI 操作向设置页暴露的精简结果，避免把数据层分类器类型泄漏进 UI 包。 */
@Immutable
sealed interface TagAiOutcome {
    data class Bootstrapped(val addedNames: List<String>) : TagAiOutcome
    data class Backfilled(
        val taggedCount: Int,
        val scannedCount: Int,
        val haltReason: HaltReason? = null,
    ) : TagAiOutcome
    data class Retagged(
        val updatedCount: Int,
        val scannedCount: Int,
        val haltReason: HaltReason? = null,
    ) : TagAiOutcome
    data class Organized(val merges: List<AppliedTagMerge>) : TagAiOutcome
    data object NothingToProcess : TagAiOutcome
    data object MissingApiKey : TagAiOutcome
    data object AuthInvalid : TagAiOutcome
    data object InsufficientBalance : TagAiOutcome
    data object BadModel : TagAiOutcome
    data object Failed : TagAiOutcome
}

enum class TagAiBusyAction {
    Bootstrap,
    Backfill,
    Retag,
    Organize,
}

/** 标签管理页与本地库/AI 服务的轻量端口，不把 Room / DeepSeek 类型泄漏进 UI 包。 */
class TagSettingsPort(
    val observeCatalog: () -> Flow<TagCatalog>,
    val ensureSeeded: suspend () -> Unit,
    val addWord: suspend (String, MailType, TagPool) -> ManualTagAddOutcome,
    val deleteWord: suspend (String) -> Boolean,
    val observeCollectionConfig: () -> Flow<TagCollectionConfig> = { flowOf(TagCollectionConfig(enabled = false)) },
    val observeSampleLimit: () -> Flow<Int> = { flowOf(AI_AUTO_CLASSIFY_LIMIT_DEFAULT) },
    val observeBootstrapRunning: () -> Flow<Boolean> = { flowOf(false) },
    val observeBootstrapOutcome: () -> Flow<TagAiOutcome> = { emptyFlow() },
    val setCollectionEnabled: (Boolean, Int) -> Unit = { _, _ -> },
    val setCollectionScheme: (TagCollectionScheme, Int) -> Unit = { _, _ -> },
    val runBootstrap: suspend () -> TagAiOutcome = { TagAiOutcome.NothingToProcess },
    val runBackfill: suspend () -> TagAiOutcome = { TagAiOutcome.NothingToProcess },
    val runRetag: suspend () -> TagAiOutcome = { TagAiOutcome.NothingToProcess },
    val runOrganize: suspend () -> TagAiOutcome = { TagAiOutcome.NothingToProcess },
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
    data class AiResult(override val tick: Long, val outcome: TagAiOutcome) : TagSettingsNotice
}

@Immutable
data class TagSettingsUiState(
    val selectedType: MailType = MailType.Important,
    val activeWords: List<TagWord> = emptyList(),
    val pendingWords: List<TagWord> = emptyList(),
    val staleWords: List<TagWord> = emptyList(),
    val activeAndPendingCount: Int = 0,
    val collection: TagCollectionConfig = TagCollectionConfig(),
    val effectiveSampleLimit: Int = AI_AUTO_CLASSIFY_LIMIT_DEFAULT,
    val aiBusyAction: TagAiBusyAction? = null,
    val autoBootstrapRunning: Boolean = false,
    val lastAiOutcome: TagAiOutcome? = null,
    val addingPool: TagPool? = null,
    val saving: Boolean = false,
    val addError: TagAddError? = null,
    val notice: TagSettingsNotice? = null,
) {
    val activeBusyAction: TagAiBusyAction?
        get() = aiBusyAction ?: if (autoBootstrapRunning) TagAiBusyAction.Bootstrap else null
}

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
        viewModelScope.launch {
            port.observeCollectionConfig().collect { config ->
                if (state.collection != config) {
                    state = state.copy(collection = config)
                }
            }
        }
        viewModelScope.launch {
            port.observeSampleLimit().collect { limit ->
                val effective = effectiveBatchTagLimit(limit)
                if (state.effectiveSampleLimit != effective) {
                    state = state.copy(effectiveSampleLimit = effective)
                }
            }
        }
        viewModelScope.launch {
            port.observeBootstrapRunning().collect { running ->
                if (state.autoBootstrapRunning != running) {
                    state = state.copy(autoBootstrapRunning = running)
                }
            }
        }
        viewModelScope.launch {
            port.observeBootstrapOutcome().collect { outcome ->
                // 后台自动归纳完成时同步展示摘要与提示，避免开关自动回落让用户不知情。
                if (state.aiBusyAction != TagAiBusyAction.Bootstrap) {
                    state = state.copy(
                        lastAiOutcome = outcome,
                        notice = TagSettingsNotice.AiResult(++nextTick, outcome),
                    )
                }
            }
        }
    }

    fun claimNoticeTick(tick: Long): Boolean = shownNotice.claim(tick)

    fun setCollectionEnabled(enabled: Boolean) {
        if (state.collection.enabled == enabled) return
        port.setCollectionEnabled(enabled, state.activeAndPendingCount)
    }

    fun selectCollectionScheme(scheme: TagCollectionScheme) {
        if (state.collection.scheme == scheme) return
        port.setCollectionScheme(scheme, state.activeAndPendingCount)
    }

    fun runBootstrap() = runAiAction(TagAiBusyAction.Bootstrap, port.runBootstrap)

    fun runBackfill() = runAiAction(TagAiBusyAction.Backfill, port.runBackfill)

    fun runRetag() = runAiAction(TagAiBusyAction.Retag, port.runRetag)

    fun runOrganize() = runAiAction(TagAiBusyAction.Organize, port.runOrganize)

    private fun runAiAction(action: TagAiBusyAction, block: suspend () -> TagAiOutcome) {
        if (state.activeBusyAction != null) return
        state = state.copy(aiBusyAction = action)
        viewModelScope.launch {
            try {
                val outcome = try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "ai_action_$action ${error.javaClass.simpleName}: ${error.message}")
                    TagAiOutcome.Failed
                }
                state = state.copy(
                    lastAiOutcome = outcome,
                    notice = TagSettingsNotice.AiResult(++nextTick, outcome),
                )
            } finally {
                state = state.copy(aiBusyAction = null)
            }
        }
    }

    fun openAddDialog(pool: TagPool) {
        if (pool == TagPool.Stale || state.activeBusyAction != null) return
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
        if (state.saving || state.activeBusyAction != null) return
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
        if (state.saving || state.activeBusyAction != null) return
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
        var totalActiveAndPending = 0
        for (word in catalog.words) {
            if (word.pool == TagPool.Active || word.pool == TagPool.Pending) {
                totalActiveAndPending++
            }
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
            activeAndPendingCount = totalActiveAndPending,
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
