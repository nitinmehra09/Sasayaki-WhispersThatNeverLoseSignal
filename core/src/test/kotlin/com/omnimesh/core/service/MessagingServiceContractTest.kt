package com.omnimesh.core.service

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.set
import io.kotest.property.arbitrary.stringPattern
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MessagingServiceContractTest {
    @Test
    fun `internet consent defaults to off and not bridging`() {
        val state = InternetConsentState()

        assertEquals(InternetMode.OFF, state.mode)
        assertFalse(state.isInternetActive)
        assertFalse(state.isBridging)
        assertFalse(state.hasAcknowledgedFirstUseDisclosure)
        assertFalse(state.hasAcknowledgedBridgeDisclosure)
    }

    @Test
    fun `internet consent flags reflect active and bridge states accurately`() =
        runTest {
            checkAll(Arb.enum<InternetMode>(), Arb.boolean(), Arb.boolean()) { mode, firstUse, bridgeAck ->
                val state =
                    InternetConsentState(
                        mode = mode,
                        hasAcknowledgedFirstUseDisclosure = firstUse,
                        hasAcknowledgedBridgeDisclosure = bridgeAck,
                    )

                assertEquals(mode != InternetMode.OFF, state.isInternetActive)
                assertEquals(mode == InternetMode.BRIDGE, state.isBridging)
            }
        }

    @Test
    fun `chat message internet badge flag is true iff any used transport is internet`() =
        runTest {
            checkAll(Arb.set(Arb.enum<TransportKind>(), 0..5)) { transports ->
                val message =
                    ChatMessage(
                        id = MessageId("00112233445566778899aabbccddeeff"),
                        contactId = ContactId("a".repeat(64)),
                        direction = MessageDirection.OUTBOUND,
                        body = "We are safe at the school.",
                        createdAtEpochMillis = 1_000L,
                        expiresAtEpochMillis = 86_401_000L,
                        deliveryState = DeliveryState.Queued,
                        transportsUsed = transports,
                    )

                assertEquals(
                    transports.contains(TransportKind.INTERNET_NOSTR),
                    message.hasInternetTransport,
                )
            }
        }

    @Test
    fun `identifiers reject blank values`() {
        assertThrows(IllegalArgumentException::class.java) {
            ContactId("   ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MessageId("")
        }
    }

    @Test
    fun `counts reject negative values`() {
        val contact =
            ContactRecord(
                id = ContactId("a".repeat(64)),
                displayName = "Alice",
                ed25519PublicKeyHex = "aa".repeat(32),
                x25519PublicKeyHex = "bb".repeat(32),
                keyId = "0123456789abcdef",
                fingerprint = "FEED5-6C687-2254E-86C4A-FF5C9-DA33F",
                verificationStatus = VerificationStatus.UNVERIFIED,
                relation = ContactRelation.CONTACT,
                addedAtEpochMillis = 1_000L,
            )

        assertThrows(IllegalArgumentException::class.java) {
            ConversationSummary(
                contact = contact,
                lastMessagePreview = null,
                lastActivityEpochMillis = null,
                unreadCount = -1,
                pendingOutboundCount = 0,
            )
        }

        assertThrows(IllegalArgumentException::class.java) {
            MeshStatus(blePeerCount = -1)
        }

        assertThrows(IllegalArgumentException::class.java) {
            TransportStatus(
                transport = TransportKind.BLE,
                availability = TransportAvailability.ACTIVE,
                activePeerCount = -1,
            )
        }

        assertTrue(TransportKind.INTERNET_NOSTR.isInternet)
        assertFalse(TransportKind.BLE.isInternet)
    }

    @Test
    fun `fingerprint normalization and matching align with GV-05 6x5 uppercase hex format`() {
        val aliceGv05 = "FEED5-6C687-2254E-86C4A-FF5C9-DA33F"
        assertEquals(
            aliceGv05,
            MessagingServiceContractRules.normalizeFingerprint("feed5 6c687 2254e 86c4a ff5c9 da33f"),
        )
        assertTrue(MessagingServiceContractRules.fingerprintsMatch(aliceGv05, "feed56c6872254e86c4aff5c9da33f"))
        assertFalse(MessagingServiceContractRules.fingerprintsMatch(aliceGv05, "FEED5-6C687-2254E-86C4A-FF5C9-DA33E"))
        assertNull(MessagingServiceContractRules.normalizeFingerprint("TOO-SHORT"))
        assertNull(MessagingServiceContractRules.normalizeFingerprint("ZZZZZ-6C687-2254E-86C4A-FF5C9-DA33F"))
    }

    @Test
    fun `canonical hex ids, chat size cap, display name, contact uri, and nostr relays validate cleanly`() =
        runTest {
            assertTrue(MessagingServiceContractRules.isWithinChatTextLimit("a".repeat(3_584)))
            assertFalse(MessagingServiceContractRules.isWithinChatTextLimit("a".repeat(3_585)))
            assertFalse(MessagingServiceContractRules.isWithinChatTextLimit("   "))

            assertTrue(MessagingServiceContractRules.isValidDisplayName("Alice"))
            assertFalse(MessagingServiceContractRules.isValidDisplayName("   "))
            assertFalse(MessagingServiceContractRules.isValidDisplayName("a".repeat(65)))
            assertFalse(MessagingServiceContractRules.isValidDisplayName("Bad\nName"))

            assertTrue(MessagingServiceContractRules.isValidContactCardUri("omnimesh://c/v1/CAESBUFsaWNl"))
            assertFalse(MessagingServiceContractRules.isValidContactCardUri("omnimesh://c/v1/"))
            assertFalse(MessagingServiceContractRules.isValidContactCardUri("https://example.com/card"))
            assertFalse(MessagingServiceContractRules.isValidContactCardUri("omnimesh://c/v1/bad=padding"))

            MessagingServiceContractRules.DEFAULT_SEED_NOSTR_RELAYS.forEach { relay ->
                assertTrue(MessagingServiceContractRules.isValidNostrRelayUrl(relay))
            }
            assertFalse(MessagingServiceContractRules.isValidNostrRelayUrl("ws://insecure.example"))
            assertFalse(MessagingServiceContractRules.isValidNostrRelayUrl("wss://"))
            assertFalse(MessagingServiceContractRules.isValidNostrRelayUrl("wss://bad relay.example"))

            checkAll(Arb.stringPattern("[0-9a-f]{32}")) { hex ->
                assertTrue(MessagingServiceContractRules.isCanonicalMessageId(MessageId(hex)))
            }
            checkAll(Arb.stringPattern("[0-9a-f]{64}")) { hex ->
                assertTrue(MessagingServiceContractRules.isCanonicalContactId(ContactId(hex)))
            }
        }
}
