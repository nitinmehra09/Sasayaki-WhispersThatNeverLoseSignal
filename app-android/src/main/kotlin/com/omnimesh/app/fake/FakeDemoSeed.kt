package com.omnimesh.app.fake

import com.omnimesh.core.service.ChatMessage
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.ContactRecord
import com.omnimesh.core.service.ContactRelation
import com.omnimesh.core.service.DeliveryState
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.service.MessageId
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.service.VerificationStatus

internal data class SeededDemoData(
    val contacts: List<ContactRecord>,
    val messagesByContact: Map<ContactId, List<ChatMessage>>,
)

internal object FakeDemoSeed {
    private const val DEFAULT_EXPIRY_MS: Long = 86_400_000L

    fun create(
        now: Long,
        nextMessageId: () -> MessageId,
    ): SeededDemoData {
        val aliceEd = FakeIdentityCodec.deterministicHex(32, "demo-alice-ed")
        val aliceX = FakeIdentityCodec.deterministicHex(32, "demo-alice-x")
        val aliceId = ContactId(aliceEd)
        val alice =
            ContactRecord(
                id = aliceId,
                displayName = "Alice (Verified)",
                ed25519PublicKeyHex = aliceEd,
                x25519PublicKeyHex = aliceX,
                keyId = FakeIdentityCodec.deriveKeyIdHex(aliceEd, aliceX),
                fingerprint = FakeIdentityCodec.deriveFingerprint(aliceEd, aliceX),
                verificationStatus = VerificationStatus.VERIFIED,
                relation = ContactRelation.CONTACT,
                addedAtEpochMillis = now - 3_600_000L,
                verifiedAtEpochMillis = now - 3_500_000L,
            )
        val aliceMessages =
            listOf(
                ChatMessage(
                    id = nextMessageId(),
                    contactId = aliceId,
                    direction = MessageDirection.INBOUND,
                    body = "We are safe at the community school.",
                    createdAtEpochMillis = now - 600_000L,
                    expiresAtEpochMillis = now + DEFAULT_EXPIRY_MS,
                    deliveryState = DeliveryState.Delivered(TransportKind.BLE, now - 595_000L),
                    transportsUsed = setOf(TransportKind.BLE),
                    isIncomingVerifiedSender = true,
                ),
                ChatMessage(
                    id = nextMessageId(),
                    contactId = aliceId,
                    direction = MessageDirection.OUTBOUND,
                    body = "Copy that — heading over with water and power banks.",
                    createdAtEpochMillis = now - 300_000L,
                    expiresAtEpochMillis = now + DEFAULT_EXPIRY_MS,
                    deliveryState = DeliveryState.SentUnconfirmed(TransportKind.BLE, now - 290_000L),
                    transportsUsed = setOf(TransportKind.BLE),
                ),
            )

        val bobEd = FakeIdentityCodec.deterministicHex(32, "demo-bob-ed")
        val bobX = FakeIdentityCodec.deterministicHex(32, "demo-bob-x")
        val bobId = ContactId(bobEd)
        val bob =
            ContactRecord(
                id = bobId,
                displayName = "Bob (Unverified)",
                ed25519PublicKeyHex = bobEd,
                x25519PublicKeyHex = bobX,
                keyId = FakeIdentityCodec.deriveKeyIdHex(bobEd, bobX),
                fingerprint = FakeIdentityCodec.deriveFingerprint(bobEd, bobX),
                verificationStatus = VerificationStatus.UNVERIFIED,
                relation = ContactRelation.CONTACT,
                addedAtEpochMillis = now - 1_800_000L,
            )

        return SeededDemoData(
            contacts = listOf(alice, bob),
            messagesByContact = mapOf(aliceId to aliceMessages),
        )
    }
}
