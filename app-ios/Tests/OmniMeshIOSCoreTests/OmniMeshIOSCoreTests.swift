import XCTest
@testable import OmniMeshIOSCore

final class OmniMeshIOSCoreTests: XCTestCase {
    func testInternetDefaultsOffAndBannerFormatting() {
        var consent = InternetConsentState()
        XCTAssertEqual(consent.mode, .off)
        XCTAssertFalse(consent.isInternetActive)
        XCTAssertEqual(
            OmniMeshContractRules.bannerText(consent: consent, blePeerCount: 3),
            "Bluetooth mesh: 3 peers"
        )

        consent.mode = .bridge
        XCTAssertTrue(consent.isBridging)
        XCTAssertTrue(
            OmniMeshContractRules.bannerText(consent: consent, blePeerCount: 3).contains("BRIDGING for others")
        )
    }

    func testFingerprintNormalizationMatchesGV05() {
        let normalized = OmniMeshContractRules.normalizeFingerprint("feed5 6c687 2254e 86c4a ff5c9 da33f")
        XCTAssertEqual(normalized, "FEED5-6C687-2254E-86C4A-FF5C9-DA33F")
        XCTAssertNil(OmniMeshContractRules.normalizeFingerprint("SHORT"))
    }

    func testWireHeaderV1DecodeMatchesGoldenVectorFormat() {
        var bytes = [UInt8](repeating: 0, count: 32)
        bytes[0] = 0x01 // version
        bytes[1] = 0x20 // header len 32
        bytes[2] = 0x01 // direct message
        bytes[4] = 0x07 // ttl 7
        bytes[6] = 0x00 // fragIndex 0
        bytes[7] = 0x01 // fragTotal 1
        bytes[24] = 0x01
        bytes[25] = 0x78 // 376B encrypted blob
        let header = OmniMeshV1WireHeader.decode(Data(bytes))
        XCTAssertNotNil(header)
        XCTAssertEqual(header?.ttl, 7)
        XCTAssertEqual(header?.totalBlobLen, 376)
        XCTAssertEqual(header?.msgId.count, 16)
    }
}
