package com.mcarplay.app.shizuku

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shizuku 临时 Wi-Fi 的 WifiManager 反射分发器（Android 12–17 / API 31–36 签名兼容）。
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
        val update = methodsNamed(wifiManager, "updateNetwork").firstOrNull { it.parameterTypes.size == 1 } ?: return null
        val updated =
            try {
                invokeReflective(wifiManager, update, config) as? Int
            } catch (t: Throwable) {
                log("temporary wifi: updateNetwork failed: ${t.javaClass.simpleName}")
                null
            }
        if (updated != null && updated >= 0) {
            log("temporary wifi: updateNetwork ok netId=$updated")
            return updated
        }
        return null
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
            } ?: return false
        return try {
            val result = invokeReflective(wifiManager, method, netId, allow)
            when (result) {
                is Boolean -> result
                is Number -> result.toInt() != 0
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
            val completed = latch.await(FORGET_CALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val ok = completed && success.get()
            log("temporary wifi: forget netId=$netId ok=$ok completed=$completed")
            ok
        } catch (t: Throwable) {
            log("temporary wifi: forget netId=$netId err=${t.javaClass.simpleName}")
            false
        }
    }

    fun connectNetwork(
        wifiManager: Any,
        netId: Int,
        config: Any?,
    ): ConnectResult {
        val iface = listenerClass ?: return ConnectResult(false, "listener_unavailable")
        val candidates =
            methodsNamed(wifiManager, "connect").filter {
                it.parameterTypes.size == 2 && iface.isAssignableFrom(it.parameterTypes[1])
            }
        val intConnect = candidates.firstOrNull { isIntType(it.parameterTypes[0]) }
        val configConnect =
            config?.let { target ->
                candidates.firstOrNull { it.parameterTypes[0].isAssignableFrom(target.javaClass) }
            }
        val selected: Pair<Method, Any> =
            when {
                intConnect != null -> intConnect to netId
                configConnect != null -> configConnect to config!!
                else -> return ConnectResult(false, "connect_method_unavailable")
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
                latch.await(CONNECT_CALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        return when {
            completed && success.get() -> ConnectResult(true, "success")
            completed -> ConnectResult(false, "rejected_${failureReason.get()}")
            else -> {
                log("temporary wifi: connect pending netId=$netId")
                ConnectResult(true, "pending")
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
