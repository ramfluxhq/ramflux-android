// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.app.Activity
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPasswordOption
import androidx.credentials.PasswordCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialNoCreateOptionException
import androidx.credentials.exceptions.CreateCredentialProviderConfigurationException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException

sealed interface CredentialSaveResult {
    data object Saved : CredentialSaveResult
    data object Cancelled : CredentialSaveResult
    data object Unavailable : CredentialSaveResult
    data object Failed : CredentialSaveResult
}

sealed interface CredentialLoadResult {
    /** Caller owns [phrase] and must zeroize it after transferring to an erasable buffer. */
    class Loaded(val phrase: CharArray) : CredentialLoadResult
    data object Cancelled : CredentialLoadResult
    data object NoCredential : CredentialLoadResult
    data object Unavailable : CredentialLoadResult
    data object Failed : CredentialLoadResult
}

/**
 * Abstraction over Android Credential Manager for Route B recovery-phrase backup and restore.
 * Never logs credentials; always zeroizes incoming [CharArray] buffers before returning.
 */
interface SystemCredentialStore {
    val isSupported: Boolean

    suspend fun saveRecoveryPhrase(activity: Activity, id: String, phrase: CharArray): CredentialSaveResult

    suspend fun loadRecoveryPhrase(activity: Activity): CredentialLoadResult

    companion object {
        /** Builds the stable Password Manager identifier `ramflux:<displayName>@<nodeHost>`. */
        fun credentialId(displayName: String, nodeUrl: String?): String {
            val cleanName = displayName.trim().ifEmpty { "account" }
            val host = nodeUrl?.let { raw ->
                runCatching { java.net.URI(raw).host }.getOrNull()?.takeIf { it.isNotBlank() }
            } ?: "ramflux"
            return "ramflux:$cleanName@$host"
        }
    }
}

/** Default unavailable store for tests and environments without Credential Manager. */
object UnavailableSystemCredentialStore : SystemCredentialStore {
    override val isSupported: Boolean = false

    override suspend fun saveRecoveryPhrase(activity: Activity, id: String, phrase: CharArray): CredentialSaveResult {
        phrase.fill('\u0000')
        return CredentialSaveResult.Unavailable
    }

    override suspend fun loadRecoveryPhrase(activity: Activity): CredentialLoadResult = CredentialLoadResult.Unavailable
}

/** AndroidX CredentialManager implementation of [SystemCredentialStore]. */
class AndroidSystemCredentialStore : SystemCredentialStore {
    override val isSupported: Boolean = true

    override suspend fun saveRecoveryPhrase(activity: Activity, id: String, phrase: CharArray): CredentialSaveResult {
        val manager = CredentialManager.create(activity)
        return SystemPromptGuard.withActivePrompt {
            try {
                val request = CreatePasswordRequest(id = id, password = String(phrase))
                manager.createCredential(activity, request)
                CredentialSaveResult.Saved
            } catch (_: CreateCredentialCancellationException) {
                CredentialSaveResult.Cancelled
            } catch (_: CreateCredentialProviderConfigurationException) {
                CredentialSaveResult.Unavailable
            } catch (_: CreateCredentialUnsupportedException) {
                CredentialSaveResult.Unavailable
            } catch (_: CreateCredentialNoCreateOptionException) {
                CredentialSaveResult.Unavailable
            } catch (_: CreateCredentialException) {
                CredentialSaveResult.Failed
            } catch (_: Exception) {
                CredentialSaveResult.Unavailable
            } finally {
                phrase.fill('\u0000')
            }
        }
    }

    override suspend fun loadRecoveryPhrase(activity: Activity): CredentialLoadResult {
        val manager = CredentialManager.create(activity)
        return SystemPromptGuard.withActivePrompt {
            try {
                val request = GetCredentialRequest(listOf(GetPasswordOption()))
                val response = manager.getCredential(activity, request)
                val password = (response.credential as? PasswordCredential)?.password
                if (password.isNullOrBlank()) {
                    CredentialLoadResult.NoCredential
                } else {
                    CredentialLoadResult.Loaded(password.toCharArray())
                }
            } catch (_: GetCredentialCancellationException) {
                CredentialLoadResult.Cancelled
            } catch (_: NoCredentialException) {
                CredentialLoadResult.NoCredential
            } catch (_: GetCredentialProviderConfigurationException) {
                CredentialLoadResult.Unavailable
            } catch (_: GetCredentialUnsupportedException) {
                CredentialLoadResult.Unavailable
            } catch (_: GetCredentialException) {
                CredentialLoadResult.Failed
            } catch (_: Exception) {
                CredentialLoadResult.Unavailable
            }
        }
    }
}
