// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import org.ramflux.data.CallDirectoryRepository

/** Provides the in-process 1:1 voice media engine driven by `call.media.*` and SPSC PCM. */
@Module
@InstallIn(SingletonComponent::class)
object CallsEngineModule {
    @Provides
    fun engine(@ApplicationContext context: Context, calls: CallDirectoryRepository): CallMediaEngine =
        InProcessCallMediaEngine(context, calls)
}
