package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** R4d：SessionController 不再暴露可写连接状态字段，调用方走快照/门面或显式内部测试缝。 */
class Phase4dFieldClosureSourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val tracked = listOf("currentClient", "currentSharedSecret", "currentAudioHost", "audioPreferCompat", "connectCancelled")

    @Test
    fun sessionControllerMutableFieldsArePrivate() {
        tracked.forEach { name ->
            assertTrue(
                "$name must be private",
                Regex("""@Volatile\s+private\s+var\s+$name\b""").containsMatchIn(controller),
            )
            assertFalse(
                "$name must not remain public",
                Regex("""(?<!private\s)var\s+$name\b""").containsMatchIn(controller),
            )
        }
    }

    @Test
    fun productionConsumersUseFacadeInsteadOfMutableControllerFields() {
        val direct =
            Regex("""\bSessionController\.(currentClient|currentSharedSecret|currentAudioHost|audioPreferCompat|connectCancelled)\b""")
        val roots =
            listOf(
                File(SourceTree.repoRoot, "app/src/main/java"),
                File(SourceTree.repoRoot, "app/src/remote/java"),
                File(SourceTree.repoRoot, "app/src/debug/java"),
            )
        roots
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .forEach { file ->
                if (file.name == "SessionController.kt") return@forEach
                val relative = file.relativeTo(SourceTree.repoRoot).invariantSeparatorsPath
                val match = direct.find(KotlinSource.scan(file.readText()).code)
                assertFalse("$relative accesses mutable $match", match != null)
            }
        val main = SourceTree.mainKotlinFiles.getValue("MainActivity.kt").readText()
        assertTrue(main.contains("SessionController.setAudioPreferCompat(false)"))
    }

    @Test
    fun testsUseExplicitSeamsInsteadOfMutatingControllerFields() {
        val direct =
            Regex("""\bSessionController\.(currentClient|currentSharedSecret|currentAudioHost|audioPreferCompat|connectCancelled)\b""")
        val roots =
            listOf(
                File(SourceTree.repoRoot, "app/src/test/java"),
                File(SourceTree.repoRoot, "app/src/testRemote/java"),
            )
        roots
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .forEach { file ->
                val match = direct.find(KotlinSource.scan(file.readText()).code)
                assertFalse("${file.name} directly accesses mutable $match", match != null)
            }
        val receiverTest =
            File(SourceTree.repoRoot, "app/src/test/java/com/mcarplay/app/airplay/ReceiverCompatibilityIntegrationTest.kt").readText()
        assertTrue(receiverTest.contains("SessionController.setCurrentClientForTest(client)"))
        assertTrue(receiverTest.contains("SessionController.connectCancelledForTest()"))
    }
}
