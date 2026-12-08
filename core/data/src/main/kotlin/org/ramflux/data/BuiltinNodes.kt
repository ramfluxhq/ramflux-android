// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A node this build suggests at setup: its https [address], the operator [pin] (the node's public key) and a [label].
 * Choosing it goes through the ordinary discovery and operator-key check; nothing is trusted from the file alone.
 */
data class BuiltinNode(val address: String, val pin: String, val label: String)

/**
 * The built-in node list, read from the checked-in `builtin-nodes.json` asset (`{version: 1, nodes: [{address,
 * operator_pin, label}]}`, the same file on every client). A missing or malformed file is an empty list.
 */
object BuiltinNodes {
    const val ASSET = "builtin-nodes.json"
    private const val MAX_BYTES = 64 * 1024
    private const val MAX_NODES = 32

    fun load(context: Context): List<BuiltinNode> = try {
        context.assets.open(ASSET).use { stream ->
            val bytes = stream.readNBytesCompat(MAX_BYTES + 1)
            if (bytes.size > MAX_BYTES) emptyList() else parse(bytes.decodeToString())
        }
    } catch (_: IOException) {
        emptyList()
    }

    fun parse(text: String): List<BuiltinNode> = try {
        val root = Json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        if ((root["version"] as? JsonPrimitive)?.content != "1") return emptyList()
        val rows = root["nodes"] as? JsonArray ?: return emptyList()
        rows.take(MAX_NODES).mapNotNull { row ->
            val node = row as? JsonObject ?: return@mapNotNull null
            fun text(key: String) = (node[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 2048 }
            val address = text("address")?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            BuiltinNode(address, text("operator_pin") ?: return@mapNotNull null, text("label") ?: address)
        }.distinctBy { it.address }
    } catch (_: SerializationException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
