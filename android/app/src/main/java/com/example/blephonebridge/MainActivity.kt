
package com.example.blephonebridge

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID

class MainActivity : Activity() {

    private val serviceUUID =
        UUID.fromString("7B2E0001-6A4D-4C8F-9B21-1234567890AB")

    private val characteristicUUID =
        UUID.fromString("7B2E0002-6A4D-4C8F-9B21-1234567890AB")

    private val cccdUUID =
        UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    private lateinit var statusText: TextView
    private lateinit var messageText: TextView

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var characteristic: BluetoothGattCharacteristic? = null
    private var connectedDevice: BluetoothDevice? = null
    private var subscribed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }

        statusText = TextView(this).apply {
            textSize = 20f
            text = "等待启动"
        }

        messageText = TextView(this).apply {
            textSize = 26f
            text = "收到的信息：暂无"
        }

        val startButton = Button(this).apply {
            text = "启动蓝牙接收"
            setOnClickListener {
                checkPermissionsAndStart()
            }
        }

        layout.addView(statusText)
        layout.addView(messageText)
        layout.addView(startButton)

        setContentView(layout)

        checkPermissionsAndStart()
    }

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
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults
        )

        if (requestCode == 100 &&
            grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            startBLE()
        } else {
            statusText.text = "需要授予蓝牙权限"
        }
    }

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
                runOnUiThread {
                    startAdvertising()
                }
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
                subscribed =
                    value.contentEquals(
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

            if (characteristic.uuid == characteristicUUID) {
                val message = String(value, Charsets.UTF_8)

                runOnUiThread {
                    messageText.text = "收到的信息：$message"
                    statusText.text = "已收到 iPhone 消息"
                }

                if (subscribed) {
                    sendReceipt(device, characteristic, message)
                } else {
                    runOnUiThread {
                        statusText.text =
                            "消息已收到，但 iPhone 尚未开启回传订阅"
                    }
                }
            }
        }
    }

    private fun sendReceipt(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        message: String
    ) {
        val receipt = "RECEIVED|$message"

        characteristic.value = receipt.toByteArray(Charsets.UTF_8)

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
            statusText.text = "已回传接收确认：$message"
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        advertiser?.stopAdvertising(advertiseCallback)
        gattServer?.close()
        gattServer = null
    }
}
