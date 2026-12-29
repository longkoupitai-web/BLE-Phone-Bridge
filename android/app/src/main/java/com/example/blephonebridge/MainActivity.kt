
package com.example.blephonebridge

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelUuid
import android.os.RemoteException
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {

    private val serviceUUID =
        UUID.fromString("7B2E0001-6A4D-4C8F-9B21-1234567890AB")

    private val characteristicUUID =
        UUID.fromString("7B2E0002-6A4D-4C8F-9B21-1234567890AB")

    private val cccdUUID =
        UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    private val shizukuRequestCode = 200

    private lateinit var statusText: TextView
    private lateinit var messageText: TextView
    private lateinit var shizukuText: TextView

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var characteristic: BluetoothGattCharacteristic? = null
    private var connectedDevice: BluetoothDevice? = null
    private var subscribed = false

    // BLE 回传队列：每次只发送一个 Indication
    private val outgoingQueue = ArrayDeque<ByteArray>()
    private var indicationInFlight = false

    // Shizuku 特权服务
    private var shizukuService: IShizukuService? = null
    private var userServiceBound = false
    private var debugRequestActive = false
    // 热点控制指令状态
    private var pendingHotspotCommand: String? = null
    private var hotspotCommandActive = false
    private var pendingDiagnosticsReport: String? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(this, ShizukuUserService::class.java)
        )
            .daemon(false)
            .tag("ble-phone-bridge-service")
            .version(2)
            .processNameSuffix("bridge")
    }

    private val userServiceConnection =
        object : ServiceConnection {

            override fun onServiceConnected(
                name: ComponentName?,
                service: IBinder?
            ) {
                val remote = IShizukuService.Stub.asInterface(service)

                if (remote == null) {
                    shizukuService = null
                    userServiceBound = false
                    pendingDiagnosticsReport = null
                    shizukuText.text = "特权服务连接失败：返回空接口"
                    finishDebugResult("特权服务连接失败：返回空接口")
                    return
                }

                shizukuService = remote
                userServiceBound = true

                val pendingCommand = pendingHotspotCommand
                val pendingReport = pendingDiagnosticsReport
                if (pendingCommand != null) {
                    pendingHotspotCommand = null
                    executeHotspotCommand(remote, pendingCommand)
                } else if (pendingReport != null) {
                    pendingDiagnosticsReport = null
                    readDeviceDiagnostics(remote, pendingReport)
                } else {
                    shizukuText.text = "Shizuku 特权服务已连接"
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                shizukuService = null
                userServiceBound = false
                shizukuText.text = "Shizuku 特权服务已断开"
                pendingDiagnosticsReport = null
                finishDebugResult("Shizuku 特权服务已断开")

                val pendingCommand = pendingHotspotCommand
                if (pendingCommand != null) {
                    pendingHotspotCommand = null
                    finishHotspotCommand(
                        pendingCommand,
                        "FAILED|Shizuku 服务连接中断"
                    )
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                shizukuService = null
                userServiceBound = false
                shizukuText.text = "Shizuku 服务绑定已失效"
                pendingDiagnosticsReport = null
                finishDebugResult("Shizuku 服务绑定已失效")

                val pendingCommand = pendingHotspotCommand
                if (pendingCommand != null) {
                    pendingHotspotCommand = null
                    finishHotspotCommand(
                        pendingCommand,
                        "FAILED|Shizuku 服务连接中断"
                    )
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                shizukuService = null
                userServiceBound = false
                shizukuText.text = "Shizuku 返回了空服务"
                pendingDiagnosticsReport = null
                finishDebugResult("Shizuku 返回了空服务")

                val pendingCommand = pendingHotspotCommand
                if (pendingCommand != null) {
                    pendingHotspotCommand = null
                    finishHotspotCommand(
                        pendingCommand,
                        "FAILED|Shizuku 服务连接中断"
                    )
                }
            }
        }

    private val binderReceivedListener =
        Shizuku.OnBinderReceivedListener {
            updateShizukuStatus()
        }

    private val binderDeadListener =
        Shizuku.OnBinderDeadListener {
            runOnUiThread {
                shizukuText.text = "Shizuku 服务已断开"
                shizukuService = null
                userServiceBound = false
                pendingDiagnosticsReport = null
            }
            finishDebugResult("Shizuku 服务已断开")
        }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener {
                requestCode, grantResult ->

            if (requestCode == shizukuRequestCode) {
                runOnUiThread {
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        shizukuText.text = "Shizuku 授权成功"
                        updateShizukuStatus()
                    } else {
                        shizukuText.text = "Shizuku 授权被拒绝"
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }

        statusText = TextView(this).apply {
            textSize = 18f
            text = "正在启动 BLE"
        }

        messageText = TextView(this).apply {
            textSize = 22f
            text = "收到的信息：暂无"
        }

        shizukuText = TextView(this).apply {
            textSize = 18f
            text = "正在检测 Shizuku"
        }

        val shizukuButton = Button(this).apply {
            text = "申请 Shizuku 授权"
            setOnClickListener {
                requestShizukuPermission()
            }
        }

        val refreshButton = Button(this).apply {
            text = "检测 Shizuku 状态"
            setOnClickListener {
                updateShizukuStatus()
            }
        }

        // 三星端不再显示“连接并测试特权服务”和“启动蓝牙接收”
        // 特权服务测试改由 iPhone 端按钮发起
        layout.addView(statusText)
        layout.addView(messageText)
        layout.addView(shizukuText)
        layout.addView(shizukuButton)
        layout.addView(refreshButton)

        setContentView(layout)

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        updateShizukuStatus()

        // 打开 App 后自动发起 UserService 绑定
        startUserServiceOnAppLaunch()

        // 保留自动启动：打开 App 后自动开启 BLE 服务
        checkPermissionsAndStart()
    }

    private fun updateShizukuStatus() {
        runOnUiThread {
            try {
                if (!Shizuku.pingBinder()) {
                    shizukuText.text = "Shizuku 未运行或尚未连接"
                    return@runOnUiThread
                }

                if (Shizuku.checkSelfPermission() !=
                    PackageManager.PERMISSION_GRANTED) {
                    shizukuText.text =
                        "Shizuku 正在运行，但 App 尚未获得授权"
                    return@runOnUiThread
                }

                val uid = Shizuku.getUid()
                val identity = when (uid) {
                    0 -> "Root（UID 0）"
                    2000 -> "ADB Shell（UID 2000）"
                    else -> "其他身份（UID $uid）"
                }

                shizukuText.text =
                    "Shizuku 已连接\n授权成功\n运行身份：$identity"

            } catch (e: Exception) {
                shizukuText.text = "Shizuku 检测失败：${e.message}"
            }
        }
    }

    // 打开 App 时自动发起 UserService 绑定请求
    private fun startUserServiceOnAppLaunch() {
        try {
            if (!Shizuku.pingBinder()) {
                return
            }
            if (Shizuku.checkSelfPermission() !=
                PackageManager.PERMISSION_GRANTED) {
                return
            }
            if (shizukuService != null || userServiceBound) {
                return
            }
            Shizuku.bindUserService(
                userServiceArgs,
                userServiceConnection
            )
            userServiceBound = true
            shizukuText.text = "已发起 Shizuku UserService 启动请求"
        } catch (e: Exception) {
            userServiceBound = false
            shizukuText.text =
                "UserService 启动请求失败：${e.message}"
        }
    }

    private fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                shizukuText.text = "Shizuku 未运行，请先启动 Shizuku"
                return
            }

            if (Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED) {
                updateShizukuStatus()
                return
            }

            Shizuku.requestPermission(shizukuRequestCode)
            shizukuText.text = "已发送授权请求，请在 Shizuku 窗口中确认"

        } catch (e: Exception) {
            shizukuText.text = "申请授权失败：${e.message}"
        }
    }

    // 读取特权服务身份和系统检测信息
    private fun readServiceIdentity(remote: IShizukuService) {
        shizukuText.text = "特权服务已连接，正在读取检测信息……"

        Thread {
            val result = try {
                remote.getIdentity()
            } catch (e: RemoteException) {
                "远程调用失败：${e.message}"
            } catch (e: Exception) {
                "身份读取异常：${e.javaClass.simpleName}\n${e.message}"
            }

            runOnUiThread {
                if (shizukuService === remote) {
                    shizukuText.text = "Shizuku 特权服务测试结果：\n$result"
                }
            }

            if (debugRequestActive) {
                finishDebugResult(result)
            }
        }.start()
    }

    // 由 iPhone 发起只读状态查询，不主动启动 Shizuku 特权服务
    private fun runStatusQueryFromIPhone() {
        if (debugRequestActive) {
            sendDebugResult("已有一项状态检测或特权服务测试正在进行，请稍候。")
            return
        }

        debugRequestActive = true

        val report = StringBuilder()

        report.appendLine("===== 三星手机状态 =====")

        // BLE 连接状态
        report.appendLine(
            "BLE 连接状态：" +
                if (connectedDevice != null) "已连接" else "未连接"
        )

        // BLE 回传订阅状态
        report.appendLine(
            "BLE 回传订阅：" +
                if (subscribed) "已开启" else "未开启"
        )

        // Shizuku Binder 状态
        val binderRunning = try {
            Shizuku.pingBinder()
        } catch (e: Exception) {
            false
        }

        report.appendLine(
            "Shizuku 运行状态：" +
                if (binderRunning) "正在运行" else "未运行或连接中断"
        )

        if (!binderRunning) {
            finishDebugResult(report.toString())
            return
        }

        // Shizuku 授权状态
        val permissionGranted = try {
            Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            report.appendLine("Shizuku 授权检查异常：${e.message}")
            finishDebugResult(report.toString())
            return
        }

        report.appendLine(
            "App 授权状态：" +
                if (permissionGranted) "已授权" else "未授权"
        )

        if (!permissionGranted) {
            finishDebugResult(report.toString())
            return
        }

        // Shizuku 运行身份
        val uid = try {
            Shizuku.getUid()
        } catch (e: Exception) {
            report.appendLine("UID 获取失败：${e.message}")
            -1
        }

        val identity = when (uid) {
            0 -> "Root"
            2000 -> "ADB Shell"
            -1 -> "获取失败"
            else -> "其他身份"
        }

        report.appendLine("Shizuku UID：$uid")
        report.appendLine("运行身份：$identity")

        // 检查已经连接的特权服务，不主动启动或重新绑定
        val remote = shizukuService

        report.appendLine(
            "特权服务状态：" +
                if (remote != null) "已连接" else "未连接"
        )

        report.appendLine(
            "特权服务绑定状态：" +
                if (userServiceBound) "已绑定" else "未绑定"
        )

        if (remote == null) {
            finishDebugResult(report.toString())
            return
        }

        // 在后台线程读取特权服务及 Tethering 诊断信息
        Thread {
            val serviceInfo = try {
                remote.getIdentity()
            } catch (e: Exception) {
                "特权服务信息读取失败：${e.javaClass.simpleName}\n${e.message}"
            }

            report.appendLine()
            report.appendLine("===== 特权服务及网络共享诊断 =====")
            report.appendLine(serviceInfo)

            finishDebugResult(report.toString())
        }.start()
    }

    // 由 iPhone 发起 Shizuku 测试
    private fun runShizukuTestFromIPhone() {
        if (debugRequestActive) {
            sendDebugResult("已有一项特权服务测试正在进行，请稍候。")
            return
        }

        debugRequestActive = true

        if (!Shizuku.pingBinder()) {
            finishDebugResult(
                "Shizuku 未运行或尚未连接。\n请先在三星手机上启动 Shizuku。"
            )
            return
        }

        if (Shizuku.checkSelfPermission() !=
            PackageManager.PERMISSION_GRANTED) {
            finishDebugResult(
                "Shizuku 正在运行，但 BLE Phone Bridge 尚未获得授权。\n" +
                    "请在三星端点击“申请 Shizuku 授权”并确认。"
            )
            return
        }

        val currentService = shizukuService

        if (currentService != null) {
            readServiceIdentity(currentService)
            return
        }

        if (userServiceBound) {
            sendDebugText("正在等待 Shizuku 特权服务连接……")
            return
        }

        runOnUiThread {
            shizukuText.text = "正在由 iPhone 请求启动特权服务……"
        }

        try {
            sendDebugText("Shizuku 已运行，授权检查通过。")
            sendDebugText("正在启动 Shizuku UserService……")

            Shizuku.bindUserService(
                userServiceArgs,
                userServiceConnection
            )

            userServiceBound = true

        } catch (e: Exception) {
            userServiceBound = false
            finishDebugResult(
                "启动特权服务失败：${e.javaClass.simpleName}\n${e.message}"
            )
        }
    }

    // 由 iPhone 发起统一设备检测
    private fun runDeviceDiagnosticsFromIPhone() {
        if (debugRequestActive) {
            sendDebugResult("已有一项设备检测正在进行，请稍候。")
            return
        }
        debugRequestActive = true
        val report = StringBuilder()
        report.appendLine("===== 三星手机设备检测 =====")
        report.appendLine(
            "BLE 连接状态：" +
                if (connectedDevice != null) "已连接" else "未连接"
        )
        report.appendLine(
            "BLE 回传订阅：" +
                if (subscribed) "已开启" else "未开启"
        )
        val binderRunning = try {
            Shizuku.pingBinder()
        } catch (e: Exception) {
            false
        }
        report.appendLine(
            "Shizuku 运行状态：" +
                if (binderRunning) "正在运行" else "未运行或连接中断"
        )
        if (!binderRunning) {
            finishDebugResult(report.toString())
            return
        }
        val permissionGranted = try {
            Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            report.appendLine("授权状态检查失败：${e.message}")
            finishDebugResult(report.toString())
            return
        }
        report.appendLine(
            "App 授权状态：" +
                if (permissionGranted) "已授权" else "未授权"
        )
        if (!permissionGranted) {
            finishDebugResult(report.toString())
            return
        }
        val uid = try {
            Shizuku.getUid()
        } catch (e: Exception) {
            report.appendLine("UID 获取失败：${e.message}")
            -1
        }
        val identity = when (uid) {
            0 -> "Root"
            2000 -> "ADB Shell"
            -1 -> "获取失败"
            else -> "其他身份"
        }
        report.appendLine("Shizuku UID：$uid")
        report.appendLine("Shizuku 运行身份：$identity")
        val remote = shizukuService
        report.appendLine(
            "UserService 连接状态：" +
                if (remote != null) "已连接" else "尚未连接"
        )
        report.appendLine(
            "UserService 绑定状态：" +
                if (userServiceBound) "已绑定" else "未绑定"
        )
        if (remote != null) {
            readDeviceDiagnostics(remote, report.toString())
            return
        }
        pendingDiagnosticsReport = report.toString()
        if (userServiceBound) {
            return
        }
        try {
            Shizuku.bindUserService(
                userServiceArgs,
                userServiceConnection
            )
            userServiceBound = true
            shizukuText.text = "正在启动 UserService 并执行设备检测"
        } catch (e: Exception) {
            pendingDiagnosticsReport = null
            finishDebugResult(
                report.toString() +
                    "\nUserService 启动失败：${e.javaClass.simpleName}\n${e.message}"
            )
        }
    }

    // 读取 UserService 和系统网络共享诊断信息
    private fun readDeviceDiagnostics(
        remote: IShizukuService,
        initialReport: String
    ) {
        Thread {
            val report = StringBuilder(initialReport)
            report.appendLine()
            report.appendLine("===== UserService 及系统权限检测 =====")
            val serviceInfo = try {
                remote.getIdentity()
            } catch (e: Exception) {
                "特权服务信息读取失败：${e.javaClass.simpleName}\n${e.message}"
            }
            report.appendLine(serviceInfo)
            finishDebugResult(report.toString())
        }.start()
    }

    // 由 iPhone 发起热点控制
    private fun runHotspotCommandFromIPhone(command: String) {
        if (hotspotCommandActive) {
            sendResultMessage(
                "RESULT|FAILED|$command|已有热点操作正在进行"
            )
            return
        }

        hotspotCommandActive = true

        if (!Shizuku.pingBinder()) {
            finishHotspotCommand(
                command,
                "FAILED|Shizuku 未运行或尚未连接"
            )
            return
        }

        if (Shizuku.checkSelfPermission() !=
            PackageManager.PERMISSION_GRANTED) {
            finishHotspotCommand(
                command,
                "FAILED|Shizuku 尚未获得授权"
            )
            return
        }

        val currentService = shizukuService

        if (currentService != null) {
            executeHotspotCommand(currentService, command)
            return
        }

        pendingHotspotCommand = command

        if (userServiceBound) {
            return
        }

        try {
            Shizuku.bindUserService(
                userServiceArgs,
                userServiceConnection
            )

            userServiceBound = true

        } catch (e: Exception) {
            pendingHotspotCommand = null

            finishHotspotCommand(
                command,
                "FAILED|启动 Shizuku 服务失败：${e.message}"
            )
        }
    }

    // 在后台线程执行热点控制
    private fun executeHotspotCommand(
        remote: IShizukuService,
        command: String
    ) {
        Thread {
            val result = try {
                remote.controlHotspot(command == "HOTSPOT_ON")
            } catch (e: Exception) {
                "FAILED|${e.javaClass.simpleName}:${e.message}"
            }

            runOnUiThread {
                finishHotspotCommand(command, result)
            }
        }.start()
    }

    // 处理热点控制结果
    private fun finishHotspotCommand(
        command: String,
        result: String
    ) {
        hotspotCommandActive = false

        val response = when {
            result == "SUCCESS" ->
                "RESULT|SUCCESS|$command"

            result.startsWith("REQUESTED|") ->
                "RESULT|PENDING|$command|${result.removePrefix("REQUESTED|")}"

            result.startsWith("FAILED|") ->
                "RESULT|FAILED|$command|${result.removePrefix("FAILED|")}"

            else ->
                "RESULT|FAILED|$command|未知返回结果：$result"
        }

        sendResultMessage(response)
    }

    // 将执行结果按 BLE 默认 20 字节限制分段发送
    private fun sendResultMessage(message: String) {
        val device = connectedDevice

        if (!subscribed || device == null) return

        enqueueBlePayload(
            "RESULT_BEGIN".toByteArray(Charsets.UTF_8)
        )

        val bytes = message.toByteArray(Charsets.UTF_8)
        val chunkSize = 15
        var sequence = 0
        var offset = 0

        while (offset < bytes.size && sequence <= 999) {
            val end = minOf(offset + chunkSize, bytes.size)

            val header = String.format(
                Locale.US,
                "R%03d:",
                sequence
            ).toByteArray(Charsets.US_ASCII)

            enqueueBlePayload(
                header + bytes.copyOfRange(offset, end)
            )

            offset = end
            sequence++
        }

        enqueueBlePayload(
            "RESULT_END".toByteArray(Charsets.UTF_8)
        )
    }

    // 把完整检测结果通过 BLE 分段回传
    private fun finishDebugResult(result: String) {
        if (!debugRequestActive) return

        debugRequestActive = false

        runOnUiThread {
            shizukuText.text = "特权服务测试结果：\n$result"
        }

        sendDebugResult(result)
    }

    private fun sendDebugText(text: String) {
        // 中间过程提示也作为完整调试信息的一部分
        sendDebugResult(text)
    }

    private fun sendDebugResult(text: String) {
        val device = connectedDevice
        if (!subscribed || device == null) return

        enqueueBlePayload("DEBUG_BEGIN".toByteArray(Charsets.UTF_8))

        val bytes = text.toByteArray(Charsets.UTF_8)
        val chunkSize = 15
        var sequence = 0
        var offset = 0

        while (offset < bytes.size && sequence <= 999) {
            val end = minOf(offset + chunkSize, bytes.size)
            val header = String.format(
                Locale.US,
                "D%03d:",
                sequence
            ).toByteArray(Charsets.US_ASCII)

            val packet = header + bytes.copyOfRange(offset, end)
            enqueueBlePayload(packet)

            offset = end
            sequence++
        }

        if (offset < bytes.size) {
            enqueueBlePayload(
                "调试信息过长，后续内容未发送".toByteArray(Charsets.UTF_8)
            )
        }

        enqueueBlePayload("DEBUG_END".toByteArray(Charsets.UTF_8))
    }

    // 检查蓝牙权限
    private fun checkPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val permissions = arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )

            val missing = permissions.filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }

            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), 100)
                return
            }
        }

        startBLE()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 100 &&
            grantResults.isNotEmpty() &&
            grantResults.all {
                it == PackageManager.PERMISSION_GRANTED
            }) {
            startBLE()
        } else if (requestCode == 100) {
            statusText.text = "需要授予蓝牙权限"
        }
    }

    // 启动 BLE GATT 服务
    private fun startBLE() {
        val manager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter

        if (adapter == null || !adapter.isEnabled) {
            statusText.text = "请先开启手机蓝牙"
            return
        }

        advertiser = adapter.bluetoothLeAdvertiser

        if (advertiser == null) {
            statusText.text = "设备不支持 BLE 广播"
            return
        }

        val server = manager.openGattServer(this, gattCallback)

        if (server == null) {
            statusText.text = "无法启动 GATT 服务"
            return
        }

        gattServer = server

        val service = BluetoothGattService(
            serviceUUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        val dataCharacteristic = BluetoothGattCharacteristic(
            characteristicUUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_INDICATE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        dataCharacteristic.addDescriptor(
            BluetoothGattDescriptor(
                cccdUUID,
                BluetoothGattDescriptor.PERMISSION_READ or
                    BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )

        characteristic = dataCharacteristic
        service.addCharacteristic(dataCharacteristic)
        server.addService(service)

        statusText.text = "正在启动 BLE 服务"
    }

    private fun startAdvertising() {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(serviceUUID))
            .build()

        advertiser?.startAdvertising(settings, data, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {

        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            runOnUiThread {
                statusText.text = "BLE 广播已开启，等待 iPhone 连接"
            }
        }

        override fun onStartFailure(errorCode: Int) {
            runOnUiThread {
                statusText.text = "广播启动失败：$errorCode"
            }
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(
            status: Int,
            service: BluetoothGattService
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread { startAdvertising() }
            } else {
                runOnUiThread {
                    statusText.text = "GATT 服务添加失败"
                }
            }
        }

        override fun onConnectionStateChange(
            device: BluetoothDevice,
            status: Int,
            newState: Int
        ) {
            runOnUiThread {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connectedDevice = device
                    statusText.text = "iPhone 已连接"
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connectedDevice = null
                    subscribed = false

                    synchronized(outgoingQueue) {
                        outgoingQueue.clear()
                        indicationInFlight = false
                    }

                    statusText.text = "连接断开，等待重新连接"
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (descriptor.uuid == cccdUUID) {
                subscribed = value.contentEquals(
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                )
            }

            if (responseNeeded) {
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    0,
                    null
                )
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    0,
                    null
                )
            }

            if (characteristic.uuid != characteristicUUID) return

            val message = String(value, Charsets.UTF_8)

            runOnUiThread {
                messageText.text = "收到的信息：$message"
                statusText.text = "已收到 iPhone 消息"
            }

            if (!subscribed) {
                runOnUiThread {
                    statusText.text = "消息已收到，但 iPhone 尚未开启回传订阅"
                }
                return
            }

            when (message) {
                "DEVICE_DIAGNOSTICS" -> {
                    sendReceipt(device, message)
                    runDeviceDiagnosticsFromIPhone()
                }

                "HOTSPOT_ON", "HOTSPOT_OFF" -> {
                    sendReceipt(device, message)
                    runHotspotCommandFromIPhone(message)
                }

                else -> {
                    sendReceipt(device, message)
                }
            }
        }

        // 每次 Indication 完成后，再发送队列中的下一段
        override fun onNotificationSent(
            device: BluetoothDevice,
            status: Int
        ) {
            synchronized(outgoingQueue) {
                indicationInFlight = false
            }

            if (status != BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread {
                    statusText.text = "BLE 回传失败，状态码：$status"
                }
            }

            drainBleQueue(device)
        }
    }

    private fun sendReceipt(device: BluetoothDevice, message: String) {
        enqueueBlePayload(
            "RECEIVED|$message".toByteArray(Charsets.UTF_8)
        )

        runOnUiThread {
            statusText.text = "已回传接收确认：$message"
        }
    }

    // 将所有回传数据放入同一个队列，避免 Indication 冲突
    private fun enqueueBlePayload(data: ByteArray) {
        synchronized(outgoingQueue) {
            outgoingQueue.addLast(data)
        }

        connectedDevice?.let { drainBleQueue(it) }
    }

    private fun drainBleQueue(device: BluetoothDevice) {
        val next: ByteArray

        synchronized(outgoingQueue) {
            if (indicationInFlight || outgoingQueue.isEmpty()) return

            next = outgoingQueue.removeFirst()
            indicationInFlight = true
        }

        val currentCharacteristic = characteristic

        if (currentCharacteristic == null || gattServer == null) {
            synchronized(outgoingQueue) {
                indicationInFlight = false
            }
            return
        }

        currentCharacteristic.value = next

        @Suppress("DEPRECATION")
        val accepted = gattServer?.notifyCharacteristicChanged(
            device,
            currentCharacteristic,
            true
        ) ?: false

        if (!accepted) {
            synchronized(outgoingQueue) {
                indicationInFlight = false
            }

            runOnUiThread {
                statusText.text = "BLE 回传请求未被系统接受"
            }
        }
    }

    override fun onDestroy() {
        if (userServiceBound) {
            try {
                Shizuku.unbindUserService(
                    userServiceArgs,
                    userServiceConnection,
                    true
                )
            } catch (_: Exception) {
            }

            userServiceBound = false
        }

        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(
            permissionResultListener
        )

        advertiser?.stopAdvertising(advertiseCallback)
        gattServer?.close()
        gattServer = null

        super.onDestroy()
    }
}
