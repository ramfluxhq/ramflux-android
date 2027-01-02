// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.ramflux.data.cards.CardSessionPool
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.sdk.AndroidStorage
import org.ramflux.sdk.CoreResult

/**
 * One composition-root instance owns the one native writer and the app preference store. [languages] are
 * the host languages the app offers (see [appLanguages]).
 */
class AndroidClientData(context: Context, expectedDescriptor: String, languages: List<AppLanguage>, openConfig: ClientOpenConfig = ClientOpenConfig()) {
    /** Account-scoped host stores (drafts, media) register here; see [AccountScopedStores]. */
    val accountStores = AccountScopedStores()

    /**
     * The account the window presents: set by the account switch and by the app-lock rule. Every move tells
     * [accountStores], so the account left behind drops what it held on screen.
     */
    private val presented = PresentedAccount(accountStores)
    private val driver = AndroidClientLifecycleDriver(context.applicationContext, expectedDescriptor, openConfig.toCore(), presented)
    private val cardPool = CardSessionPool(driver.transport).also { pool ->
        // A card draft or tree must not outlive its account: sign-out and removal dispose the account's sessions.
        accountStores.register { account -> pool.forget(account) }
        accountStores.onAdmit(pool::admit)
    }
    /** The card runtime: sessions shared by every chat screen, suspended and resumed with the client. */
    val cardSessions: CardSessionRepository = cardPool
    private val voicePlayedStore = LocalVoicePlayedStore(File(context.applicationContext.noBackupFilesDir, "voice-played")).also {
        accountStores.register(it)
    }
    private val mlsGroupRepository = DefaultMlsGroupRepository(
        driver.transport,
        downloadRoot = File(context.applicationContext.noBackupFilesDir, "mls-attachments"),
        voicePlayedStore = voicePlayedStore,
    ).also { repo ->
        accountStores.register(repo)
    }

    /**
     * The MLS groups session, one per process. It makes no call until a screen asks (none is linked yet); it is attached here so
     * the app lock, an account lock, a switch, sign-out and removal clear what it holds.
     */
    val mlsGroups = MlsGroupSession(mlsGroupRepository, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        .also { it.attach(accountStores) }
    val mlsGroupNotices: MlsGroupNotices = AndroidMlsGroupNotices(context.applicationContext)
        .also { notices -> accountStores.register { account -> notices.clearAccount(account) } }
    private val accountsRepo = DefaultAccountAccessRepository(driver.transport, accountStores, presented)
    val session: ClientSessionRepository = DefaultClientSessionRepository(
        driver,
        cards = cardPool,
        stores = accountStores,
        onAccountSessionTerminated = { id -> accountsRepo.onSessionTerminated(id) },
    )

    val nodes: NodeSetupRepository = DefaultNodeSetupRepository(driver.transport, builtinNodes = BuiltinNodes.load(context.applicationContext))
    val accounts: AccountAccessRepository = accountsRepo
    val ceremony: AccountCeremonyRepository = DefaultAccountCeremonyRepository(driver.transport)
    val agents: AgentDirectoryRepository = DefaultAgentDirectoryRepository(driver.transport).also { store ->
        accountStores.register(store)
        accountStores.onActivity(store)
    }
    val identities: IdentityDirectoryRepository = DefaultIdentityDirectoryRepository(driver.transport)
    private lateinit var peerDirectory: PeerDirectory
    val contacts: ContactDirectoryRepository = DefaultContactDirectoryRepository(
        driver.transport,
        agents = agents,
        identities = identities,
        onPeerDirectoryChanged = { if (::peerDirectory.isInitialized) peerDirectory.invalidate() }
    ).also { store ->
        accountStores.register(store)
        accountStores.onActivity(store)
    }
    init {
        peerDirectory = PeerDirectory(contacts, agents = agents, identities = identities)
    }
    private val conversationDirectory = DefaultConversationDirectoryRepository(
        driver.transport,
        contacts = contacts,
        agents = agents,
        identities = identities,
        directory = peerDirectory,
        mlsRepository = mlsGroupRepository,
        hasMethod = { org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(it) }
    )
    val conversations: ConversationDirectoryRepository = conversationDirectory
    val history: MessageHistoryRepository = DefaultMessageHistoryRepository(
        transport = driver.transport,
        retryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        directory = peerDirectory,
        onReadCommitted = conversationDirectory::notifyLocalReadCommitted,
        voicePlayedStore = voicePlayedStore,
        hasMethod = { org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(it) }
    ).also { repo ->
        conversationDirectory.onConversationMutated = repo::clearCachedHeader
        conversationDirectory.onHeadersSeeded = repo::seedHeaders
        accountStores.register(repo)
        accountStores.onActivity(repo)
    }
    val calls: CallDirectoryRepository = DefaultCallDirectoryRepository(driver.transport)
    val avatars: AvatarRepository = DefaultAvatarRepository(driver.transport, File(context.applicationContext.cacheDir, "avatars")).also { store ->
        accountStores.register(store)
        accountStores.onActivity(store)
    }
    val taskDirectory: TaskDirectoryRepository = DefaultTaskDirectoryRepository(driver.transport)
    val identity: ContactIdentityRepository = DefaultContactIdentityRepository(driver.transport)
    val devices: DeviceDirectoryRepository = DefaultDeviceDirectoryRepository(driver.transport)
    val security: AccountSecurityRepository = DefaultAccountSecurityRepository(driver.transport, stores = accountStores)
    val backups: BackupRepository = DefaultBackupRepository(driver.transport, AndroidBackupFileStore(context.applicationContext))
    val accountStatus: AccountStatusRepository = run {
        val (versionName, versionCode) = readAppVersion(context.applicationContext)
        DefaultAccountStatusRepository(
            transport = driver.transport,
            dataRootProvider = { (AndroidStorage.noBackupRoot(context.applicationContext) as? CoreResult.Success)?.value },
            appVersion = versionName,
            appBuild = versionCode
        )
    }
    val language: LanguageRepository = AndroidLanguageRepository(context.applicationContext, languages)
    val appearance: AppearanceRepository = AndroidAppearanceRepository(context.applicationContext)
    val localSearch: LocalSearchRepository = DefaultLocalSearchRepository(driver.transport)

    private fun readAppVersion(appContext: Context): Pair<String, Long> = runCatching {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        (info.versionName ?: "unknown") to info.longVersionCode
    }.getOrDefault("unknown" to 0L)
}
