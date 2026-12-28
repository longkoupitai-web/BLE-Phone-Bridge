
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

    // Shizuku 特权服务
    private var shizukuService: IShizukuService? = null
    private var userServiceBound = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(this, ShizukuUserService::class.java)
        )
            .daemon(false)
            .tag("ble-phone-bridge-service")
            .version(1)
            .processNameSuffix("bridge")
    }

    // Shizuku 特权服务连接回调
    private val userServiceConnection =
        object : ServiceConnection {

            override fun onServiceConnected(
                name: ComponentName?,
                service: IBinder?
            ) {
                val remote =
                    IShizukuService.Stub.asInterface(service)

                if (remote == null) {
                    shizukuService = null
                    userServiceBound = false
                    shizukuText.text =
                        "特权服务连接失败：返回空接口"
                    return
                }

                shizukuService = remote
                userServiceBound = true

                readServiceIdentity(remote)
            }

            override fun onServiceDisconnected(
                name: ComponentName?
            ) {
                shizukuService = null
                userServiceBound = false
                shizukuText.text =
                    "Shizuku 特权服务已断开"
            }

            override fun onBindingDied(name: ComponentName?) {
                shizukuService = null
                userServiceBound = false
                shizukuText.text =
                    "Shizuku 服务绑定已失效"
            }

            override fun onNullBinding(name: ComponentName?) {
                shizukuService = null
                userServiceBound = false
                shizukuText.text =
                    "Shizuku 返回了空服务"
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
            }
        }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener {
                requestCode, grantResult ->

            if (requestCode == shizukuRequestCode) {
                runOnUiThread {
                    if (grantResult ==
                        PackageManager.PERMISSION_GRANTED) {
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
            text = "等待启动"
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

        val testButton = Button(this).apply {
            text = "连接并测试特权服务"
            setOnClickListener {
                startUserServiceTest()
            }
        }

        val startButton = Button(this).apply {
            text = "启动蓝牙接收"
            setOnClickListener {
                checkPermissionsAndStart()
            }
        }

        layout.addView(statusText)
        layout.addView(messageText)
        layout.addView(shizukuText)
        layout.addView(shizukuButton)
        layout.addView(refreshButton)
        layout.addView(testButton)
        layout.addView(startButton)

        setContentView(layout)

        Shizuku.addBinderReceivedListenerSticky(
            binderReceivedListener
        )
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(
            permissionResultListener
        )

        updateShizukuStatus()
        checkPermissionsAndStart()
    }

    // 检测 Shizuku 状态
    private fun updateShizukuStatus() {
        runOnUiThread {
            try {
                if (!Shizuku.pingBinder()) {
                    shizukuText.text =
                        "Shizuku 未运行或尚未连接"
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
                shizukuText.text =
                    "Shizuku 检测失败：${e.message}"
            }
        }
    }

    // 申请 Shizuku 授权
    private fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                shizukuText.text =
                    "Shizuku 未运行，请先启动 Shizuku"
                return
            }

            if (Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED) {
                updateShizukuStatus()
                return
            }

            Shizuku.requestPermission(shizukuRequestCode)

            shizukuText.text =
                "已发送授权请求，请在 Shizuku 窗口中确认"

        } catch (e: Exception) {
            shizukuText.text =
                "申请授权失败：${e.message}"
        }
    }

    // 读取特权服务真实运行身份
    private fun readServiceIdentity(
        remote: IShizukuService
    ) {
        shizukuText.text =
            "特权服务已连接，正在读取身份……"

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
                    shizukuText.text =
                        "Shizuku 特权服务测试结果：\n$result"
                }
            }
        }.start()
    }

    // 启动或重新测试 Shizuku UserService
    private fun startUserServiceTest() {
        try {
            if (!Shizuku.pingBinder()) {
                shizukuText.text = "Shizuku 尚未运行"
                return
            }

            if (Shizuku.checkSelfPermission() !=
                PackageManager.PERMISSION_GRANTED) {
                shizukuText.text = "请先申请 Shizuku 授权"
                return
            }

            val currentService = shizukuService

            if (currentService != null) {
                readServiceIdentity(currentService)
                return
            }

            if (userServiceBound) {
                shizukuText.text =
                    "正在等待特权服务连接，请稍候……"
                return
            }

            shizukuText.text =
                "正在启动 Shizuku 特权服务……"

            Shizuku.bindUserService(
                userServiceArgs,
                userServiceConnection
            )

            userServiceBound = true

        } catch (e: Exception) {
            userServiceBound = false
            shizukuText.text =
                "启动特权服务失败：${e.javaClass.simpleName}\n${e.message}"
        }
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
                checkSelfPermission(it) !=
                    PackageManager.PERMISSION_GRANTED
            }

            if (missing.isNotEmpty()) {
                requestPermissions(
                    missing.toTypedArray(),
                    100
                )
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
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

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

    // 启动 BLE 服务
    private fun startBLE() {
        val manager = getSystemService(BLUETOOTH_SERVICE)
            as BluetoothManager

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

    // 开启 BLE 广播
    private fun startAdvertising() {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                AdvertiseSettings.ADVERTISE_MODE_BALANCED
            )
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(
                AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
            )
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(serviceUUID))
            .build()

        advertiser?.startAdvertising(
            settings,
            data,
            advertiseCallback
        )
    }

    private val advertiseCallback =
        object : AdvertiseCallback() {

            override fun onStartSuccess(
                settingsInEffect: AdvertiseSettings?
            ) {
                runOnUiThread {
                    statusText.text =
                        "BLE 广播已开启，等待 iPhone 连接"
                }
            }

            override fun onStartFailure(errorCode: Int) {
                runOnUiThread {
                    statusText.text =
                        "广播启动失败：$errorCode"
                }
            }
        }

    // BLE GATT 回调
    private val gattCallback =
        object : BluetoothGattServerCallback() {

            override fun onServiceAdded(
                status: Int,
                service: BluetoothGattService
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    runOnUiThread {
                        startAdvertising()
                    }
                } else {
                    runOnUiThread {
                        statusText.text =
                            "GATT 服务添加失败"
                    }
                }
            }

            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int
            ) {
                runOnUiThread {
                    if (newState ==
                        BluetoothProfile.STATE_CONNECTED) {
                        connectedDevice = device
                        statusText.text = "iPhone 已连接"

                    } else if (newState ==
                        BluetoothProfile.STATE_DISCONNECTED) {
                        connectedDevice = null
                        subscribed = false
                        statusText.text =
                            "连接断开，等待重新连接"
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
                    subscribed =
                        value.contentEquals(
                            BluetoothGattDescriptor
                                .ENABLE_INDICATION_VALUE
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

                if (characteristic.uuid ==
                    characteristicUUID) {

                    val message =
                        String(value, Charsets.UTF_8)

                    runOnUiThread {
                        messageText.text =
                            "收到的信息：$message"
                        statusText.text =
                            "已收到 iPhone 消息"
                    }

                    if (subscribed) {
                        sendReceipt(
                            device,
                            characteristic,
                            message
                        )
                    } else {
                        runOnUiThread {
                            statusText.text =
                                "消息已收到，但 iPhone 尚未开启回传订阅"
                        }
                    }
                }
            }
        }

    // 回传接收确认
    private fun sendReceipt(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        message: String
    ) {
        val receipt = "RECEIVED|$message"

        characteristic.value =
            receipt.toByteArray(Charsets.UTF_8)

        if (Build.VERSION.SDK_INT >= 33) {
            gattServer?.notifyCharacteristicChanged(
                device,
                characteristic,
                true
            )
        } else {
            @Suppress("DEPRECATION")
            gattServer?.notifyCharacteristicChanged(
                device,
                characteristic,
                true
            )
        }

        runOnUiThread {
            statusText.text =
                "已回传接收确认：$message"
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

        Shizuku.removeBinderReceivedListener(
            binderReceivedListener
        )
        Shizuku.removeBinderDeadListener(
            binderDeadListener
        )
        Shizuku.removeRequestPermissionResultListener(
            permissionResultListener
        )

        advertiser?.stopAdvertising(advertiseCallback)
        gattServer?.close()
        gattServer = null

        super.onDestroy()
    }
}
