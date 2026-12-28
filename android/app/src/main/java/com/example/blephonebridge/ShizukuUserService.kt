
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

    // 读取 Shell 权限和热点服务信息
    private fun getPermissionDiagnostics(): String {
        val command = """
            echo '===== Shell权限信息 ====='
            dumpsys package com.android.shell 2>&1 | grep -i -E -C 1 'TETHER_PRIVILEGED|NETWORK_SETTINGS'

            echo '===== Connectivity命令 ====='
            cmd connectivity help 2>&1 | head -n 8

            echo '===== Tethering热点状态 ====='
            dumpsys tethering 2>&1 | grep -i -E 'wifi|softap|tether|error|entitlement|upstream' | head -n 16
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

            "热点权限检测结果：\n" +
                if (output.isBlank()) "没有读取到相关信息" else output.take(1800)

        } catch (e: Exception) {
            "权限检测失败：${e.javaClass.simpleName}\n${e.message}"
        }
    }

    override fun destroy() {
        Log.i("BLEPhoneBridge", "Shizuku 服务退出")
        Process.killProcess(Process.myPid())
    }
}
