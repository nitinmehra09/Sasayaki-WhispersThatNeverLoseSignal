import Foundation

/// Phase 3 iOS wire-format parity parser/serializer matching `docs/protocol-spec.md` §3.1 (32-byte v1 header).
public struct OmniMeshV1WireHeader: Equatable, Sendable {
    public static let protocolVersion: UInt8 = 0x01
    public static let headerLength: Int = 32
    public static let maxHeaderTtl: UInt8 = 15

    public let version: UInt8
    public let headerLen: UInt8
    public let msgType: UInt8
    public let flags: UInt8
    public let ttl: UInt8
    public let hopCount: UInt8
    public let fragIndex: UInt8
    public let fragTotal: UInt8
    public let msgId: Data
    public let totalBlobLen: UInt16
    public let relayExpirySec: UInt64

    public static func decode(_ data: Data) -> OmniMeshV1WireHeader? {
        guard data.count >= headerLength else { return nil }
        let bytes = [UInt8](data.prefix(headerLength))
        guard bytes[0] == protocolVersion, bytes[1] == UInt8(headerLength) else { return nil }
        let fragTotal = bytes[7]
        let fragIndex = bytes[6]
        guard fragTotal >= 1, fragIndex < fragTotal else { return nil }
        let msgId = Data(bytes[8..<24])
        let totalBlobLen = (UInt16(bytes[24]) << 8) | UInt16(bytes[25])
        var expiry: UInt64 = 0
        for i in 26..<32 {
            expiry = (expiry << 8) | UInt64(bytes[i])
        }
        return OmniMeshV1WireHeader(
            version: bytes[0],
            headerLen: bytes[1],
            msgType: bytes[2],
            flags: bytes[3],
            ttl: bytes[4],
            hopCount: bytes[5],
            fragIndex: fragIndex,
            fragTotal: fragTotal,
            msgId: msgId,
            totalBlobLen: totalBlobLen,
            relayExpirySec: expiry
        )
    }
}
