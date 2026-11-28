package com.omnimesh.transport.nostr

import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.transport.NostrSubscriptionConfig
import com.omnimesh.core.transport.SendResult
import com.omnimesh.core.transport.Transport
import com.omnimesh.simulator.TransportConformanceSuite
import com.omnimesh.simulator.TransportPairHarness
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private class LocalMockNostrRelay {
    private val server = MockWebServer()
    val openSocketCount = AtomicInteger(0)
    val totalConnectionAttempts = AtomicInteger(0)
    val receivedEvents = CopyOnWriteArrayList<JsonObject>()
    private val clientSockets = ConcurrentHashMap<WebSocket, MutableMap<String, Set<String>>>()

    fun start(): String {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    totalConnectionAttempts.incrementAndGet()
                    return MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response,
                            ) {
                                openSocketCount.incrementAndGet()
                                clientSockets[webSocket] = ConcurrentHashMap()
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                handleClientMessage(webSocket, text)
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                if (clientSockets.remove(webSocket) != null) {
                                    openSocketCount.decrementAndGet()
                                }
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                if (clientSockets.remove(webSocket) != null) {
                                    openSocketCount.decrementAndGet()
                                }
                            }
                        },
                    )
                }
            }
        server.start()
        return server.url("/").toString().replaceFirst("http://", "ws://")
    }

    private fun handleClientMessage(
        webSocket: WebSocket,
        text: String,
    ) {
        val arr = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return
        if (arr.isEmpty()) return
        when (arr[0].jsonPrimitive.content) {
            "REQ" -> {
                if (arr.size >= 3) {
                    val subId = arr[1].jsonPrimitive.content
                    val tags =
                        arr[2]
                            .jsonObject["#t"]
                            ?.jsonArray
                            ?.map { it.jsonPrimitive.content }
                            ?.toSet()
                            .orEmpty()
                    clientSockets[webSocket]?.put(subId, tags)
                }
            }

            "CLOSE" -> {
                if (arr.size >= 2) {
                    clientSockets[webSocket]?.remove(arr[1].jsonPrimitive.content)
                }
            }

            "EVENT" -> {
                if (arr.size >= 2) {
                    broadcastEvent(webSocket, arr[1].jsonObject)
                }
            }
        }
    }

    private fun broadcastEvent(
        senderWs: WebSocket,
        event: JsonObject,
    ) {
        receivedEvents.add(event)
        val eventTags =
            event["tags"]
                ?.jsonArray
                ?.filter { it.jsonArray.size >= 2 && it.jsonArray[0].jsonPrimitive.content == "t" }
                ?.map { it.jsonArray[1].jsonPrimitive.content }
                ?.toSet()
                .orEmpty()
        for ((clientWs, subs) in clientSockets) {
            if (clientWs == senderWs) continue
            val matchSub = subs.entries.firstOrNull { (_, wanted) -> wanted.any { it in eventTags } }
            if (matchSub != null) {
                val msg =
                    buildJsonArray {
                        add(JsonPrimitive("EVENT"))
                        add(JsonPrimitive(matchSub.key))
                        add(event)
                    }.toString()
                clientWs.send(msg)
            }
        }
    }

    fun shutdown() {
        server.shutdown()
    }
}

class NostrTransportConformanceTest {
    @Test
    fun `NostrTransport passes shared TransportConformanceSuite TC-01 through TC-10 against local mock relay`() =
        runBlocking {
            val relay = LocalMockNostrRelay()
            val wsUrl = relay.start()
            try {
                TransportConformanceSuite.runAllCommonChecks(
                    scope = this,
                    createHarness = {
                        val a = NostrTransport(allowCleartextWsForTests = true)
                        val b = NostrTransport(allowCleartextWsForTests = true)
                        val tag = "om1-m-conformance-shared"
                        a.setDefaultConformanceTag(tag)
                        b.setDefaultConformanceTag(tag)
                        a.configure(NostrSubscriptionConfig(InternetMode.OWN_MESSAGES, listOf(wsUrl), setOf(tag)))
                        b.configure(NostrSubscriptionConfig(InternetMode.OWN_MESSAGES, listOf(wsUrl), setOf(tag)))
                        object : TransportPairHarness {
                            override val nodeA: Transport = a
                            override val nodeB: Transport = b

                            override suspend fun awaitReady() {
                                withTimeout(5_000L) {
                                    while (!a.isAvailable.value || !b.isAvailable.value) {
                                        delay(20)
                                    }
                                }
                                delay(80)
                            }
                        }
                    },
                    deliveryTimeoutMs = 5_000L,
                )
            } finally {
                relay.shutdown()
            }
        }

    @Test
    fun `TC-11 enforces OFF zero-IO, throwaway keys, immediate shutdown, and Phase 7 satellite slow-link`() =
        runBlocking {
            val relay = LocalMockNostrRelay()
            val wsUrl = relay.start()
            val expSec = 1_800_000_000L
            try {
                val transport = NostrTransport(allowCleartextWsForTests = true)
                val offCfg = NostrSubscriptionConfig(InternetMode.OFF, listOf(wsUrl), setOf("om1-m-a"))
                transport.configure(offCfg)
                transport.start()
                delay(100)
                assertEquals(0, relay.totalConnectionAttempts.get())
                assertTrue(transport.send(byteArrayOf(0x01, 0x02)) is SendResult.Unavailable)
                assertTrue(transport.sendAddressed(byteArrayOf(0x01), "om1-m-b", expSec) is SendResult.Unavailable)
                assertTrue(transport.sendBridged(byteArrayOf(0x01), expSec) is SendResult.Unavailable)

                val ownCfg = NostrSubscriptionConfig(InternetMode.OWN_MESSAGES, listOf(wsUrl), setOf("om1-m-a"))
                transport.configure(ownCfg)
                transport.start()
                withTimeout(5_000L) { while (!transport.isAvailable.value) delay(20) }
                assertTrue(transport.sendBridged(byteArrayOf(0x01), expSec) is SendResult.Unavailable)
                assertTrue(transport.sendAddressed(byteArrayOf(0x01, 0x02), "om1-m-b", expSec) is SendResult.Sent)
                assertTrue(transport.sendAddressed(byteArrayOf(0x03, 0x04), "om1-m-b", expSec) is SendResult.Sent)
                withTimeout(3_000L) { while (relay.receivedEvents.size < 2) delay(20) }
                val pub1 = relay.receivedEvents[0]["pubkey"]!!.jsonPrimitive.content
                val pub2 = relay.receivedEvents[1]["pubkey"]!!.jsonPrimitive.content
                assertNotEquals(pub1, pub2, "Each Nostr event MUST use a fresh throwaway secp256k1 key")

                // Phase 7 Satellite Slow-Link profile disables bridging and caps frames at 408B
                // (allows minimum encrypted v1 chat messages & signed receipts while blocking 480B multi-frag)
                val bridgeCfg = NostrSubscriptionConfig(InternetMode.BRIDGE, listOf(wsUrl), setOf("om1-m-a"))
                transport.configure(bridgeCfg)
                transport.setLinkProfile(NostrLinkProfile.SATELLITE_SLOW_LINK)
                assertEquals(NostrLinkProfile.SATELLITE_SLOW_LINK_MAX_FRAME_BYTES, transport.maxPayloadBytes())
                assertTrue(transport.sendBridged(byteArrayOf(0x01), expSec) is SendResult.Unavailable)
                val bigRes = transport.sendAddressed(ByteArray(480) { 0x11 }, "om1-m-b", expSec)
                assertTrue(bigRes is SendResult.PermanentFailure)
                val minEncryptedRes = transport.sendAddressed(ByteArray(408) { 0x22 }, "om1-m-b", expSec)
                assertTrue(minEncryptedRes is SendResult.Sent)

                // Transitioning back to OFF closes all sockets immediately
                transport.configure(offCfg)
                withTimeout(1_000L) { while (relay.openSocketCount.get() > 0) delay(20) }
                assertEquals(0, relay.openSocketCount.get())
                assertTrue(transport.send(byteArrayOf(0x05)) is SendResult.Unavailable)
            } finally {
                relay.shutdown()
            }
        }
}
