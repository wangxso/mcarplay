package com.mcarplay.app.shizuku

import com.mcarplay.app.architecture.SourceTree
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * AIDL 方法声明顺序即 Binder transaction ID：新方法只能追加在末尾，
 * 防止已有触摸/虚拟屏/蓝牙方法编号静默偏移。
 */
class CarInputAidlContractTest {
    @Test
    fun aidlMethodOrderPinsExistingTransactionIds() {
        val file = File(SourceTree.repoRoot, "app/src/main/aidl/com/mcarplay/app/shizuku/ICarInput.aidl")
        val withoutBlockComments = file.readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ")
        val withoutComments =
            withoutBlockComments
                .lineSequence()
                .map { it.substringBefore("//") }
                .joinToString("\n")
        val methods = Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\s*\(""").findAll(withoutComments).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf(
                "tap",
                "swipe",
                "pointerDown",
                "pointerMove",
                "pointerUp",
                "keyEvent",
                "createDisplay",
                "releaseDisplay",
                "resizeDisplay",
                "setPhysicalScreenPower",
                "ping",
                "diag",
                "setScreenPower",
                "pid",
                "createOwnedDisplay",
                "setDisplaySurface",
                "openNavigationAudio",
                "closeNavigationAudio",
                "navigationPlaybackState",
                "getBluetoothProfilePolicy",
                "setBluetoothProfilePolicy",
                "connectTemporaryWifi",
                "forgetTemporaryWifi",
            ),
            methods,
        )
    }
}
