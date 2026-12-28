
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

        return identity + "\n\n" + getTetheringDiagnostics()
    }

    // 检测系统热点服务是否可以访问
    private fun getTetheringDiagnostics(): String {
        val command = """
            echo '===== Tethering服务检查 ====='
            service check tethering 2>&1

            echo '===== 系统服务列表 ====='
            service list 2>&1 | grep -i -E 'tethering|connectivity|wifi'

            echo '===== Tethering服务运行状态 ====='
            dumpsys tethering 2>&1 | head -n 45

            echo '===== 热点相关权限 ====='
            dumpsys package com.android.shell 2>&1 |
                grep -i -A 1 -E 'TETHER_PRIVILEGED|NETWORK_SETTINGS' |
                head -n 12
        """.trimIndent()

        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return "系统热点服务检测超时"
            }

            val output = process.inputStream
                .bufferedReader()
                .use { it.readText() }

            "热点服务检测结果：\n" +
                if (output.isBlank()) {
                    "没有读取到系统服务信息"
                } else {
                    output.take(3000)
                }

        } catch (e: Exception) {
            "检测失败：${e.javaClass.simpleName}\n${e.message}"
        }
    }

    override fun destroy() {
        Log.i("BLEPhoneBridge", "Shizuku 服务退出")
        Process.killProcess(Process.myPid())
    }
}
