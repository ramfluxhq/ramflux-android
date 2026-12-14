// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import org.ramflux.data.CallDirectoryRepository

/** Provides the singleton in-process 1:1 voice/video media engine and foreground call controller. */
@Module
@InstallIn(SingletonComponent::class)
object CallsEngineModule {
    @Provides
    @Singleton
    fun engine(@ApplicationContext context: Context, calls: CallDirectoryRepository): CallMediaEngine =
        InProcessCallMediaEngine(context, calls)

    @Provides
    @Singleton
    fun systemController(@ApplicationContext context: Context): CallSystemController = AndroidCallSystemController(context)
}
