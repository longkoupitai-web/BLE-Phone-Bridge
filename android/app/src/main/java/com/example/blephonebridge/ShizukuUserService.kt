
package com.example.blephonebridge

import android.content.Context
import android.os.Process
import android.system.Os
import android.util.Log
import java.util.concurrent.TimeUnit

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

        return identity + "\n\n" + getTetheringDiagnostics()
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
                result.append(
                    "TetheringManager：获取成功\n"
                )

                result.append(
                    "实际类型：${manager.javaClass.name}\n"
                )

                val tetheringClass =
                    Class.forName("android.net.TetheringManager")

                result.append(
                    "系统类加载：成功\n"
                )

                val methods = tetheringClass.methods
                    .filter {
                        it.name == "startTethering" ||
                        it.name == "stopTethering"
                    }

                if (methods.isEmpty()) {
                    result.append(
                        "没有找到公开的热点启动或停止方法\n"
                    )
                } else {
                    result.append("发现的方法：\n")

                    methods.forEach { method ->
                        val parameters =
                            method.parameterTypes.joinToString {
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
            result.append(
                "系统服务检测失败：${e.message}\n"
            )
        }

        return result.toString().take(3000)
    }

    override fun destroy() {
        Log.i("BLEPhoneBridge", "Shizuku 服务退出")
        Process.killProcess(Process.myPid())
    }
}
