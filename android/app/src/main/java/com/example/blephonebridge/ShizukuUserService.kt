package com.example.blephonebridge

import android.content.Context
import android.os.Process
import android.system.Os
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ShizukuUserService(
    private val context: Context
) : IShizukuService.Stub() {

    override fun getIdentity(): String {
        val identity = try {
            "PID=${Os.getpid()}\nUID=${Os.getuid()}\n" +
                "进程身份=${when (Os.getuid()) {
                    0 -> "Root"
                    2000 -> "ADB Shell"
                    else -> "其他身份"
                }}"
        } catch (e: Exception) {
            "身份读取失败：${e.message}"
        }

        return identity +
            "\n\n" + getTetheringDiagnostics() +
            "\n\n" + getWifiHotspotStatus()
    }

    // 读取当前 Wi-Fi 移动热点的真实共享状态
    private fun getWifiHotspotStatus(): String {
        val result = StringBuilder()

        result.append("===== 移动热点真实状态 =====\n")

        return try {
            val manager = context.getSystemService("tethering")
                ?: return "===== 移动热点真实状态 =====\nTetheringManager 获取失败"

            val tetheringClass =
                Class.forName("android.net.TetheringManager")

            // 读取当前正在进行网络共享的接口
            val tetheredMethod =
                tetheringClass.getMethod("getTetheredIfaces")

            val tetheredIfaces =
                tetheredMethod.invoke(manager) as? Array<*>
                    ?: return "===== 移动热点真实状态 =====\n接口列表读取失败"

            // 读取系统配置的 Wi-Fi 热点接口匹配规则
            val regexMethod =
                tetheringClass.getMethod("getTetherableWifiRegexs")

            val wifiRegexes =
                regexMethod.invoke(manager) as? Array<*>
                    ?: return "===== 移动热点真实状态 =====\nWi-Fi 接口规则读取失败"

            val wifiInterfaces = tetheredIfaces
                .filterIsInstance<String>()
                .filter { iface ->
                    wifiRegexes
                        .filterIsInstance<String>()
                        .any { pattern ->
                            try {
                                Regex(pattern).matches(iface)
                            } catch (_: Exception) {
                                false
                            }
                        }
                }

            result.append(
                "当前共享接口：" +
                    if (tetheredIfaces.isEmpty()) "无" else
                        tetheredIfaces.joinToString(", ")
            )
            result.append("\n")

            result.append(
                "Wi-Fi 热点接口：" +
                    if (wifiInterfaces.isEmpty()) "无" else
                        wifiInterfaces.joinToString(", ")
            )
            result.append("\n")

            result.append(
                "移动热点状态：" +
                    if (wifiInterfaces.isNotEmpty()) "已开启" else "未开启"
            )

            result.toString()

        } catch (e: Exception) {
            val cause = if (
                e is InvocationTargetException
            ) {
                e.targetException
            } else {
                e.cause ?: e
            }

            result.append(
                "状态读取失败：${cause.javaClass.simpleName}\n"
            )
            result.append(cause.message ?: "未知错误")
            result.toString()
        }
    }

    // 执行热点开启或关闭
    override fun controlHotspot(enable: Boolean): String {
        return try {
            val manager = context.getSystemService("tethering")
                ?: return "FAILED|TetheringManager 获取失败"

            val tetheringClass = Class.forName("android.net.TetheringManager")

            if (enable) {
                startHotspot(manager, tetheringClass)
            } else {
                stopHotspot(manager, tetheringClass)
            }
        } catch (e: Exception) {
            val cause = if (e is InvocationTargetException) {
                e.targetException
            } else {
                e.cause ?: e
            }

            Log.e("BLEPhoneBridge", "热点控制失败", cause)
            "FAILED|${cause.javaClass.simpleName}:${cause.message ?: "未知错误"}"
        }
    }

    // 启动 Wi-Fi 热点，并等待系统回调
    private fun startHotspot(
        manager: Any,
        tetheringClass: Class<*>
    ): String {
        val method = tetheringClass.methods.firstOrNull {
            it.name == "startTethering" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                Executor::class.java.isAssignableFrom(it.parameterTypes[1]) &&
                it.parameterTypes[2].isInterface
        } ?: return "FAILED|未找到兼容的 startTethering 方法"

        val callbackClass = method.parameterTypes[2]
        val latch = CountDownLatch(1)
        val callbackResult = AtomicReference<String>("FAILED|系统未返回结果")

        val callback = Proxy.newProxyInstance(
            callbackClass.classLoader,
            arrayOf(callbackClass)
        ) { proxy, callbackMethod, args ->

            when (callbackMethod.name) {
                "onTetheringStarted" -> {
                    callbackResult.set("SUCCESS")
                    latch.countDown()
                    null
                }

                "onTetheringFailed" -> {
                    val errorCode = args?.firstOrNull()?.toString() ?: "未知"
                    callbackResult.set("FAILED|系统错误代码：$errorCode")
                    latch.countDown()
                    null
                }

                "toString" -> "BLEPhoneBridgeTetheringCallback"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> null
            }
        }

        val executor = Executor { runnable ->
            Thread(runnable, "BLE-Tethering-Callback").start()
        }

        method.invoke(manager, 0, executor, callback)

        if (!latch.await(30, TimeUnit.SECONDS)) {
            return "FAILED|等待热点启动结果超时"
        }

        return callbackResult.get()
    }

    // 停止 Wi-Fi 热点
    private fun stopHotspot(
        manager: Any,
        tetheringClass: Class<*>
    ): String {
        val method = tetheringClass.methods.firstOrNull {
            it.name == "stopTethering" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: return "FAILED|未找到 stopTethering 方法"

        // 0 表示 Wi-Fi Tethering
        method.invoke(manager, 0)

        // 该系统接口没有停止完成回调。
        // 此处只能确认系统接受了停止请求，不能确认热点已经关闭。
        return "REQUESTED|系统已接受热点关闭请求，尚未验证最终状态"
    }

    // 检测 TetheringManager 是否可以从 Shizuku 服务访问
    private fun getTetheringDiagnostics(): String {
        val result = StringBuilder()

        result.append("===== Context 信息 =====\n")

        try {
            result.append("Package=${context.packageName}\n")
            result.append("OpPackage=${context.opPackageName}\n")
        } catch (e: Exception) {
            result.append("Context 信息读取失败：${e.message}\n")
        }

        result.append("\n===== TetheringManager 检测 =====\n")

        try {
            val manager = context.getSystemService("tethering")

            if (manager == null) {
                result.append("TetheringManager：获取失败，返回 null\n")
            } else {
                result.append("TetheringManager：获取成功\n")
                result.append("实际类型：${manager.javaClass.name}\n")

                val tetheringClass =
                    Class.forName("android.net.TetheringManager")

                result.append("系统类加载：成功\n")

                val methods = tetheringClass.methods.filter {
                    it.name == "startTethering" ||
                        it.name == "stopTethering"
                }

                if (methods.isEmpty()) {
                    result.append("没有找到公开的热点启动或停止方法\n")
                } else {
                    result.append("发现的方法：\n")

                    methods.forEach { method ->
                        val parameters = method.parameterTypes.joinToString {
                            it.simpleName
                        }

                        result.append(
                            "${method.name}($parameters)\n"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            result.append(
                "接口检测异常：${e.javaClass.simpleName}\n"
            )
            result.append("${e.message}\n")
        }

        result.append("\n===== 系统 Tethering 服务 =====\n")

        val command = """
            service check tethering 2>&1
            dumpsys tethering 2>&1 | head -n 18
        """.trimIndent()

        try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                result.append("系统服务检测超时\n")
            } else {
                val output = process.inputStream
                    .bufferedReader()
                    .use { it.readText() }

                result.append(output.take(1200))
            }
        } catch (e: Exception) {
            result.append("系统服务检测失败：${e.message}\n")
        }

        return result.toString().take(3000)
    }

    override fun destroy() {
        Log.i("BLEPhoneBridge", "Shizuku 服务退出")
        Process.killProcess(Process.myPid())
    }
}
