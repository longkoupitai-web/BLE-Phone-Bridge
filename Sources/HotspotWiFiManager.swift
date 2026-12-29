import Foundation
import NetworkExtension
import Security
import Combine

final class HotspotWiFiManager: ObservableObject {

    @Published var ssid: String = ""
    @Published var password: String = ""
    @Published var status: String = "尚未配置三星热点"

    private let keychainService =
        "com.example.BLEPhoneBridge"

    private let passwordAccount =
        "SamsungHotspotPassword"

    init() {
        loadSavedConfiguration()
    }

    // MARK: - 读取已保存配置

    func loadSavedConfiguration() {
        ssid = UserDefaults.standard.string(
            forKey: "SamsungHotspotSSID"
        ) ?? ""

        if let savedPassword = readPasswordFromKeychain() {
            password = savedPassword
        }

        if !ssid.isEmpty && !password.isEmpty {
            status = "已读取三星热点配置"
        } else {
            status = "尚未完整配置三星热点"
        }
    }

    // MARK: - 保存热点配置

    func saveConfiguration() {
        let trimmedSSID = ssid.trimmingCharacters(
            in: .whitespacesAndNewlines
        )

        guard !trimmedSSID.isEmpty else {
            status = "请输入三星热点名称"
            return
        }

        guard trimmedSSID.utf8.count <= 32 else {
            status = "热点名称长度不能超过 32 字节"
            return
        }

        guard password.utf8.count >= 8 &&
              password.utf8.count <= 63 else {
            status = "热点密码长度必须为 8 至 63 字节"
            return
        }

        guard savePasswordToKeychain(password) else {
            status = "密码保存失败，请检查 iPhone 系统状态"
            return
        }

        ssid = trimmedSSID

        UserDefaults.standard.set(
            trimmedSSID,
            forKey: "SamsungHotspotSSID"
        )

        status = "三星热点配置已保存"
    }

    // MARK: - 请求连接已保存的热点

    func connectToSavedNetwork() {
        guard !ssid.isEmpty && !password.isEmpty else {
            status = "请先填写并保存热点名称和密码"
            return
        }

        let configuration = NEHotspotConfiguration(
            ssid: ssid,
            passphrase: password,
            isWEP: false
        )

        // 持久配置，不使用一次性连接
        configuration.joinOnce = false

        status = "正在请求 iOS 连接三星热点"

        NEHotspotConfigurationManager.shared.apply(
            configuration
        ) { [weak self] error in

            DispatchQueue.main.async {
                guard let self else {
                    return
                }

                if let error {
                    let nsError = error as NSError

                    if nsError.domain ==
                        NEHotspotConfigurationErrorDomain &&
                        nsError.code ==
                        NEHotspotConfigurationError.alreadyAssociated.rawValue {

                        self.status = "iPhone 已连接该热点"
                    } else {
                        self.status =
                            "连接请求失败：\(error.localizedDescription)"
                    }

                    return
                }

                self.status = "iOS 已接受热点连接请求"
            }
        }
    }

    // MARK: - 保存密码到 iOS Keychain

    private func savePasswordToKeychain(
        _ value: String
    ) -> Bool {

        guard let passwordData = value.data(
            using: .utf8
        ) else {
            return false
        }

        let query: [String: Any] = [
            kSecClass as String:
                kSecClassGenericPassword,

            kSecAttrService as String:
                keychainService,

            kSecAttrAccount as String:
                passwordAccount
        ]

        let updateAttributes: [String: Any] = [
            kSecValueData as String:
                passwordData,

            kSecAttrAccessible as String:
                kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]

        let updateStatus = SecItemUpdate(
            query as CFDictionary,
            updateAttributes as CFDictionary
        )

        if updateStatus == errSecSuccess {
            return true
        }

        guard updateStatus == errSecItemNotFound else {
            return false
        }

        var addQuery = query
        addQuery[kSecValueData as String] = passwordData
        addQuery[kSecAttrAccessible as String] =
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly

        return SecItemAdd(
            addQuery as CFDictionary,
            nil
        ) == errSecSuccess
    }

    // MARK: - 从 iOS Keychain 读取密码

    private func readPasswordFromKeychain() -> String? {

        let query: [String: Any] = [
            kSecClass as String:
                kSecClassGenericPassword,

            kSecAttrService as String:
                keychainService,

            kSecAttrAccount as String:
                passwordAccount,

            kSecReturnData as String:
                true,

            kSecMatchLimit as String:
                kSecMatchLimitOne
        ]

        var result: CFTypeRef?

        let status = SecItemCopyMatching(
            query as CFDictionary,
            &result
        )

        guard status == errSecSuccess,
              let data = result as? Data,
              let value = String(
                data: data,
                encoding: .utf8
              ) else {
            return nil
        }

        return value
    }
}
