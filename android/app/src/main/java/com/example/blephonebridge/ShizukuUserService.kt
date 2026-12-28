
package com.example.blephonebridge

import android.os.Process
import android.system.Os
import android.util.Log

class ShizukuUserService : IShizukuService.Stub() {

    override fun getIdentity(): String {
        return try {
            "PID=${Os.getpid()}\nUID=${Os.getuid()}\n" +
                "进程身份=${if (Os.getuid() == 2000) "ADB Shell" else if (Os.getuid() == 0) "Root" else "其他身份"}"
        } catch (e: Exception) {
            "身份读取失败：${e.message}"
        }
    }

    override fun destroy() {
        Log.i("BLEPhoneBridge", "Shizuku 服务退出")
        Process.killProcess(Process.myPid())
    }
}
