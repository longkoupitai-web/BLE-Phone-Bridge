#if canImport(AppIntents)
import AppIntents
// MARK: - 开启三星热点
@available(iOS 16.0, *)
struct EnableSamsungHotspotIntent: AppIntent {
    static var title: LocalizedStringResource = "开启三星热点"
    static var description = IntentDescription(
        "通过蓝牙请求三星手机开启移动热点。"
    )
    static var openAppWhenRun: Bool = false
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let message: String
        do {
            message = try await BLEManager.shared
                .performShortcutCommand("HOTSPOT_ON")
        } catch {
            message = "操作失败：\(error.localizedDescription)"
        }
        return .result(
            dialog: IntentDialog(stringLiteral: message)
        )
    }
}
// MARK: - 关闭三星热点
@available(iOS 16.0, *)
struct DisableSamsungHotspotIntent: AppIntent {
    static var title: LocalizedStringResource = "关闭三星热点"
    static var description = IntentDescription(
        "通过蓝牙请求三星手机关闭移动热点。"
    )
    static var openAppWhenRun: Bool = false
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let message: String
        do {
            message = try await BLEManager.shared
                .performShortcutCommand("HOTSPOT_OFF")
        } catch {
            message = "操作失败：\(error.localizedDescription)"
        }
        return .result(
            dialog: IntentDialog(stringLiteral: message)
        )
    }
}
// MARK: - 检测三星设备
@available(iOS 16.0, *)
struct DiagnoseSamsungDeviceIntent: AppIntent {
    static var title: LocalizedStringResource = "检测三星设备"
    static var description = IntentDescription(
        "通过蓝牙检测三星手机的连接、Shizuku 和热点状态。"
    )
    static var openAppWhenRun: Bool = false
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let message: String
        do {
            message = try await BLEManager.shared
                .performShortcutCommand("DEVICE_DIAGNOSTICS")
        } catch {
            message = "检测失败：\(error.localizedDescription)"
        }
        return .result(
            dialog: IntentDialog(stringLiteral: message)
        )
    }
}
// MARK: - 快捷指令列表
@available(iOS 16.0, *)
struct BLEPhoneBridgeShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        [
            AppShortcut(
                intent: EnableSamsungHotspotIntent(),
                phrases: [
                    "用\(.applicationName)开启三星热点"
                ],
                shortTitle: "开启热点",
                systemImageName: "wifi"
            ),
            AppShortcut(
                intent: DisableSamsungHotspotIntent(),
                phrases: [
                    "用\(.applicationName)关闭三星热点"
                ],
                shortTitle: "关闭热点",
                systemImageName: "wifi.slash"
            ),
            AppShortcut(
                intent: DiagnoseSamsungDeviceIntent(),
                phrases: [
                    "用\(.applicationName)检测三星设备"
                ],
                shortTitle: "设备检测",
                systemImageName: "iphone.gen3.radiowaves.left.and.right"
            )
        ]
    }
}
#endif
