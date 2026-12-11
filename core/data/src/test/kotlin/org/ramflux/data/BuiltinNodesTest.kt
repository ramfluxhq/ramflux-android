// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinNodesTest {
    @Test fun theCheckedInFileHoldsTheOfficialNode() {
        val text = File("src/main/assets/${BuiltinNodes.ASSET}").readText()
        assertEquals(
            listOf(BuiltinNode("https://node.ramflux.org", "x_AtpDTRzkXMiGpcy7qdUQzFf_A1hDdSaatA4HTBwlc", "Ramflux official node")),
            BuiltinNodes.parse(text)
        )
    }

    @Test fun malformedEntriesAndOtherVersionsAreDropped() {
        assertTrue(BuiltinNodes.parse("""{"version":2,"nodes":[{"address":"https://a","operator_pin":"k","label":"A"}]}""").isEmpty())
        assertTrue(BuiltinNodes.parse("not json").isEmpty())
        val rows = BuiltinNodes.parse(
            """{"version":1,"nodes":[{"address":"http://plain","operator_pin":"k","label":"P"},{"address":"https://a","label":"No pin"},""" +
                """{"address":"https://b","operator_pin":"k"},{"address":"https://b","operator_pin":"k2","label":"Twice"}]}"""
        )
        assertEquals(listOf(BuiltinNode("https://b", "k", "https://b")), rows)
    }
}
