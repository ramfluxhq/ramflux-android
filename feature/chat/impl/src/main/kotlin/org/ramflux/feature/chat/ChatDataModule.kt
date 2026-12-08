// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.ramflux.data.AccountScopedStore
import org.ramflux.data.AesGcmDraftCipher
import org.ramflux.data.AndroidNetworkConnectivity
import org.ramflux.data.AttachmentHost
import org.ramflux.data.ChatDraftRepository
import org.ramflux.data.ChatOutboxCoordinator
import org.ramflux.data.ChatOutboxRepository
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.DefaultMediaRepository
import org.ramflux.data.EncryptedChatDraftRepository
import org.ramflux.data.EncryptedChatOutboxRepository
import org.ramflux.data.MediaRepository
import org.ramflux.data.MediaStager
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.NetworkConnectivity
import org.ramflux.data.UnavailableMediaRepository
import org.ramflux.media.AndroidMediaStager
import org.ramflux.media.Blake3PlaintextDigest

/**
 * Chat-owned bindings. Drafts need only the application context; media reuses the transport of the
 * message repository the app's client module provides.
 */
@Module
@InstallIn(SingletonComponent::class)
object ChatDataModule {
    @Provides @Singleton
    fun drafts(@ApplicationContext context: Context): ChatDraftRepository = EncryptedChatDraftRepository(context)

    /** Drafts sealed for an account are erased before the account leaves this device. */
    @Provides @Singleton @IntoSet
    fun draftStore(drafts: ChatDraftRepository): AccountScopedStore = AccountScopedStore { drafts.clearAccount(it) }

    /**
     * The one chat outbox of the process: the sealed store behind its gate ([ChatOutboxCoordinator]). The chats, the media
     * queue and the account purge all use this instance, and outbox sends run in the application scope, not a screen's.
     */
    @Provides @Singleton
    fun outbox(@ApplicationContext context: Context): ChatOutboxRepository =
        ChatOutboxCoordinator(EncryptedChatOutboxRepository(context), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    /**
     * Before an account leaves this device its running transfers are stopped and waited for, the SDK's downloads of it
     * and the prepares of its queued and deleting sends are cancelled, its media files are erased, together with the
     * transient hand-over and camera copies, and then its sealed outbox and delete journal are erased (the outbox gate also
     * forgets the account's refused operations). The outbox goes last, in this one store, because the media purge reads it
     * first. A lock stops the account's transfers before the SDK drains them; unlock admits it again.
     */
    @Provides @Singleton @IntoSet
    fun mediaStore(@ApplicationContext context: Context, transfers: MediaTransfers, outbox: ChatOutboxRepository): AccountScopedStore =
        object : AccountScopedStore {
            override suspend fun purgeAccount(account: String) {
                try {
                    transfers.purgeAccount(account)
                    ChatFileHandover.purge(context.applicationContext)
                } finally {
                    outbox.clearAccount(account)
                }
            }

            override fun seal(account: String) = transfers.seal(account)

            override fun admit(account: String) = transfers.admit(account)
        }

    /** Media shares the message repository's SDK transport; without it media is the typed unavailable state. */
    @Provides @Singleton
    fun media(@ApplicationContext context: Context, history: MessageHistoryRepository): MediaRepository =
        (history as? AttachmentHost)?.let {
            DefaultMediaRepository(
                it.repositoryTransport(),
                context.applicationContext.noBackupFilesDir,
                { Blake3PlaintextDigest() },
                AesGcmDraftCipher.keystore(MEDIA_MARKER_KEY)
            )
        } ?: UnavailableMediaRepository()

    /** One queue per process; its work runs only while its account is open (see [MediaTransfers]). */
    @Provides @Singleton
    fun transfers(
        @ApplicationContext context: Context,
        media: MediaRepository,
        session: ClientSessionRepository,
        outbox: ChatOutboxRepository
    ): MediaTransfers {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // The outbox store keeps the sealed delete journal and the paused-send index the queue reads at each open.
        return MediaTransfers(
            media,
            session,
            scope,
            outbox
        ).also { MediaTransferServiceController(context.applicationContext, it).start(scope) }
    }

    @Provides @Singleton
    fun stager(@ApplicationContext context: Context, media: MediaRepository): MediaStager = AndroidMediaStager(context, media)

    @Provides @Singleton
    fun networkConnectivity(@ApplicationContext context: Context): NetworkConnectivity = AndroidNetworkConnectivity(context)

    private const val MEDIA_MARKER_KEY = "org.ramflux.media.markers.v1"
}
