package com.ainscel.ainsmail.ui.nav

import androidx.lifecycle.ViewModelProvider
import com.ainscel.ainsmail.data.AppGraph
import com.ainscel.ainsmail.data.SampleAccounts
import com.ainscel.ainsmail.data.classify.TagAiActionResult
import com.ainscel.ainsmail.data.mail.FirstSyncOutcome
import com.ainscel.ainsmail.data.mail.MailFirstSync
import com.ainscel.ainsmail.data.mail.MailLocalStore
import com.ainscel.ainsmail.data.sampleCatalog
import com.ainscel.ainsmail.data.sampleMails
import com.ainscel.ainsmail.model.HaltReason
import com.ainscel.ainsmail.model.RemoteImageStyle
import com.ainscel.ainsmail.ui.detail.MailReaderViewModel
import com.ainscel.ainsmail.ui.detail.MailWebHost
import com.ainscel.ainsmail.ui.detail.ReaderBodyPort
import com.ainscel.ainsmail.ui.mailbox.BodyWash
import com.ainscel.ainsmail.ui.mailbox.InitialSyncResult
import com.ainscel.ainsmail.ui.mailbox.MailClassifyPort
import com.ainscel.ainsmail.ui.mailbox.MailClassifyState
import com.ainscel.ainsmail.ui.mailbox.MailboxStorePort
import com.ainscel.ainsmail.ui.mailbox.MailboxSyncHint
import com.ainscel.ainsmail.ui.mailbox.MailboxSyncPort
import com.ainscel.ainsmail.ui.mailbox.MailboxViewModel
import com.ainscel.ainsmail.ui.settings.TagAiOutcome
import com.ainscel.ainsmail.ui.settings.TagSettingsPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

internal fun buildBodyWash(graph: AppGraph): BodyWash {
    val pipeline = graph.bodyPipeline
    return BodyWash(
        attach = pipeline::attach,
        resume = pipeline::resume,
        pause = pipeline::pause,
        stop = pipeline::stop,
    )
}

internal fun buildClassifyPort(graph: AppGraph): MailClassifyPort {
    val classifyPipeline = graph.classificationPipeline
    val aiPrefs = graph.aiPrefs
    return MailClassifyPort(
        state = combine(classifyPipeline.state, aiPrefs.autoClassifyLimit) { snapshot, limit ->
            MailClassifyState(
                active = snapshot.showClassifyingEnabled,
                parkedMailIds = snapshot.parkedMailIds,
                autoClassifyLimit = limit,
            )
        },
        attach = classifyPipeline::attach,
        resume = { onHalted ->
            classifyPipeline.resume { reason ->
                if (reason != HaltReason.MissingApiKey) onHalted(reason)
            }
        },
        setOnline = classifyPipeline::setOnline,
        pause = classifyPipeline::pause,
        stop = classifyPipeline::stop,
    )
}

internal fun buildTagSettingsPort(graph: AppGraph): TagSettingsPort {
    val mailStore = graph.mailStore
    val aiPrefs = graph.aiPrefs
    val tagAiService = graph.tagAiService
    return TagSettingsPort(
        observeCatalog = mailStore::observeTagCatalog,
        ensureSeeded = { mailStore.ensureTagCatalogSeededAndSweep() },
        addWord = { raw, type, pool -> mailStore.addManualTagWord(raw, type, pool) },
        deleteWord = mailStore::deleteManualTagWord,
        observeCollectionConfig = { aiPrefs.tagCollection },
        observeSampleLimit = { aiPrefs.autoClassifyLimit },
        observeBootstrapRunning = { tagAiService.bootstrapRunning },
        observeBootstrapOutcome = { tagAiService.bootstrapResults.map { it.toUiOutcome() } },
        setCollectionEnabled = { enabled, activeAndPending ->
            aiPrefs.setTagCollectionEnabled(enabled, activeAndPending)
        },
        setCollectionScheme = { scheme, activeAndPending ->
            aiPrefs.setTagCollectionScheme(scheme, activeAndPending)
        },
        runBootstrap = { tagAiService.bootstrapPendingTags(emitEvent = false).toUiOutcome() },
        runBackfill = { tagAiService.backfillUntaggedMails().toUiOutcome() },
        runRetag = { tagAiService.retagRecentMails().toUiOutcome() },
        runOrganize = { tagAiService.organizeTagPool().toUiOutcome() },
    )
}

internal fun buildMailboxViewModelFactory(
    graph: AppGraph,
    bodyWash: BodyWash,
    classifyPort: MailClassifyPort,
): ViewModelProvider.Factory {
    val mailStore = graph.mailStore
    val firstSync = graph.firstSync
    val liveSync = graph.liveSync
    val storePort = MailboxStorePort(
        observeMails = mailStore::observeMails,
        observeCatalog = mailStore::observeTagCatalog,
        initTagCatalog = { mailStore.ensureTagCatalogSeededAndSweep() },
        persistMails = mailStore::persistLocalMails,
        persistMailTypes = mailStore::setMailTypes,
        persistManualTag = { ids, raw -> mailStore.applyManualTag(ids, raw) },
        clearStoredMail = mailStore::clearMailCache,
    )
    val syncPort = MailboxSyncPort(
        syncAccounts = { ids -> initialSync(mailStore, firstSync, ids) },
        watchScope = { ids, section, onHint, onInitialPullDone ->
            liveSync.watch(
                accountIds = ids,
                section = section,
                onHint = { outcome -> outcome.toHint()?.let(onHint) },
                onInitialPullDone = onInitialPullDone,
            )
        },
        pushSeen = liveSync::pushSeen,
        forgetAccounts = firstSync::forgetAccounts,
    )
    return MailboxViewModel.factory(
        accounts = SampleAccounts,
        mails = sampleMails(System.currentTimeMillis()),
        catalog = sampleCatalog(),
        book = graph.book,
        store = storePort,
        sync = syncPort,
        bodyWash = bodyWash,
        classifyPort = classifyPort,
        display = graph.display,
        io = Dispatchers.IO,
    )
}

internal fun buildReaderViewModelFactory(
    graph: AppGraph,
    mailbox: MailboxViewModel,
    webHost: MailWebHost,
): ViewModelProvider.Factory = MailReaderViewModel.factory(
    port = ReaderBodyPort(
        prioritize = graph.bodyPipeline::prioritizeAndAwait,
        readMarkdown = graph.mailStore::readMarkdown,
        readHtml = graph.mailStore::readHtml,
        reloadImages = graph.bodyPipeline::reloadImages,
        invalidateBody = graph.mailStore::invalidateBody,
        findMail = mailbox::findMail,
        reauthAccountIds = { mailbox.reauthAccountIds },
        autoLoadImages = { graph.display.remoteImageStyle.value == RemoteImageStyle.AutoLoad },
        prioritizeClassification = graph.classificationPipeline::prioritize,
    ),
    initialWebCreated = webHost.isCreated,
)

private suspend fun initialSync(
    mailStore: MailLocalStore,
    firstSync: MailFirstSync,
    ids: List<String>,
): InitialSyncResult {
    val need = ids.filter { mailStore.needsInitialSync(it) }
    if (need.isEmpty()) return InitialSyncResult(hints = emptyList(), readyIds = ids)
    val hints = firstSync.syncAll(need).mapNotNull { it.toHint() }
    val failed = hints.map { it.accountId }.toSet()
    return InitialSyncResult(
        hints = hints,
        readyIds = ids.filter { it !in failed },
    )
}

private fun FirstSyncOutcome.toHint(): MailboxSyncHint? = when (this) {
    FirstSyncOutcome.Ok -> null
    is FirstSyncOutcome.NeedsReauth -> MailboxSyncHint.NeedsReauth(accountId)
    is FirstSyncOutcome.Failed -> MailboxSyncHint.Failed(accountId)
}

internal fun TagAiActionResult.toUiOutcome(): TagAiOutcome = when (this) {
    is TagAiActionResult.Bootstrapped -> TagAiOutcome.Bootstrapped(addedNames)
    is TagAiActionResult.Backfilled -> TagAiOutcome.Backfilled(taggedCount, scannedCount, haltReason)
    is TagAiActionResult.Retagged -> TagAiOutcome.Retagged(updatedCount, scannedCount, haltReason)
    is TagAiActionResult.Organized -> TagAiOutcome.Organized(merges)
    TagAiActionResult.NothingToProcess -> TagAiOutcome.NothingToProcess
    is TagAiActionResult.Failed -> when (haltReason) {
        HaltReason.MissingApiKey -> TagAiOutcome.MissingApiKey
        HaltReason.AuthInvalid -> TagAiOutcome.AuthInvalid
        HaltReason.InsufficientBalance -> TagAiOutcome.InsufficientBalance
        HaltReason.BadModel -> TagAiOutcome.BadModel
        null -> TagAiOutcome.Failed
    }
}
