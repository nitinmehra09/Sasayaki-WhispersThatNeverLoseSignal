package com.omnimesh.app

import com.omnimesh.app.fake.FakeMessagingService
import com.omnimesh.core.service.ContactRelation
import com.omnimesh.core.service.DeliveryState
import com.omnimesh.core.service.DisclosureType
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessagingServiceContractRules
import com.omnimesh.core.service.ServiceError
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.service.VerificationStatus
import com.omnimesh.core.service.WipeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeMessagingServiceTest {
    @Test
    fun `internet defaults off enforces disclosures and preserves queued messages on shutdown`() =
        runTest {
            val service = FakeMessagingService(seedDemoData = true)
            service.start()
            service.simulateBlePeerCount(0)

            assertEquals(InternetMode.OFF, service.internetConsent.value.mode)

            // First enable without disclosure fails cleanly
            val deniedFirst = service.setInternetMode(InternetMode.OWN_MESSAGES)
            assertEquals(
                ServiceResult.Failure(ServiceError.DisclosureRequired(DisclosureType.INTERNET_FIRST_USE)),
                deniedFirst,
            )

            // Enable OWN_MESSAGES after first-use disclosure
            assertTrue(
                service.setInternetMode(
                    mode = InternetMode.OWN_MESSAGES,
                    acknowledgedFirstUseDisclosure = true,
                ) is ServiceResult.Success,
            )
            assertTrue(service.internetConsent.value.isInternetActive)

            // Bridge requires separate bridge disclosure
            val deniedBridge = service.setInternetMode(InternetMode.BRIDGE)
            assertEquals(
                ServiceResult.Failure(ServiceError.DisclosureRequired(DisclosureType.BRIDGE_OPT_IN)),
                deniedBridge,
            )
            assertTrue(
                service.setInternetMode(
                    mode = InternetMode.BRIDGE,
                    acknowledgedBridgeDisclosure = true,
                ) is ServiceResult.Success,
            )
            assertTrue(service.internetConsent.value.isBridging)

            // Send queued message while internet is active, then disable internet immediately
            val alice = service.contacts.value.first()
            val sentRes = service.sendMessage(alice.id, "Queued before internet shutoff")
            assertTrue(sentRes is ServiceResult.Success)
            val msg = (sentRes as ServiceResult.Success).value
            assertEquals(DeliveryState.Queued, msg.deliveryState)

            assertTrue(service.disableInternetImmediately() is ServiceResult.Success)
            assertEquals(InternetMode.OFF, service.internetConsent.value.mode)

            // Message stays preserved and shows WaitingInternetOff because BLE peer count == 0
            val threadAfterOff = service.observeMessages(alice.id).first()
            val updated = threadAfterOff.first { it.id == msg.id }
            assertEquals(DeliveryState.WaitingInternetOff, updated.deliveryState)

            // When a local BLE peer appears, the queued message immediately becomes Queued again
            service.simulateBlePeerCount(1)
            val threadWithBle = service.observeMessages(alice.id).first()
            assertEquals(DeliveryState.Queued, threadWithBle.first { it.id == msg.id }.deliveryState)
        }

    @Test
    fun `chat cap blocked contacts internet badge persistence and relay validation work`() =
        runTest {
            val service = FakeMessagingService(seedDemoData = true)
            service.start()
            val alice = service.contacts.value.first()

            val oversize = "x".repeat(MessagingServiceContractRules.MAX_CHAT_TEXT_BYTES + 1)
            val tooLarge = service.sendMessage(alice.id, oversize)
            assertTrue(tooLarge is ServiceResult.Failure && tooLarge.error is ServiceError.MessageTooLarge)

            val okMsg = (service.sendMessage(alice.id, "Via internet") as ServiceResult.Success).value
            service.simulateAdvanceDeliveryState(
                okMsg.id,
                DeliveryState.Delivered(TransportKind.INTERNET_NOSTR, 5_000L),
            )
            service.disableInternetImmediately()
            val stored = service.observeMessages(alice.id).first().first { it.id == okMsg.id }
            assertTrue(
                "Internet badge must remain on message after Internet Mode turns off",
                stored.hasInternetTransport,
            )

            assertTrue(service.blockContact(alice.id) is ServiceResult.Success)
            val blockedSend = service.sendMessage(alice.id, "Should fail")
            assertEquals(ServiceResult.Failure(ServiceError.ContactBlocked(alice.id)), blockedSend)

            assertTrue(service.updateNostrRelays(listOf("ws://bad.relay")) is ServiceResult.Failure)
            val goodRelays = service.updateNostrRelays(listOf("wss://relay.damus.io", "wss://nos.lol"))
            assertTrue(goodRelays is ServiceResult.Success)
        }

    @Test
    fun `contact import fingerprint verification key change requests and panic wipe recovery work`() =
        runTest {
            val peerService = FakeMessagingService(seedDemoData = false)
            val peerCard = peerService.localIdentity.value!!.contactCardPayload

            val service = FakeMessagingService(seedDemoData = true)
            service.start()
            val originalIdentity = service.localIdentity.value!!

            val imported = (service.importContactCard(peerCard) as ServiceResult.Success).value
            assertEquals(VerificationStatus.UNVERIFIED, imported.verificationStatus)

            assertTrue(
                service.markContactVerified(
                    imported.id,
                    "00000-00000-00000-00000-00000-00000",
                ) is ServiceResult.Failure,
            )
            val verified =
                (
                    service.markContactVerified(
                        imported.id,
                        imported.fingerprint.lowercase(),
                    ) as ServiceResult.Success
                ).value
            assertEquals(VerificationStatus.VERIFIED, verified.verificationStatus)

            // Key change clears VERIFIED and transitions to KEY_CHANGED -> UNVERIFIED on accept
            service.simulateContactKeyChange(imported.id)
            assertEquals(
                VerificationStatus.KEY_CHANGED,
                service.contacts.value
                    .first { it.id == imported.id }
                    .verificationStatus,
            )
            val acceptedKey =
                (
                    service.acknowledgeKeyChange(
                        imported.id,
                        acceptNewKey = true,
                    ) as ServiceResult.Success
                ).value
            assertEquals(VerificationStatus.UNVERIFIED, acceptedKey.verificationStatus)

            // Unknown sender request -> accept
            val req = service.simulateIncomingRequest("Stranger", "Hi!")
            assertEquals(ContactRelation.MESSAGE_REQUEST, req.relation)
            assertTrue(service.messageRequests.value.any { it.id == req.id })
            assertTrue(service.acceptMessageRequest(req.id) is ServiceResult.Success)
            assertFalse(service.messageRequests.value.any { it.id == req.id })

            // Panic wipe clears everything and allows fresh start()
            assertTrue(service.requestPanicWipe() is ServiceResult.Success)
            assertEquals(WipeState.Completed, service.wipeState.value)
            assertNull(service.localIdentity.value)
            assertTrue(service.contacts.value.isEmpty())
            assertEquals(InternetMode.OFF, service.internetConsent.value.mode)

            assertTrue(service.start() is ServiceResult.Success)
            assertEquals(WipeState.Idle, service.wipeState.value)
            assertNotNull(service.localIdentity.value)
            assertNotEquals(originalIdentity.ed25519PublicKeyHex, service.localIdentity.value!!.ed25519PublicKeyHex)
        }
}
