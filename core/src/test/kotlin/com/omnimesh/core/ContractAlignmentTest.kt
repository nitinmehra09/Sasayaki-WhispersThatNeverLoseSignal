package com.omnimesh.core

import com.omnimesh.core.crypto.DecryptionKeyDescriptor
import com.omnimesh.core.crypto.PublicIdentity
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.store.AppSettings
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.StoredWireFragment
import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.NostrSubscriptionConfig
import com.omnimesh.core.transport.PeerId
import com.omnimesh.core.transport.TransportId
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ContractAlignmentTest {
    @Test
    fun `bytes wrapper round-trips hex and isolates caller mutations`() =
        runTest {
            checkAll(Arb.byteArray(Arb.int(0..64), Arb.byte())) { raw ->
                val mutableCopy = raw.copyOf()
                val wrapped = Bytes.copyOf(mutableCopy)
                if (mutableCopy.isNotEmpty()) {
                    mutableCopy[0] = (mutableCopy[0].toInt() xor 0xFF).toByte()
                }
                assertArrayEquals(raw, wrapped.toByteArray())
                assertEquals(wrapped, Bytes.fromHex(wrapped.toHexLower()))
                assertEquals(wrapped.hashCode(), Bytes.fromHex(wrapped.toHexLower()).hashCode())
            }
        }

    @Test
    fun `inbound frame defensively copies bytes on write and read`() {
        val original = byteArrayOf(0x01, 0x20, 0x01, 0x00)
        val input = original.copyOf()
        val frame =
            InboundFrame(
                transportId = TransportId.BLE,
                bytes = input,
                fromPeer = PeerId("peer-1"),
                receivedAtMonotonicMs = 10L,
                receivedAtWallMs = 1_000L,
            )
        input[0] = 0x7F
        assertArrayEquals(original, frame.bytes)

        val readOut = frame.bytes
        readOut[0] = 0x55
        assertArrayEquals(original, frame.bytes)
    }

    @Test
    fun `transport ids align with messaging service transport kinds`() {
        assertEquals(TransportKind.BLE, TransportId.BLE.kind)
        assertFalse(TransportId.BLE.kind.isInternet)
        assertEquals(TransportKind.INTERNET_NOSTR, TransportId.INTERNET_NOSTR.kind)
        assertTrue(TransportId.INTERNET_NOSTR.kind.isInternet)
    }

    @Test
    fun `default settings and nostr config enforce internet off by default`() {
        val settings = AppSettings()
        assertEquals(InternetMode.OFF, settings.internetMode)
        assertFalse(settings.internetDisclosureAccepted)
        assertFalse(settings.bridgeOptInAccepted)
        assertTrue(settings.nostrRelayUrls.isEmpty())

        val nostrConfig = NostrSubscriptionConfig()
        assertEquals(InternetMode.OFF, nostrConfig.mode)
        assertTrue(nostrConfig.relayUrls.isEmpty())
        assertTrue(nostrConfig.ownMailboxTags.isEmpty())
    }

    @Test
    fun `public identity and fragment bounds reject malformed inputs`() {
        val edPk = Bytes.copyOf(ByteArray(32) { 0x11 })
        val xPk = Bytes.copyOf(ByteArray(32) { 0x22 })
        val keyId = Bytes.copyOf(ByteArray(8) { 0x33 })

        val identity = PublicIdentity(edPk, xPk, keyId)
        val descriptor = DecryptionKeyDescriptor(keyId, xPk, isPrimary = true)
        assertEquals(identity.keyId, descriptor.keyId)
        assertNotEquals(edPk, xPk)

        assertThrows(IllegalArgumentException::class.java) {
            PublicIdentity(Bytes.copyOf(ByteArray(31)), xPk, keyId)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StoredWireFragment(
                msgId = Bytes.copyOf(ByteArray(16)),
                fragIndex = 1,
                fragTotal = 1,
                frameBytes = Bytes.copyOf(byteArrayOf(0x01)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PeerId("   ")
        }
    }
}
