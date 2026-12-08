// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that every icon name literal passed to kit icon surfaces across production Kotlin sources
 * is registered in [KitIcons.ids], preventing silent blank-box icon regressions.
 */
class KitIconRegistrationTest {
    private val patterns = listOf(
        Regex("""KitIcon\s*\(\s*(?:name\s*=\s*)?"([a-z0-9-]+)""""),
        Regex("""KitEmpty\s*\(\s*(?:icon\s*=\s*)?"([a-z0-9-]+)""""),
        Regex("""KitTipBar\s*\([^)]*,\s*(?:icon\s*=\s*)?"([a-z0-9-]+)""""),
        Regex("""KitIconButton\s*\(\s*(?:icon\s*=\s*)?"([a-z0-9-]+)""""),
        Regex("""KitStatusHero\s*\(\s*(?:icon\s*=\s*)?"([a-z0-9-]+)""""),
        Regex("""KitHeaderAction\s*\(\s*(?:icon\s*=\s*)?"([a-z0-9-]+)""""),
        Regex("""KitTab\s*\(\s*(?:icon\s*=\s*)?"([a-z0-9-]+)""""),
        Regex("""\bicon\s*=\s*"([a-z0-9-]+)"""")
    )

    @Test
    fun everyProductionKitIconLiteralIsRegistered() {
        val repoRoot = File("../..").canonicalFile
        val roots = listOf("app", "core", "feature").map { File(repoRoot, it) }.filter { it.isDirectory }
        assertTrue("expected repo roots under $repoRoot", roots.isNotEmpty())

        val missing = mutableListOf<String>()
        var checked = 0
        val mainSegment = "${File.separator}src${File.separator}main${File.separator}"
        for (root in roots) {
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.path.contains(mainSegment) }
                .forEach { file ->
                    val text = file.readText()
                    for (pattern in patterns) {
                        for (match in pattern.findAll(text)) {
                            val name = match.groupValues[1]
                            checked++
                            if (name !in KitIcons.ids) {
                                val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                                val rel = file.relativeTo(repoRoot).path
                                missing += "$rel:$line -> \"$name\""
                            }
                        }
                    }
                }
        }
        assertTrue("expected to inspect production icon call sites", checked > 0)
        assertTrue("Unregistered KitIcon literals found:\n${missing.joinToString("\n")}", missing.isEmpty())
    }
}
