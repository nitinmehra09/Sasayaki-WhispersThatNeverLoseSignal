package com.omnimesh.core.service

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.set
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
                        contactId = ContactId("contact-1"),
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
                id = ContactId("contact-1"),
                displayName = "Alice",
                ed25519PublicKeyHex = "aa".repeat(32),
                x25519PublicKeyHex = "bb".repeat(32),
                keyId = "k1",
                fingerprint = "12345-67890-ABCDE",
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
}
