
package com.example.blephonebridge

import android.os.Process
import android.system.Os
import android.util.Log
import java.util.concurrent.TimeUnit

class ShizukuUserService : IShizukuService.Stub() {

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

        return identity + "\n\n" + getPermissionDiagnostics()
    }

    // 检测热点权限和系统网络服务，不修改任何设置
    private fun getPermissionDiagnostics(): String {
        val command = """
            echo '===== 热点权限 ====='
            echo -n 'TETHER_PRIVILEGED: '
            cmd package check-permission android.permission.TETHER_PRIVILEGED com.android.shell 0 2>&1

            echo -n 'NETWORK_SETTINGS: '
            cmd package check-permission android.permission.NETWORK_SETTINGS com.android.shell 0 2>&1

            echo '===== Connectivity命令 ====='
            cmd connectivity help 2>&1 | head -n 8

            echo '===== Tethering服务状态 ====='
            dumpsys tethering 2>&1 | head -n 12
        """.trimIndent()

        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return "权限检测超时，请重新测试"
            }

            val output = process.inputStream
                .bufferedReader()
                .use { it.readText() }

            "热点权限检测结果：\n" + output.take(1800)

        } catch (e: Exception) {
            "权限检测失败：${e.javaClass.simpleName}\n${e.message}"
        }
    }

    override fun destroy() {
        Log.i("BLEPhoneBridge", "Shizuku 服务退出")
        Process.killProcess(Process.myPid())
    }
}
