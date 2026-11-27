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
}
