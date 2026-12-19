// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.push

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton
import org.ramflux.data.AccountScopedStore
import org.ramflux.push.api.WakeSink

@Module
@InstallIn(SingletonComponent::class)
abstract class PushWiringModule {
    @Binds
    @Singleton
    abstract fun bindWakeSink(sink: AppWakeSink): WakeSink

    companion object {
        @Provides
        @Singleton
        @IntoSet
        fun pushRouteAccountStore(routeTags: RouteTagStore): AccountScopedStore = routeTags

        @Provides
        @Singleton
        @IntoSet
        fun pushCoordinatorAccountStore(coordinator: dagger.Lazy<PushRouteCoordinator>): AccountScopedStore =
            AccountScopedStore { account ->
                coordinator.get().forgetAccount(account)
            }
    }
}
