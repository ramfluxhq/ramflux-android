// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** Device biometric readiness for strong hardware-backed CryptoObject unlock. */
enum class BiometricAvailability {
    AVAILABLE,
    NOT_ENROLLED,
    UNAVAILABLE
}

/** Localized strings displayed on the system BiometricPrompt sheet. */
data class BiometricPromptCopy(
    val title: String,
    val subtitle: String,
    val negativeButton: String
)

/**
 * Pending hardware-sealed account code prepared before Core returns the new `accountId`.
 * Call [commit] once Core accepts the account code, or [close] to discard the temporary key and ciphertext.
 */
interface PendingBiometricSeal : AutoCloseable {
    fun commit(accountId: String)
    override fun close()
}

sealed interface BiometricPrepareResult {
    /** Caller owns [code] (must zeroize) and [seal] (must commit or close). */
    class Ready(val code: CharArray, val seal: PendingBiometricSeal) : BiometricPrepareResult
    data object Cancelled : BiometricPrepareResult
    data object Unavailable : BiometricPrepareResult
    data object Failed : BiometricPrepareResult
}

sealed interface BiometricUnsealResult {
    /** Caller owns [code] and must zeroize it immediately after submitting to Core. */
    class Unsealed(val code: CharArray) : BiometricUnsealResult
    data object Cancelled : BiometricUnsealResult
    data object Invalidated : BiometricUnsealResult
    data object Unavailable : BiometricUnsealResult
    data object Failed : BiometricUnsealResult
}

/**
 * Hardware-backed biometric unlock store. Seals a device-local 6-digit account code under a per-use
 * AndroidKeyStore AES-256-GCM key (`setUserAuthenticationRequired(true)`) unlocked via
 * [BiometricPrompt.CryptoObject]. Never logs or persists plaintext account codes.
 */
interface BiometricUnlockStore {
    fun availability(): BiometricAvailability
    fun isEnrolledForAccount(accountId: String): Boolean
    suspend fun prepareSealedCode(activity: FragmentActivity, copy: BiometricPromptCopy): BiometricPrepareResult
    suspend fun unsealAccountCode(activity: FragmentActivity, accountId: String, copy: BiometricPromptCopy): BiometricUnsealResult
    fun clear(accountId: String)
}

/** Default no-op store for tests and environments without biometrics. */
object UnavailableBiometricUnlockStore : BiometricUnlockStore {
    override fun availability(): BiometricAvailability = BiometricAvailability.UNAVAILABLE
    override fun isEnrolledForAccount(accountId: String): Boolean = false
    override suspend fun prepareSealedCode(activity: FragmentActivity, copy: BiometricPromptCopy): BiometricPrepareResult =
        BiometricPrepareResult.Unavailable
    override suspend fun unsealAccountCode(activity: FragmentActivity, accountId: String, copy: BiometricPromptCopy): BiometricUnsealResult =
        BiometricUnsealResult.Unavailable
    override fun clear(accountId: String) = Unit
}

/** AndroidKeyStore + BiometricPrompt.CryptoObject implementation of [BiometricUnlockStore]. */
class AndroidBiometricUnlockStore(context: Context) : BiometricUnlockStore {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun availability(): BiometricAvailability = try {
        when (BiometricManager.from(appContext).canAuthenticate(STRONG_AUTH)) {
            BiometricManager.BIOMETRIC_SUCCESS -> BiometricAvailability.AVAILABLE
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> BiometricAvailability.NOT_ENROLLED
            else -> BiometricAvailability.UNAVAILABLE
        }
    } catch (_: Exception) {
        BiometricAvailability.UNAVAILABLE
    }

    override fun isEnrolledForAccount(accountId: String): Boolean {
        if (accountId.isBlank()) return false
        val slot = prefs.getString(slotKey(accountId), null)?.takeIf { it.isNotBlank() } ?: return false
        val iv = prefs.getString(ivKey(accountId), null)?.takeIf { it.isNotBlank() } ?: return false
        val ct = prefs.getString(ctKey(accountId), null)?.takeIf { it.isNotBlank() } ?: return false
        return iv.isNotEmpty() && ct.isNotEmpty() && keyExists(aliasFor(slot))
    }

    override suspend fun prepareSealedCode(
        activity: FragmentActivity,
        copy: BiometricPromptCopy
    ): BiometricPrepareResult {
        if (availability() != BiometricAvailability.AVAILABLE) return BiometricPrepareResult.Unavailable
        val slotId = UUID.randomUUID().toString()
        val alias = aliasFor(slotId)
        val cipher = try {
            val key = generateKey(alias)
            Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        } catch (_: Exception) {
            deleteKey(alias)
            return BiometricPrepareResult.Unavailable
        }
        return when (val auth = authenticate(activity, cipher, copy)) {
            is AuthOutcome.Succeeded -> {
                val code = AccountCode.generateRandom()
                val plain = ByteArray(code.size) { code[it].code.toByte() }
                try {
                    val encrypted = auth.cipher.doFinal(plain)
                    val iv = auth.cipher.iv?.copyOf() ?: run {
                        code.fill('\u0000')
                        encrypted.fill(0)
                        deleteKey(alias)
                        return BiometricPrepareResult.Failed
                    }
                    BiometricPrepareResult.Ready(code, KeystorePendingSeal(slotId, iv, encrypted))
                } catch (_: Exception) {
                    code.fill('\u0000')
                    deleteKey(alias)
                    BiometricPrepareResult.Failed
                } finally {
                    plain.fill(0)
                }
            }
            AuthOutcome.Cancelled -> {
                deleteKey(alias)
                BiometricPrepareResult.Cancelled
            }
            AuthOutcome.Failed -> {
                deleteKey(alias)
                BiometricPrepareResult.Failed
            }
        }
    }

    override suspend fun unsealAccountCode(
        activity: FragmentActivity,
        accountId: String,
        copy: BiometricPromptCopy
    ): BiometricUnsealResult {
        if (accountId.isBlank() || availability() != BiometricAvailability.AVAILABLE) {
            return BiometricUnsealResult.Unavailable
        }
        val slot = prefs.getString(slotKey(accountId), null)?.takeIf { it.isNotBlank() }
            ?: return BiometricUnsealResult.Unavailable
        val ivEncoded = prefs.getString(ivKey(accountId), null) ?: return BiometricUnsealResult.Unavailable
        val ctEncoded = prefs.getString(ctKey(accountId), null) ?: return BiometricUnsealResult.Unavailable
        val iv = try {
            Base64.decode(ivEncoded, Base64.NO_WRAP)
        } catch (_: Exception) {
            clear(accountId)
            return BiometricUnsealResult.Invalidated
        }
        val ciphertext = try {
            Base64.decode(ctEncoded, Base64.NO_WRAP)
        } catch (_: Exception) {
            iv.fill(0)
            clear(accountId)
            return BiometricUnsealResult.Invalidated
        }
        val key = loadKey(aliasFor(slot)) ?: run {
            iv.fill(0)
            ciphertext.fill(0)
            clear(accountId)
            return BiometricUnsealResult.Invalidated
        }
        val cipher = try {
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            }
        } catch (_: KeyPermanentlyInvalidatedException) {
            iv.fill(0)
            ciphertext.fill(0)
            clear(accountId)
            return BiometricUnsealResult.Invalidated
        } catch (_: Exception) {
            iv.fill(0)
            ciphertext.fill(0)
            return BiometricUnsealResult.Failed
        } finally {
            iv.fill(0)
        }
        return try {
            when (val auth = authenticate(activity, cipher, copy)) {
                is AuthOutcome.Succeeded -> {
                    val plain = try {
                        auth.cipher.doFinal(ciphertext)
                    } catch (_: Exception) {
                        return BiometricUnsealResult.Failed
                    }
                    try {
                        val chars = CharArray(plain.size) { (plain[it].toInt() and 0xFF).toChar() }
                        if (!AccountCode.complete(chars)) {
                            chars.fill('\u0000')
                            clear(accountId)
                            BiometricUnsealResult.Invalidated
                        } else {
                            BiometricUnsealResult.Unsealed(chars)
                        }
                    } finally {
                        plain.fill(0)
                    }
                }
                AuthOutcome.Cancelled -> BiometricUnsealResult.Cancelled
                AuthOutcome.Failed -> BiometricUnsealResult.Failed
            }
        } finally {
            ciphertext.fill(0)
        }
    }

    override fun clear(accountId: String) {
        if (accountId.isBlank()) return
        val oldSlot = prefs.getString(slotKey(accountId), null)
        prefs.edit()
            .remove(slotKey(accountId))
            .remove(ivKey(accountId))
            .remove(ctKey(accountId))
            .apply()
        if (!oldSlot.isNullOrBlank()) deleteKey(aliasFor(oldSlot))
    }

    private inner class KeystorePendingSeal(
        private val slotId: String,
        private val iv: ByteArray,
        private val ciphertext: ByteArray
    ) : PendingBiometricSeal {
        private var finished = false

        override fun commit(accountId: String) {
            if (finished || accountId.isBlank()) return
            finished = true
            try {
                clear(accountId)
                prefs.edit()
                    .putString(slotKey(accountId), slotId)
                    .putString(ivKey(accountId), Base64.encodeToString(iv, Base64.NO_WRAP))
                    .putString(ctKey(accountId), Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                    .apply()
            } finally {
                iv.fill(0)
                ciphertext.fill(0)
            }
        }

        override fun close() {
            if (finished) return
            finished = true
            iv.fill(0)
            ciphertext.fill(0)
            deleteKey(aliasFor(slotId))
        }
    }

    private sealed interface AuthOutcome {
        class Succeeded(val cipher: Cipher) : AuthOutcome
        data object Cancelled : AuthOutcome
        data object Failed : AuthOutcome
    }

    private suspend fun authenticate(
        activity: FragmentActivity,
        cipher: Cipher,
        copy: BiometricPromptCopy
    ): AuthOutcome = SystemPromptGuard.withActivePrompt {
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val executor = ContextCompat.getMainExecutor(activity)
                val prompt = BiometricPrompt(
                    activity,
                    executor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (!continuation.isActive) return
                            val authed = result.cryptoObject?.cipher
                            continuation.resume(if (authed != null) AuthOutcome.Succeeded(authed) else AuthOutcome.Failed)
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (!continuation.isActive) return
                            val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                                errorCode == BiometricPrompt.ERROR_CANCELED
                            continuation.resume(if (cancelled) AuthOutcome.Cancelled else AuthOutcome.Failed)
                        }
                    }
                )
                val promptInfo = BiometricPrompt.PromptInfo.Builder()
                    .setTitle(copy.title)
                    .setSubtitle(copy.subtitle)
                    .setNegativeButtonText(copy.negativeButton)
                    .setAllowedAuthenticators(STRONG_AUTH)
                    .build()
                continuation.invokeOnCancellation {
                    try {
                        prompt.cancelAuthentication()
                    } catch (_: Exception) {
                    }
                }
                try {
                    prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
                } catch (_: Exception) {
                    if (continuation.isActive) continuation.resume(AuthOutcome.Failed)
                }
            }
        }
    }

    private fun generateKey(alias: String): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }

    private fun loadKey(alias: String): SecretKey? = try {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        store.getKey(alias, null) as? SecretKey
    } catch (_: Exception) {
        null
    }

    private fun keyExists(alias: String): Boolean = try {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        store.containsAlias(alias)
    } catch (_: Exception) {
        false
    }

    private fun deleteKey(alias: String) {
        try {
            val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (store.containsAlias(alias)) store.deleteEntry(alias)
        } catch (_: Exception) {
        }
    }

    private fun aliasFor(slotId: String) = "$KEY_PREFIX$slotId"
    private fun slotKey(accountId: String) = "slot:$accountId"
    private fun ivKey(accountId: String) = "iv:$accountId"
    private fun ctKey(accountId: String) = "ct:$accountId"

    private companion object {
        const val PREFS_NAME = "org.ramflux.biometric.unlock.v1"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_PREFIX = "org.ramflux.bio.v1."
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
        const val STRONG_AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG
    }
}
