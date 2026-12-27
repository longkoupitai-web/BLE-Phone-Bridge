
import SwiftUI
import CoreBluetooth

let bleServiceUUID = CBUUID(string: "7B2E0001-6A4D-4C8F-9B21-1234567890AB")
let bleCharacteristicUUID = CBUUID(string: "7B2E0002-6A4D-4C8F-9B21-1234567890AB")

final class BLEManager: NSObject, ObservableObject, CBCentralManagerDelegate, CBPeripheralDelegate {

    @Published var status = "等待蓝牙启动"
    @Published var receivedMessage = ""
    @Published var isConnected = false
    @Published var isReady = false

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var messageCharacteristic: CBCharacteristic?

    private var pendingShortcutMessage: String?

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: nil)
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            status = "蓝牙已开启，正在扫描"
            central.scanForPeripherals(
                withServices: [bleServiceUUID],
                options: nil
            )
        } else {
            status = "请开启 iPhone 蓝牙"
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String : Any],
        rssi RSSI: NSNumber
    ) {
        self.peripheral = peripheral
        status = "发现设备，正在连接"
        central.stopScan()
        central.connect(peripheral, options: nil)
    }

    func centralManager(
        _ central: CBCentralManager,
        didConnect peripheral: CBPeripheral
    ) {
        isConnected = true
        status = "已连接，正在查找服务"
        peripheral.delegate = self
        peripheral.discoverServices([bleServiceUUID])
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverServices error: Error?
    ) {
        guard let service = peripheral.services?.first(where: {
            $0.uuid == bleServiceUUID
        }) else {
            status = "未找到蓝牙服务"
            return
        }

        peripheral.discoverCharacteristics(
            [bleCharacteristicUUID],
            for: service
        )
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        guard let characteristic = service.characteristics?.first(where: {
            $0.uuid == bleCharacteristicUUID
        }) else {
            status = "未找到通信特征"
            return
        }

        messageCharacteristic = characteristic

        if characteristic.properties.contains(.notify) ||
            characteristic.properties.contains(.indicate) {
            peripheral.setNotifyValue(true, for: characteristic)
        }

        isReady = true
        status = "通信通道已准备好"

        // 如果快捷指令提前传入了消息，现在自动发送
        if let message = pendingShortcutMessage {
            pendingShortcutMessage = nil
            sendMessage(message)
        }
    }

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
              characteristic.properties.contains(.writeWithoutResponse) else {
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

        status = "已发送消息，等待 ACK"
    }

    // 接收快捷指令传入的消息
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

    // 识别 blephonebridge://send?text=消息
    func handleIncomingURL(_ url: URL) {
        guard url.scheme?.lowercased() == "blephonebridge",
              url.host?.lowercased() == "send",
              let components = URLComponents(
                url: url,
                resolvingAgainstBaseURL: false
              ),
              let message = components.queryItems?.first(where: {
                  $0.name == "text"
              })?.value else {
            status = "无法识别快捷指令地址"
            return
        }

        receiveShortcutMessage(message)
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard let data = characteristic.value,
              let message = String(data: data, encoding: .utf8) else {
            return
        }

        receivedMessage = message

        if message == "ACK" {
            status = "发送成功：已收到 ACK"
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        isConnected = false
        isReady = false
        status = "连接失败，请重试"
    }

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        isConnected = false
        isReady = false
        messageCharacteristic = nil
        status = "连接已断开"
    }
}

struct ContentView: View {
    @StateObject private var ble = BLEManager()
    @State private var messageText = ""

    var body: some View {
        VStack(spacing: 24) {
            Text("BLE 离线通信")
                .font(.largeTitle)
                .bold()

            Text(ble.status)
                .font(.headline)
                .multilineTextAlignment(.center)

            Text(ble.isConnected ? "设备已连接" : "等待设备连接")
                .foregroundColor(ble.isConnected ? .green : .secondary)

            TextField("请输入要发送的文字", text: $messageText)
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

            Text("收到的信息：\(ble.receivedMessage)")
                .font(.title3)

            Spacer()
        }
        .padding()
        .onOpenURL { url in
            ble.handleIncomingURL(url)
        }
    }
}

@main
struct BLEPhoneBridgeApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
