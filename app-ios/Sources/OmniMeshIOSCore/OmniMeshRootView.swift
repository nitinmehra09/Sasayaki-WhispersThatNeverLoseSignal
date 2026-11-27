#if canImport(SwiftUI)
import SwiftUI

/// Native SwiftUI root shell mirroring Android's normal vs. red Internet Mode alert theme (Phase 3).
public struct OmniMeshRootView: View {
    @State private var consent = InternetConsentState()
    @State private var blePeerCount = 0
    @State private var showFirstUseDisclosure = false

    public init() {}

    public var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack {
                    Text(OmniMeshContractRules.bannerText(consent: consent, blePeerCount: blePeerCount))
                        .font(.footnote.weight(consent.isInternetActive ? .bold : .medium))
                        .foregroundStyle(consent.isInternetActive ? .white : .primary)
                    Spacer()
                    if consent.isInternetActive {
                        Button("Turn off") {
                            consent.mode = .off
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.white)
                        .foregroundStyle(Color(red: 0.6, green: 0.1, blue: 0.1))
                    } else {
                        Button("Internet: OFF") {
                            if consent.hasAcknowledgedFirstUseDisclosure {
                                consent.mode = .ownMessages
                            } else {
                                showFirstUseDisclosure = true
                            }
                        }
                        .buttonStyle(.bordered)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(consent.isInternetActive ? Color(red: 0.6, green: 0.1, blue: 0.1) : Color.secondary.opacity(0.15))

                List {
                    Section("Phase 3 iOS Track") {
                        Text("Offline-first CoreBluetooth + MultipeerConnectivity starter.")
                        Text("Note: iOS background BLE relaying is more restricted than Android.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .navigationTitle("OmniMesh")
            .background(consent.isInternetActive ? Color(red: 0.99, green: 0.95, blue: 0.95) : Color.clear)
            .alert("Enable Internet Mode?", isPresented: $showFirstUseDisclosure) {
                Button("Turn On Internet Mode", role: .destructive) {
                    consent.hasAcknowledgedFirstUseDisclosure = true
                    consent.mode = .ownMessages
                }
                Button("Stay Offline", role: .cancel) {}
            } message: {
                Text("Messages can reach across cities or countries, but relays see your IP address, timing, and relay choice.")
            }
        }
    }
}
#endif
