import Foundation

public enum InternetMode: String, Codable, Sendable {
    case off = "OFF"
    case ownMessages = "OWN_MESSAGES"
    case bridge = "BRIDGE"
}

public enum VerificationStatus: String, Codable, Sendable {
    case unverified = "UNVERIFIED"
    case verified = "VERIFIED"
    case keyChanged = "KEY_CHANGED"
}

public struct InternetConsentState: Equatable, Sendable {
    public var mode: InternetMode
    public var hasAcknowledgedFirstUseDisclosure: Bool
    public var hasAcknowledgedBridgeDisclosure: Bool
    public var configuredRelays: [String]

    public var isInternetActive: Bool { mode != .off }
    public var isBridging: Bool { mode == .bridge }

    public init(
        mode: InternetMode = .off,
        hasAcknowledgedFirstUseDisclosure: Bool = false,
        hasAcknowledgedBridgeDisclosure: Bool = false,
        configuredRelays: [String] = [
            "wss://relay.damus.io",
            "wss://nos.lol",
            "wss://relay.primal.net",
        ]
    ) {
        self.mode = mode
        self.hasAcknowledgedFirstUseDisclosure = hasAcknowledgedFirstUseDisclosure
        self.hasAcknowledgedBridgeDisclosure = hasAcknowledgedBridgeDisclosure
        self.configuredRelays = configuredRelays
    }
}

public enum OmniMeshContractRules {
    public static let maxChatTextBytes = 3_584
    public static let contactCardUriPrefix = "omnimesh://c/v1/"
    public static let fingerprintHexLength = 30
    public static let fingerprintGroupSize = 5

    /// Normalizes a 120-bit fingerprint into 6 groups of 5 uppercase hex chars (`GV-05`).
    public static func normalizeFingerprint(_ raw: String) -> String? {
        let compact = raw
            .filter { !$0.isWhitespace && $0 != "-" }
            .uppercased()
        guard compact.count == fingerprintHexLength,
              compact.allSatisfy({ ("0"..."9").contains($0) || ("A"..."F").contains($0) }) else {
            return nil
        }
        var groups: [String] = []
        var idx = compact.startIndex
        while idx < compact.endIndex {
            let end = compact.index(idx, offsetBy: fingerprintGroupSize)
            groups.append(String(compact[idx..<end]))
            idx = end
        }
        return groups.joined(separator: "-")
    }

    public static func bannerText(consent: InternetConsentState, blePeerCount: Int) -> String {
        if consent.isBridging {
            return "INTERNET MODE ON: messages may travel over the internet • BRIDGING for others"
        }
        if consent.isInternetActive {
            return "INTERNET MODE ON: messages may travel over the internet"
        }
        return "Bluetooth mesh: \(blePeerCount) peers"
    }
}
