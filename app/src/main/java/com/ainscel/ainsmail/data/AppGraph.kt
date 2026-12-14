package com.ainscel.ainsmail.data

import android.content.Context
import com.ainscel.ainsmail.data.classify.DeepSeekClassifier
import com.ainscel.ainsmail.data.classify.DeepSeekClient
import com.ainscel.ainsmail.data.classify.MailClassificationPipeline
import com.ainscel.ainsmail.data.classify.TagPoolAiService
import com.ainscel.ainsmail.data.classify.createMailClassificationPipeline
import com.ainscel.ainsmail.data.classify.createTagPoolAiService
import com.ainscel.ainsmail.data.imap.ImapConnector
import com.ainscel.ainsmail.data.mail.MailBodyPipeline
import com.ainscel.ainsmail.data.mail.MailFirstSync
import com.ainscel.ainsmail.data.mail.MailLiveSync
import com.ainscel.ainsmail.data.mail.MailLocalStore
import com.ainscel.ainsmail.data.prefs.AiPreferences
import com.ainscel.ainsmail.data.prefs.DisplayPreferences
import com.ainscel.ainsmail.model.RemoteImageStyle
import com.ainscel.ainsmail.security.AccountBook
import com.ainscel.ainsmail.security.GmailTokenRefresher
import com.ainscel.ainsmail.security.SecretStore
import kotlinx.coroutines.Dispatchers

/**
 * 进程级轻量依赖容器。
 * 统一持有长生命周期的凭证、本地库、同步器与正文洗涤管道，
 * 避免配置变更（折叠屏展开/旋转）重建 Activity 时与 ViewModel 实例分裂。
 */
class AppGraph private constructor(appContext: Context) {
    val secrets: SecretStore = SecretStore.shared(appContext)
    val book: AccountBook = AccountBook.shared(appContext, secrets)
    val display: DisplayPreferences = DisplayPreferences.shared(appContext)
    val aiPrefs: AiPreferences = AiPreferences.shared(appContext)
    val mailStore: MailLocalStore = MailLocalStore(appContext, Dispatchers.IO)
    private val gmailRefresher: GmailTokenRefresher = GmailTokenRefresher(appContext, book)
    private val imapConnector: ImapConnector = ImapConnector(book, gmailRefresher)
    val firstSync: MailFirstSync = MailFirstSync(book, imapConnector, mailStore, Dispatchers.IO)
    val liveSync: MailLiveSync = MailLiveSync(imapConnector, mailStore, Dispatchers.IO)
    val bodyPipeline: MailBodyPipeline = MailBodyPipeline(
        book = book,
        connector = imapConnector,
        store = mailStore,
        io = Dispatchers.IO,
        autoLoadRemoteImages = { display.remoteImageStyle.value == RemoteImageStyle.AutoLoad },
    )
    private val deepSeekClient: DeepSeekClient = DeepSeekClient(
        secrets = secrets,
        io = Dispatchers.IO,
        onUsage = aiPrefs::recordTokenUsage,
    )
    private val mailClassifier: DeepSeekClassifier = DeepSeekClassifier(deepSeekClient)
    val classificationPipeline: MailClassificationPipeline = createMailClassificationPipeline(
        store = mailStore,
        secrets = secrets,
        aiPrefs = aiPrefs,
        classifier = mailClassifier,
        runAutoBootstrap = { tagAiService.bootstrapPendingTags(emitEvent = true) },
        io = Dispatchers.IO,
    )
    val tagAiService: TagPoolAiService = createTagPoolAiService(
        client = deepSeekClient,
        classifier = mailClassifier,
        store = mailStore,
        aiPrefs = aiPrefs,
        io = Dispatchers.IO,
        runExclusiveWithPipeline = { block -> classificationPipeline.runWithWorkersPaused(block) },
    )

    companion object {
        @Volatile
        private var instance: AppGraph? = null

        fun shared(context: Context): AppGraph =
            instance ?: synchronized(this) {
                instance ?: AppGraph(context.applicationContext).also { instance = it }
            }
    }
}
