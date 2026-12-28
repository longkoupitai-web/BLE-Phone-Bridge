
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

        return identity + "\n\n" + getHotspotDiagnostics()
    }

    // 精简检测热点相关系统命令
    private fun getHotspotDiagnostics(): String {
        return try {
            val command = """
                echo '===== Wi-Fi热点相关命令 ====='
                cmd wifi help 2>&1 | grep -i -E 'hotspot|softap|tether|wifi-enabled|status' | head -n 12

                echo '===== Tethering命令 ====='
                cmd tethering help 2>&1 | head -n 18

                echo '===== 相关系统服务 ====='
                service list 2>&1 | grep -i -E 'wifi|tether|connectivity' | head -n 15
            """.trimIndent()

            val process = ProcessBuilder(
                "sh", "-c", command
            )
                .redirectErrorStream(true)
                .start()

            val output = process.inputStream
                .bufferedReader()
                .use { it.readText() }

            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                "热点命令检测超时"
            } else {
                "热点检测结果：\n" + output.take(2200)
            }

        } catch (e: Exception) {
            "热点检测失败：${e.javaClass.simpleName}\n${e.message}"
        }
    }

    override fun destroy() {
        Log.i("BLEPhoneBridge", "Shizuku 服务退出")
        Process.killProcess(Process.myPid())
    }
}
