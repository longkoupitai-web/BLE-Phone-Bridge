import SwiftUI
import CoreBluetooth
import UIKit
import Network

let bleServiceUUID = CBUUID(
    string: "7B2E0001-6A4D-4C8F-9B21-1234567890AB"
)

let bleCharacteristicUUID = CBUUID(
    string: "7B2E0002-6A4D-4C8F-9B21-1234567890AB"
)

enum ShortcutBLEError: LocalizedError {
    case unsupportedCommand
    case requestInProgress
    case timedOut
    case connectionLost
    case bluetoothUnavailable

    var errorDescription: String? {
        switch self {
        case .unsupportedCommand:
            return "不支持的快捷指令"
        case .requestInProgress:
            return "已有快捷指令任务正在执行"
        case .timedOut:
            return "等待三星返回结果超时"
        case .connectionLost:
            return "蓝牙连接中断，操作未完成"
        case .bluetoothUnavailable:
            return "iPhone 蓝牙不可用"
        }
    }
}

// MARK: - iPhone Wi-Fi 状态监测

final class WiFiStatusMonitor: ObservableObject {

    @Published var status = "正在检测 Wi-Fi"

    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(
        label: "com.example.BLEPhoneBridge.WiFiMonitor"
    )

    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            DispatchQueue.main.async {
                if path.status == .satisfied &&
                    path.usesInterfaceType(.wifi) {
                    self?.status = "Wi-Fi 已连接"
                } else {
                    self?.status = "Wi-Fi 未连接"
                }
            }
        }

        monitor.start(queue: queue)
    }

    deinit {
        monitor.cancel()
    }
}

final class BLEManager: NSObject, ObservableObject,
    CBCentralManagerDelegate, CBPeripheralDelegate {

    static let shared = BLEManager()

    @Published var status = "等待蓝牙启动"
    @Published var receivedMessage = ""
    @Published var isConnected = false
    @Published var isReady = false
    @Published var debugLogs: [String] = []
    @Published var isDebugTesting = false
    @Published var samsungHotspotStatus = "尚未查询三星热点状态"

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var messageCharacteristic: CBCharacteristic?
    private var pendingShortcutMessage: String?
    // 快捷指令异步任务
    private var shortcutRequestContinuation:
        CheckedContinuation<String, Error>?
    private var shortcutExpectedCommand: String?
    private var shortcutRequestID: UUID?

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

    func startDeviceDiagnostics() {
        guard isReady else {
            status = "蓝牙通信尚未准备好，请等待三星连接"
            return
        }

        debugLogs.removeAll()
        debugData.removeAll()
        isDebugTesting = true

        addDebugLog("开始检测三星手机设备状态")
        addDebugLog("正在向三星发送设备检测请求……")

        sendMessage("DEVICE_DIAGNOSTICS")
    }

    // MARK: - 快捷指令异步通信
    func performShortcutCommand(_ command: String) async throws -> String {
        guard [
            "HOTSPOT_ON",
            "HOTSPOT_OFF",
            "DEVICE_DIAGNOSTICS"
        ].contains(command) else {
            throw ShortcutBLEError.unsupportedCommand
        }
        return try await withCheckedThrowingContinuation {
            (continuation: CheckedContinuation<String, Error>) in
            DispatchQueue.main.async {
                guard self.shortcutRequestContinuation == nil else {
                    continuation.resume(
                        throwing: ShortcutBLEError.requestInProgress
                    )
                    return
                }
                let requestID = UUID()
                self.shortcutRequestID = requestID
                self.shortcutExpectedCommand = command
                self.shortcutRequestContinuation = continuation
                if self.isReady {
                    self.sendMessage(command)
                } else {
                    self.pendingShortcutMessage = command
                    self.status = "快捷指令正在等待蓝牙连接"
                }
                // 最长等待 30 秒
                DispatchQueue.main.asyncAfter(
                    deadline: .now() + 30
                ) { [weak self] in
                    guard let self,
                          self.shortcutRequestID == requestID else {
                        return
                    }
                    self.failShortcutRequest(
                        ShortcutBLEError.timedOut
                    )
                }
            }
        }
    }

    private func completeShortcutRequest(_ result: String) {
        guard let continuation = shortcutRequestContinuation else {
            return
        }
        shortcutRequestContinuation = nil
        shortcutExpectedCommand = nil
        shortcutRequestID = nil
        continuation.resume(returning: result)
    }

    private func failShortcutRequest(_ error: Error) {
        guard let continuation = shortcutRequestContinuation else {
            return
        }
        if pendingShortcutMessage == shortcutExpectedCommand {
            pendingShortcutMessage = nil
        }
        shortcutRequestContinuation = nil
        shortcutExpectedCommand = nil
        shortcutRequestID = nil
        continuation.resume(throwing: error)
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
        var diagnosticReport = ""
        if let text = String(
            data: debugData,
            encoding: .utf8
        ) {
            diagnosticReport = text
            let lines = text.components(
                separatedBy: .newlines
            )

            if let hotspotLine = lines.first(
                where: { $0.hasPrefix("移动热点状态：") }
            ) {
                samsungHotspotStatus = String(
                    hotspotLine.dropFirst("移动热点状态：".count)
                )
            }

            for line in lines where !line.isEmpty {
                addDebugLog(line)
            }
        } else {
            addDebugLog("调试信息解码失败")
        }

        debugData.removeAll()
        isDebugTesting = false
        status = "三星设备检测信息接收完毕"
        if shortcutExpectedCommand == "DEVICE_DIAGNOSTICS" {
            let importantKeys = [
                "BLE 连接状态：",
                "BLE 回传订阅：",
                "Shizuku 运行状态：",
                "App 授权状态：",
                "UserService 连接状态：",
                "UserService 绑定状态：",
                "TetheringManager：",
                "移动热点状态："
            ]
            let summaryLines = diagnosticReport
                .components(separatedBy: .newlines)
                .filter { line in
                    importantKeys.contains {
                        line.contains($0)
                    }
                }
            let result = summaryLines.isEmpty
                ? "设备检测完成，但没有提取到关键状态。"
                : "三星设备检测完成：\n" +
                    summaryLines.joined(separator: "\n")
            completeShortcutRequest(result)
        }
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
            completeShortcutRequest("热点执行结果解码失败")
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
            let parts = result.split(
                separator: "|",
                maxSplits: 1
            ).map(String.init)
            let command = parts.first ?? "未知命令"
            let detail = parts.count > 1
                ? parts[1]
                : "最终状态尚未确认"
            let formattedResult =
                "执行状态待确认\n" +
                "命令：\(command)\n" +
                "说明：\(detail)"
            receivedMessage = formattedResult
            status = formattedResult
        } else {
            receivedMessage = message
            status = "收到三星热点执行结果"
        }
        if let expectedCommand = shortcutExpectedCommand,
           message.contains("|\(expectedCommand)") {
            completeShortcutRequest(status)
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
            if central.state == .poweredOff ||
                central.state == .unauthorized ||
                central.state == .unsupported {
                failShortcutRequest(
                    ShortcutBLEError.bluetoothUnavailable
                )
            }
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
            failShortcutRequest(
                ShortcutBLEError.connectionLost
            )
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

            if originalMessage == "DEVICE_DIAGNOSTICS" {
                addDebugLog("三星已收到设备检测请求")
                status = "三星已收到设备检测请求，等待检测结果"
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
        failShortcutRequest(
            ShortcutBLEError.connectionLost
        )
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
        failShortcutRequest(
            ShortcutBLEError.connectionLost
        )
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

    @StateObject private var ble = BLEManager.shared
    @StateObject private var wifiMonitor = WiFiStatusMonitor()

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

                Text("iPhone Wi-Fi：\(wifiMonitor.status)")
                    .font(.subheadline)

                Text("三星热点：\(ble.samsungHotspotStatus)")
                    .font(.subheadline)

                Button {
                    ble.startDeviceDiagnostics()
                } label: {
                    HStack {
                        if ble.isDebugTesting {
                            ProgressView()
                                .tint(.white)
                        }
                        Text("设备检测")
                    }
                    .font(.headline)
                    .frame(maxWidth: .infinity)
                    .padding()
                    .background(Color.orange)
                    .foregroundColor(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                }
                .disabled(!ble.isReady || ble.isDebugTesting)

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
                            Text("点击“设备检测”后，检测信息将在这里显示。")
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
