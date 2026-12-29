import SwiftUI
import CoreBluetooth
import UIKit

let bleServiceUUID = CBUUID(
    string: "7B2E0001-6A4D-4C8F-9B21-1234567890AB"
)

let bleCharacteristicUUID = CBUUID(
    string: "7B2E0002-6A4D-4C8F-9B21-1234567890AB"
)

final class BLEManager: NSObject, ObservableObject,
    CBCentralManagerDelegate, CBPeripheralDelegate {

    @Published var status = "等待蓝牙启动"
    @Published var receivedMessage = ""
    @Published var isConnected = false
    @Published var isReady = false
    @Published var debugLogs: [String] = []
    @Published var isDebugTesting = false

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var messageCharacteristic: CBCharacteristic?
    private var pendingShortcutMessage: String?

    private let restorationIdentifier =
        "com.example.BLEPhoneBridge.central"

    // 接收三星分段回传的原始字节
    private var debugData = Data()

    // 接收热点执行结果分段，按序号保存原始字节
    private var resultChunks: [Int: Data] = [:]

    override init() {
        super.init()

        central = CBCentralManager(
            delegate: self,
            queue: nil,
            options: [
                CBCentralManagerOptionRestoreIdentifierKey:
                    restorationIdentifier
            ]
        )
    }

    // MARK: - 后台蓝牙状态恢复

    func centralManager(
        _ central: CBCentralManager,
        willRestoreState dict: [String: Any]
    ) {
        guard let restoredPeripherals =
            dict[CBCentralManagerRestoredStatePeripheralsKey]
                as? [CBPeripheral],
              let restoredPeripheral = restoredPeripherals.first
        else {
            status = "蓝牙状态已恢复，等待重新扫描"
            return
        }

        peripheral = restoredPeripheral
        restoredPeripheral.delegate = self

        switch restoredPeripheral.state {
        case .connected:
            isConnected = true
            isReady = false
            status = "已恢复蓝牙连接，正在恢复通信服务"

            restoredPeripheral.discoverServices(
                [bleServiceUUID]
            )

        case .connecting:
            status = "正在恢复蓝牙连接"

        case .disconnected:
            status = "正在重新连接三星"

            central.connect(
                restoredPeripheral,
                options: nil
            )

        case .disconnecting:
            status = "蓝牙正在断开，等待重新连接"

        @unknown default:
            status = "蓝牙状态已恢复，等待设备连接"
        }
    }

    // MARK: - 扫描三星

    private func startScanning() {
        guard central.state == .poweredOn else {
            return
        }

        status = "蓝牙已开启，正在扫描三星"

        central.scanForPeripherals(
            withServices: [bleServiceUUID],
            options: nil
        )
    }

    // MARK: - 调试日志

    private func addDebugLog(_ message: String) {
        let time = Date().formatted(
            date: .omitted,
            time: .standard
        )

        debugLogs.append("[\(time)] \(message)")
    }

    func startShizukuTest() {
        guard isReady else {
            status = "蓝牙通信尚未准备好，请等待三星连接"
            return
        }

        debugLogs.removeAll()
        debugData.removeAll()
        isDebugTesting = true

        addDebugLog("开始连接并测试三星 Shizuku 特权服务")
        addDebugLog("正在向三星发送测试请求……")

        sendMessage("DEBUG_SHIZUKU_TEST")
    }

    func copyDebugLogs() {
        let content = debugLogs.joined(separator: "\n")

        guard !content.isEmpty else {
            status = "目前没有可复制的调试信息"
            return
        }

        UIPasteboard.general.string = content
        status = "调试信息已复制到剪贴板"
    }

    private func finishDebugLog() {
        if let text = String(
            data: debugData,
            encoding: .utf8
        ) {
            let lines = text.components(
                separatedBy: .newlines
            )

            for line in lines where !line.isEmpty {
                addDebugLog(line)
            }
        } else {
            addDebugLog("调试信息解码失败")
        }

        debugData.removeAll()
        isDebugTesting = false
        status = "三星特权服务测试信息接收完毕"
    }

    // MARK: - 组装热点执行结果

    private func finishHotspotResult() {
        let sortedKeys = resultChunks.keys.sorted()

        var combinedData = Data()

        for key in sortedKeys {
            if let chunk = resultChunks[key] {
                combinedData.append(chunk)
            }
        }

        resultChunks.removeAll()

        guard let message = String(
            data: combinedData,
            encoding: .utf8
        ) else {
            status = "热点执行结果解码失败"
            receivedMessage = "热点执行结果解码失败"
            return
        }

        processHotspotResult(message)
    }

    // MARK: - 处理热点执行结果

    private func processHotspotResult(_ message: String) {
        if message.hasPrefix("RESULT|SUCCESS|") {
            let command = String(
                message.dropFirst("RESULT|SUCCESS|".count)
            )

            receivedMessage = "执行成功：\(command)"
            status = "三星已成功执行：\(command)"

        } else if message.hasPrefix("RESULT|FAILED|") {
            let result = String(
                message.dropFirst("RESULT|FAILED|".count)
            )

            receivedMessage = "执行失败：\(result)"
            status = "三星执行失败：\(result)"

        } else if message.hasPrefix("RESULT|PENDING|") {
            let result = String(
                message.dropFirst("RESULT|PENDING|".count)
            )

            receivedMessage = "执行状态待确认：\(result)"
            status = "三星已收到操作请求，最终状态尚未确认：\(result)"

        } else {
            receivedMessage = message
            status = "收到三星热点执行结果"
        }
    }

    // MARK: - 蓝牙状态

    func centralManagerDidUpdateState(
        _ central: CBCentralManager
    ) {
        if central.state == .poweredOn {
            if let peripheral,
               peripheral.state == .connected {
                isConnected = true
                isReady = false
                status = "蓝牙已恢复，正在检查通信服务"

                peripheral.delegate = self
                peripheral.discoverServices(
                    [bleServiceUUID]
                )
            } else {
                startScanning()
            }
        } else {
            status = "请开启 iPhone 蓝牙"
            isConnected = false
            isReady = false
        }
    }

    // MARK: - 搜索和连接设备

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        self.peripheral = peripheral
        peripheral.delegate = self

        status = "发现三星，正在连接"

        central.stopScan()
        central.connect(peripheral, options: nil)
    }

    func centralManager(
        _ central: CBCentralManager,
        didConnect peripheral: CBPeripheral
    ) {
        self.peripheral = peripheral
        peripheral.delegate = self

        isConnected = true
        isReady = false

        status = "已连接，正在查找服务"

        peripheral.discoverServices(
            [bleServiceUUID]
        )
    }

    // MARK: - 查找服务

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverServices error: Error?
    ) {
        if error != nil {
            status = "查找蓝牙服务失败"
            return
        }

        guard let service = peripheral.services?.first(
            where: { $0.uuid == bleServiceUUID }
        ) else {
            status = "未找到蓝牙服务"
            return
        }

        peripheral.discoverCharacteristics(
            [bleCharacteristicUUID],
            for: service
        )
    }

    // MARK: - 查找通信特征并开启回传订阅

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        if error != nil {
            status = "查找通信特征失败"
            return
        }

        guard let characteristic =
            service.characteristics?.first(
                where: { $0.uuid == bleCharacteristicUUID }
            )
        else {
            status = "未找到通信特征"
            return
        }

        messageCharacteristic = characteristic

        if characteristic.properties.contains(.notify) ||
            characteristic.properties.contains(.indicate) {

            status = "正在开启消息回传"

            peripheral.setNotifyValue(
                true,
                for: characteristic
            )
        } else {
            status = "通信特征不支持消息回传"
        }
    }

    // MARK: - 确认回传订阅状态

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if let error = error {
            isReady = false
            status = "开启消息回传失败：\(error.localizedDescription)"
            return
        }

        guard characteristic.isNotifying else {
            isReady = false
            status = "消息回传尚未开启"
            return
        }

        isReady = true
        isConnected = true
        status = "通信通道已准备好"

        if let message = pendingShortcutMessage {
            pendingShortcutMessage = nil
            sendMessage(message)
        }
    }

    // MARK: - 发送消息

    func sendMessage(_ message: String) {
        guard let peripheral,
              let characteristic = messageCharacteristic,
              isReady else {
            status = "尚未准备好，请等待连接"
            return
        }

        guard !message.isEmpty else {
            status = "请先输入要发送的文字"
            return
        }

        guard characteristic.properties.contains(.write) ||
              characteristic.properties.contains(.writeWithoutResponse)
        else {
            status = "通信特征不支持写入"
            return
        }

        let data = Data(message.utf8)

        let writeType: CBCharacteristicWriteType =
            characteristic.properties.contains(.write)
            ? .withResponse
            : .withoutResponse

        peripheral.writeValue(
            data,
            for: characteristic,
            type: writeType
        )

        status = "指令已发送，等待三星接收确认"
    }

    // MARK: - 接收快捷指令消息

    func receiveShortcutMessage(_ message: String) {
        guard !message.isEmpty else {
            status = "快捷指令没有提供消息内容"
            return
        }

        if isReady {
            sendMessage(message)
        } else {
            pendingShortcutMessage = message
            status = "已收到快捷指令消息，等待蓝牙连接"
        }
    }

    // MARK: - 处理快捷指令 URL

    func handleIncomingURL(_ url: URL) {
        guard url.scheme?.lowercased() == "blephonebridge",
              url.host?.lowercased() == "send",
              let components = URLComponents(
                url: url,
                resolvingAgainstBaseURL: false
              ),
              let message = components.queryItems?.first(
                where: { $0.name == "text" }
              )?.value
        else {
            status = "无法识别快捷指令地址"
            return
        }

        receiveShortcutMessage(message)
    }

    // MARK: - 接收三星回传消息

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if error != nil {
            status = "接收三星回传消息失败"
            addDebugLog("接收三星回传消息失败")
            return
        }

        guard let data = characteristic.value else {
            return
        }

        if data == Data("RESULT_BEGIN".utf8) {
            resultChunks.removeAll()
            return
        }

        if data == Data("RESULT_END".utf8) {
            finishHotspotResult()
            return
        }

        if data.count >= 5 &&
            data[data.startIndex] == 0x52 &&
            data[data.startIndex + 4] == 0x3A {

            let sequenceData = data.subdata(in: 1..<4)

            if let sequenceText = String(
                data: sequenceData,
                encoding: .utf8
            ), let sequence = Int(sequenceText) {

                resultChunks[sequence] = data.subdata(
                    in: 5..<data.count
                )
            }

            return
        }

        if data == Data("DEBUG_BEGIN".utf8) {
            debugData.removeAll()
            return
        }

        if data == Data("DEBUG_END".utf8) {
            finishDebugLog()
            return
        }

        if data.count >= 5 &&
            data[data.startIndex] == 0x44 &&
            data[data.startIndex + 4] == 0x3A {

            debugData.append(
                data.subdata(in: 5..<data.count)
            )
            return
        }

        guard let message = String(
            data: data,
            encoding: .utf8
        ) else {
            return
        }

        if message.hasPrefix("RECEIVED|") {
            let originalMessage = String(
                message.dropFirst("RECEIVED|".count)
            )

            receivedMessage = originalMessage

            if originalMessage == "DEBUG_SHIZUKU_TEST" {
                addDebugLog("三星已收到测试请求")
                status = "三星已收到测试请求，等待检测结果"
            } else {
                status = "三星已收到指令：\(originalMessage)"
            }

        } else if message.hasPrefix("RESULT|") {
            processHotspotResult(message)

        } else if message == "ACK" {
            receivedMessage = "旧版 ACK 确认"
            status = "收到旧版 ACK 确认"

        } else {
            receivedMessage = message
        }
    }

    // MARK: - 连接失败

    func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        isConnected = false
        isReady = false
        messageCharacteristic = nil
        status = "连接失败，正在重新扫描"

        if isDebugTesting {
            addDebugLog("蓝牙连接失败")
            isDebugTesting = false
        }

        startScanning()
    }

    // MARK: - 连接断开

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        isConnected = false
        isReady = false
        messageCharacteristic = nil
        status = "连接已断开，正在重新扫描"

        if isDebugTesting {
            addDebugLog("蓝牙连接中断，测试未完成")
            isDebugTesting = false
        }

        startScanning()
    }
}

// MARK: - 主界面

struct ContentView: View {

    @StateObject private var ble = BLEManager()
    @StateObject private var hotspotWiFi = HotspotWiFiManager()

    @State private var messageText = ""

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {

                Text("BLE 离线通信")
                    .font(.largeTitle)
                    .bold()

                Text(ble.status)
                    .font(.headline)
                    .multilineTextAlignment(.center)

                Text(
                    ble.isConnected
                    ? "设备已连接"
                    : "等待设备连接"
                )
                .foregroundColor(
                    ble.isConnected ? .green : .secondary
                )

                TextField(
                    "请输入要发送的文字",
                    text: $messageText
                )
                .textFieldStyle(.roundedBorder)
                .padding(.horizontal)

                Button("发送消息") {
                    ble.sendMessage(messageText)
                }
                .font(.title2)
                .padding()
                .frame(maxWidth: .infinity)
                .background(Color.blue)
                .foregroundColor(.white)
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .disabled(!ble.isReady || messageText.isEmpty)

                Divider()

                // MARK: - 三星热点配置

                VStack(alignment: .leading, spacing: 12) {

                    Text("三星热点配置")
                        .font(.headline)

                    TextField(
                        "三星热点名称（SSID）",
                        text: $hotspotWiFi.ssid
                    )
                    .textFieldStyle(.roundedBorder)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()

                    SecureField(
                        "三星热点密码",
                        text: $hotspotWiFi.password
                    )
                    .textFieldStyle(.roundedBorder)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()

                    Button("保存热点配置") {
                        hotspotWiFi.saveConfiguration()
                    }
                    .font(.headline)
                    .frame(maxWidth: .infinity)
                    .padding()
                    .background(Color.blue)
                    .foregroundColor(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 10))

                    Button("测试连接三星热点") {
                        hotspotWiFi.connectToSavedNetwork()
                    }
                    .font(.headline)
                    .frame(maxWidth: .infinity)
                    .padding()
                    .background(Color.orange)
                    .foregroundColor(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 10))

                    Text(hotspotWiFi.status)
                        .font(.caption)
                        .foregroundColor(.secondary)
                        .frame(
                            maxWidth: .infinity,
                            alignment: .leading
                        )

                    Text("密码保存在 iPhone 钥匙串中，不会通过蓝牙发送。")
                        .font(.caption2)
                        .foregroundColor(.secondary)
                }

                Divider()

                // MARK: - Shizuku 调试

                Button {
                    ble.startShizukuTest()
                } label: {
                    HStack {
                        if ble.isDebugTesting {
                            ProgressView()
                                .tint(.white)
                        }

                        Text("连接并测试特权服务")
                    }
                    .font(.headline)
                    .frame(maxWidth: .infinity)
                    .padding()
                    .background(Color.green)
                    .foregroundColor(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                }
                .disabled(!ble.isReady || ble.isDebugTesting)

                HStack {
                    Text("调试信息")
                        .font(.headline)

                    Spacer()

                    Button("复制调试信息") {
                        ble.copyDebugLogs()
                    }
                    .disabled(ble.debugLogs.isEmpty)
                }

                ScrollView {
                    VStack(
                        alignment: .leading,
                        spacing: 8
                    ) {
                        if ble.debugLogs.isEmpty {
                            Text("点击“连接并测试特权服务”后，调试信息将在这里显示。")
                                .foregroundColor(.secondary)
                        } else {
                            ForEach(
                                Array(ble.debugLogs.enumerated()),
                                id: \.offset
                            ) { _, line in
                                Text(line)
                                    .font(
                                        .system(
                                            .caption,
                                            design: .monospaced
                                        )
                                    )
                                    .frame(
                                        maxWidth: .infinity,
                                        alignment: .leading
                                    )
                                    .textSelection(.enabled)
                            }
                        }
                    }
                    .padding(10)
                }
                .frame(maxWidth: .infinity)
                .frame(height: 230)
                .background(
                    Color.secondary.opacity(0.10)
                )
                .clipShape(
                    RoundedRectangle(cornerRadius: 10)
                )

                Text("收到的信息：\(ble.receivedMessage)")
                    .font(.caption)
                    .frame(
                        maxWidth: .infinity,
                        alignment: .leading
                    )
            }
            .padding()
        }
        .onOpenURL { url in
            ble.handleIncomingURL(url)
        }
    }
}

// MARK: - App 入口

@main
struct BLEPhoneBridgeApp: App {

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
