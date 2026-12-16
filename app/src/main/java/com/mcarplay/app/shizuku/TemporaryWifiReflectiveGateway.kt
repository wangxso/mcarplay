package com.mcarplay.app.shizuku

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shizuku 临时 Wi-Fi 的 WifiManager 反射分发器（Android 12+ / API 31–37 签名兼容）。
 *
 * 抽成独立类便于 JVM 单测用假 WifiManager / 假 ActionListener 接口覆盖：
 * - `addNetworkPrivileged` 的 int 返回与 `AddNetworkResult` 对象返回；
 * - `connect(int, ActionListener)` 优先、`connect(WifiConfiguration, ActionListener)` 兜底；
 * - `allowAutojoin(int, boolean)` 与 `forget(int, ActionListener)`。
 * 真实 `WifiConfiguration` 与 `WifiManager` 差异全部由方法/字段反射吸收。
 */
internal class TemporaryWifiReflectiveGateway(
    private val listenerClass: Class<*>? =
        runCatching { Class.forName("android.net.wifi.WifiManager\$ActionListener") }.getOrNull(),
    private val log: (String) -> Unit = {},
    private val connectTimeoutMs: Long = CONNECT_CALLBACK_TIMEOUT_MS,
    private val forgetTimeoutMs: Long = FORGET_CALLBACK_TIMEOUT_MS,
) {
    data class ConnectResult(
        val ok: Boolean,
        val reason: String,
    )

    fun readPrivilegedConfiguredNetworks(wifiManager: Any): List<Any>? {
        val method =
            methodsNamed(wifiManager, "getPrivilegedConfiguredNetworks")
                .firstOrNull { it.parameterTypes.isEmpty() }
                ?: return null
        val result =
            try {
                invokeReflective(wifiManager, method)
            } catch (t: Throwable) {
                log("temporary wifi: getPrivilegedConfiguredNetworks failed: ${t.javaClass.simpleName}")
                return null
            }
        return when (result) {
            is List<*> -> result.filterNotNull()
            is Array<*> -> result.filterNotNull()
            else -> null
        }
    }

    fun addNetwork(
        wifiManager: Any,
        config: Any,
        uid: Int,
    ): Int? {
        for (method in methodsNamed(wifiManager, "addNetworkPrivileged")) {
            val params = method.parameterTypes
            val args: Array<Any?> =
                when {
                    params.size == 1 -> arrayOf(config)
                    params.size == 2 && isIntType(params[1]) -> arrayOf(config, uid)
                    else -> continue
                }
            val result =
                try {
                    invokeReflective(wifiManager, method, *args)
                } catch (t: Throwable) {
                    log("temporary wifi: addNetworkPrivileged(${params.size}) failed: ${t.javaClass.simpleName}")
                    continue
                }
            val netId = parseAddNetworkResult(result)
            if (netId != null && netId >= 0) {
                log("temporary wifi: addNetworkPrivileged ok netId=$netId arity=${params.size}")
                return netId
            }
        }
        // 注意：绝不回退 updateNetwork。updateNetwork 会按 SSID/配置匹配修改既有用户配置，
        // 不是新建 API；失败时返回 null 让上层回退 cmd wifi connect-network 或默认流程。
        log("temporary wifi: addNetworkPrivileged unavailable or failed")
        return null
    }

    /** connect 前确认存在可用的反射 connect(int|config, ActionListener) 签名。 */
    fun hasConnectMethod(
        wifiManager: Any,
        config: Any?,
    ): Boolean = selectConnectMethod(wifiManager, config) != null

    /** forget 前确认存在可用的反射 forget(int, ActionListener) 签名。 */
    fun hasForgetMethod(wifiManager: Any): Boolean {
        val iface = listenerClass ?: return false
        return methodsNamed(wifiManager, "forget").any {
            it.parameterTypes.size == 2 &&
                isIntType(it.parameterTypes[0]) &&
                iface.isAssignableFrom(it.parameterTypes[1])
        }
    }

    /** allowAutojoin 前确认存在反射 allowAutojoin(int, boolean) 签名。 */
    fun hasAllowAutojoinMethod(wifiManager: Any): Boolean =
        methodsNamed(wifiManager, "allowAutojoin").any {
            it.parameterTypes.size == 2 &&
                isIntType(it.parameterTypes[0]) &&
                isBooleanType(it.parameterTypes[1])
        }

    fun setAllowAutojoin(
        wifiManager: Any,
        netId: Int,
        allow: Boolean,
    ): Boolean {
        val method =
            methodsNamed(wifiManager, "allowAutojoin").firstOrNull {
                it.parameterTypes.size == 2 &&
                    isIntType(it.parameterTypes[0]) &&
                    isBooleanType(it.parameterTypes[1])
            } ?: run {
                log("temporary wifi: allowAutojoin method unavailable netId=$netId")
                return false
            }
        return try {
            val result = invokeReflective(wifiManager, method, netId, allow)
            when (result) {
                is Boolean -> result
                is Number -> result.toInt() != 0
                null -> true
                else -> true
            }
        } catch (t: Throwable) {
            log("temporary wifi: allowAutojoin failed netId=$netId err=${t.javaClass.simpleName}")
            false
        }
    }

    fun forgetNetwork(
        wifiManager: Any,
        netId: Int,
    ): Boolean {
        val iface = listenerClass ?: return false
        val method =
            methodsNamed(wifiManager, "forget").firstOrNull {
                it.parameterTypes.size == 2 &&
                    isIntType(it.parameterTypes[0]) &&
                    iface.isAssignableFrom(it.parameterTypes[1])
            } ?: return false
        val latch = CountDownLatch(1)
        val success = AtomicBoolean(false)
        val listener =
            newActionListener(
                onSuccess = {
                    success.set(true)
                    latch.countDown()
                },
                onFailure = { latch.countDown() },
            ) ?: return false
        return try {
            invokeReflective(wifiManager, method, netId, listener)
            val completed = latch.await(forgetTimeoutMs, TimeUnit.MILLISECONDS)
            val ok = completed && success.get()
            log("temporary wifi: forget netId=$netId ok=$ok completed=$completed")
            ok
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            log("temporary wifi: forget netId=$netId interrupted")
            false
        } catch (t: Throwable) {
            log("temporary wifi: forget netId=$netId err=${t.javaClass.simpleName}")
            false
        }
    }

    private fun selectConnectMethod(
        wifiManager: Any,
        config: Any?,
    ): Pair<Method, Any>? {
        val iface = listenerClass ?: return null
        val candidates =
            methodsNamed(wifiManager, "connect").filter {
                it.parameterTypes.size == 2 && iface.isAssignableFrom(it.parameterTypes[1])
            }
        val intConnect = candidates.firstOrNull { isIntType(it.parameterTypes[0]) }
        if (intConnect != null) return intConnect to 0 // 参数值由调用方按 netId 替换
        val configConnect =
            config?.let { target ->
                candidates.firstOrNull { it.parameterTypes[0].isAssignableFrom(target.javaClass) }
            }
        return configConnect?.let { it to config!! }
    }

    fun connectNetwork(
        wifiManager: Any,
        netId: Int,
        config: Any?,
    ): ConnectResult {
        val iface = listenerClass ?: return ConnectResult(false, "listener_unavailable")
        val selected: Pair<Method, Any> =
            when (val match = selectConnectMethod(wifiManager, config)) {
                null -> return ConnectResult(false, "connect_method_unavailable")
                else -> {
                    val method = match.first
                    if (isIntType(method.parameterTypes[0])) method to netId else match
                }
            }
        val latch = CountDownLatch(1)
        val success = AtomicBoolean(false)
        val failureReason = AtomicInteger(-1)
        val listener =
            newActionListener(
                onSuccess = {
                    success.set(true)
                    latch.countDown()
                },
                onFailure = { reason ->
                    failureReason.set(reason)
                    latch.countDown()
                },
            ) ?: return ConnectResult(false, "listener_unavailable")
        try {
            invokeReflective(wifiManager, selected.first, selected.second, listener)
        } catch (t: Throwable) {
            log("temporary wifi: connect invoke failed netId=$netId err=${t.javaClass.simpleName}")
            return ConnectResult(false, "connect_invoke_failed")
        }
        val completed =
            try {
                latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        return when {
            completed && success.get() -> ConnectResult(true, "success")
            completed -> ConnectResult(false, "rejected_${failureReason.get()}")
            else -> {
                // 回调超时按失败处理并交给上层回滚/回退，绝不在未确认连接时声称成功。
                log("temporary wifi: connect timeout netId=$netId")
                ConnectResult(false, "timeout")
            }
        }
    }

    private fun parseAddNetworkResult(result: Any?): Int? {
        if (result == null) return null
        if (result is Number) return result.toInt()
        val status = (readFieldValue(result, "statusCode") as? Number)?.toInt()
        if (status != null && status != 0) {
            log("temporary wifi: addNetworkPrivileged status=$status")
            return null
        }
        return (readFieldValue(result, "networkId") as? Number)?.toInt()
    }

    private fun newActionListener(
        onSuccess: () -> Unit,
        onFailure: (Int) -> Unit,
    ): Any? {
        val iface = listenerClass ?: return null
        val handler =
            InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onSuccess" -> {
                        onSuccess()
                        null
                    }

                    "onFailure" -> {
                        onFailure((args?.firstOrNull() as? Number)?.toInt() ?: -1)
                        null
                    }

                    "toString" -> "mcarplay-wifi-action-listener"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
        val loader = iface.classLoader ?: TemporaryWifiReflectiveGateway::class.java.classLoader
        return runCatching {
            Proxy.newProxyInstance(loader, arrayOf(iface), handler)
        }.onFailure { log("temporary wifi: ActionListener proxy failed: ${it.javaClass.simpleName}") }.getOrNull()
    }

    private fun methodsNamed(
        receiver: Any,
        name: String,
    ): List<Method> {
        val cls = receiver.javaClass
        val seen = LinkedHashMap<String, Method>()
        val publicMethods = runCatching { cls.methods.toList() }.getOrElse { emptyList() }
        val declaredMethods = runCatching { cls.declaredMethods.toList() }.getOrElse { emptyList() }
        (publicMethods + declaredMethods).forEach { method ->
            if (method.name == name) {
                seen.putIfAbsent(method.toString(), method)
            }
        }
        return seen.values.toList()
    }

    private fun invokeReflective(
        receiver: Any,
        method: Method,
        vararg args: Any?,
    ): Any? {
        runCatching { method.isAccessible = true }
        return method.invoke(receiver, *args)
    }

    private fun readFieldValue(
        instance: Any,
        name: String,
    ): Any? {
        var cls: Class<*>? = instance.javaClass
        while (cls != null) {
            val field = runCatching { cls.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                return runCatching {
                    field.isAccessible = true
                    field.get(instance)
                }.getOrNull()
            }
            cls = cls.superclass
        }
        return null
    }

    private fun isIntType(type: Class<*>): Boolean = type == Integer.TYPE || type == Integer::class.java

    private fun isBooleanType(type: Class<*>): Boolean = type == java.lang.Boolean.TYPE || type == java.lang.Boolean::class.java

    private companion object {
        const val CONNECT_CALLBACK_TIMEOUT_MS = 6_000L
        const val FORGET_CALLBACK_TIMEOUT_MS = 5_000L
    }
}
