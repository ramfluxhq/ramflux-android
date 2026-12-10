// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.sdk.*
import org.ramflux.sdk.vault.HostCustodyBridge
import org.ramflux.sdk.vault.KeystoreBridge

/** The core admits only an owner-private data root (mode 0700). */
private const val PRIVATE_DIR_MODE = 0b111_000_000

/** KeystoreBridge reports a missing wrapping key as -KEY_MISSING. */
private const val KEY_MISSING_LEVEL = -2

/** KeystoreBridge reports a key that did not land in secure hardware as -NOT_HARDWARE_BACKED. */
private const val NOT_HARDWARE_BACKED_LEVEL = -1

/**
 * Hardware mode is the instrumentation argument `custodyMode=hardware` (a device with a TEE or
 * StrongBox keystore), the same switch [CustodyEmulatorTest] uses.
 */
private fun hardwareMode(): Boolean = InstrumentationRegistry.getArguments().getString("custodyMode") == "hardware"

/**
 * Exercises the installed shipping-profile libraries, not a Robolectric/native fixture.
 *
 * The core runs the custody preflight before startup, and the Android custody provider refuses a
 * wrapping key that is not hardware backed. On a software-keystore emulator the real SDK therefore
 * negotiates and then refuses `open` with PermissionDenied before any state is created; the full
 * open, `node.list` and close path runs in hardware mode.
 */
@RunWith(AndroidJUnit4::class)
class NativeRuntimeSmokeTest {
    @Test fun packagedJniLoadsAndRealSdkListsNodes(): Unit = runBlocking {
        withTimeout(15_000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val root = Files.createTempDirectory(context.filesDir.toPath(), "native-runtime-").toFile()
            try {
                Os.chmod(root.absolutePath, PRIVATE_DIR_MODE)
                val native = JniCore.load()
                HostCustodyBridge.install(context)
                val result = CoreClient.open(native, root.absolutePath, BuildConfig.MESSAGE_DESCRIPTOR)
                if (hardwareMode()) {
                    assertTrue("Real SDK negotiation/open must succeed: $result", result is CoreResult.Success)
                    listNodesAndClose((result as CoreResult.Success).value)
                } else {
                    assertSoftwareCustodyRefusal(result, root)
                }
            } finally {
                root.deleteRecursively()
            }
        }
    }

    private suspend fun assertSoftwareCustodyRefusal(result: CoreResult<CoreClient>, root: File) {
        if (result is CoreResult.Success) {
            // A keystore that unexpectedly produced a hardware key still has to pass the full path.
            listNodesAndClose(result.value)
            return
        }
        val error = (result as CoreResult.Failure).error
        // Negotiation, method policy and descriptor checks run first and fail with other codes;
        // PermissionDenied is the core's custody preflight refusing the provider before startup.
        assertEquals("Real SDK must negotiate, then refuse open at custody preflight: $result", 12, error.code)
        assertEquals("Refused open must have no effect: $result", Effect.NONE, error.effect)
        assertEquals("Refused preflight must leave no software wrapping key", KEY_MISSING_LEVEL, KeystoreBridge.keyLevel(0))
        assertEquals(
            "Refusal must come from the software keystore, not from the data root",
            NOT_HARDWARE_BACKED_LEVEL,
            KeystoreBridge.ensureKey(0, true)
        )
        assertEquals("Hardware policy must delete the software key again", KEY_MISSING_LEVEL, KeystoreBridge.keyLevel(0))
        assertEquals("Refused open must create no state in the data root", 0, root.list()?.size)
        Log.i("RamfluxNativeSmoke", "NATIVE_SDK_CALL_OK negotiate; open refused by software custody")
    }

    private suspend fun listNodesAndClose(client: CoreClient) {
        try {
            val reply = client.execute(
                CoreRequest(
                    method = "node.list",
                    sdkApi = "node",
                    accountId = null,
                    operationId = null,
                    body = JsonObject(emptyMap()),
                    deadlineUnixMs = System.currentTimeMillis() + 10_000
                )
            )
            assertTrue("Real SDK node.list must succeed: $reply", reply is CoreResult.Success)
            val body = (reply as CoreResult.Success).value["body"] as? JsonObject
            val nodes = body?.get("nodes") as? JsonArray
            assertNotNull("SDK must return the real node-list shape", nodes)
            assertEquals("Fresh private root has no node profiles", 0, nodes?.size)
            Log.i("RamfluxNativeSmoke", "NATIVE_SDK_CALL_OK node.list")
        } finally {
            assertTrue("Native close must succeed", client.close() is CoreResult.Success)
        }
    }
}
