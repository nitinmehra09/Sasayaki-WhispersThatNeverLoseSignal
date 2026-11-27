package com.omnimesh.core.service

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Enforces Architecture Invariant #1: `core/` must never import Android or iOS platform APIs.
 */
class CorePurityTest {
    @Test
    fun `core main sources contain no android imports`() {
        val mainSourceRoot = File("src/main/kotlin")
        assertTrue(mainSourceRoot.exists(), "Expected core main sources at ${mainSourceRoot.absolutePath}")

        val kotlinFiles =
            mainSourceRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()

        assertTrue(kotlinFiles.isNotEmpty(), "Expected at least one Kotlin source file in :core")

        val violations =
            kotlinFiles.flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("import android.") || trimmed.startsWith("import androidx.")) {
                        "${file.path}:${index + 1}: $trimmed"
                    } else {
                        null
                    }
                }
            }

        assertTrue(
            violations.isEmpty(),
            "Forbidden Android imports found in :core:\n${violations.joinToString("\n")}",
        )
    }
}
