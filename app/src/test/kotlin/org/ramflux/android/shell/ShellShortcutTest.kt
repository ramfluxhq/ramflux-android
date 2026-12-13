// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class ShellShortcutTest {
    @Test fun coreRowsStayAndRemovableRowsHide() {
        assertEquals("", hideShortcut("", "messages"))
        assertEquals("contacts", hideShortcut("", "contacts"))
        assertEquals("", revealShortcut("contacts"))
        assertEquals("", revealShortcut(""))
    }

    @Test fun visibleMoveSkipsHiddenSlots() {
        val hidden = hideShortcut("", "contacts")
        val moved = moveVisibleShortcut(DEFAULT_SHELL_ORDER, hidden, 2, -1)
        assertEquals("messages-agents-groups-contacts", moved)
        assertEquals(emptyList<String>(), moreShortcutIds(moved, hidden))
        assertEquals(listOf("contacts"), moreShortcutIds(moved, ""))
    }

    @Test fun endsDoNotMovePastTheList() {
        assertEquals(DEFAULT_SHELL_ORDER, moveVisibleShortcut(DEFAULT_SHELL_ORDER, "", 0, -1))
        assertEquals(DEFAULT_SHELL_ORDER, moveVisibleShortcut(DEFAULT_SHELL_ORDER, "", 3, 1))
    }
}
