package com.omnimesh.transport.wifi

import com.omnimesh.core.transport.SendResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanAutoMeshTransportTest {
    @Test
    fun `LanAutoMeshTransport delivers opaque 408B wire frame automatically over local TCP`(): Unit =
        runBlocking {
            val nodeA = LanAutoMeshTransport(tcpPort = 0, enableUdpDiscovery = false)
            val nodeB = LanAutoMeshTransport(tcpPort = 0, enableUdpDiscovery = false)
            try {
                nodeA.start()
                nodeB.start()
                assertTrue(nodeA.boundTcpPort > 0)
                assertTrue(nodeB.boundTcpPort > 0)

                nodeA.registerDirectPeer("peer-b", "127.0.0.1", nodeB.boundTcpPort)
                assertTrue(nodeA.isAvailable.value)

                val sampleFrame = ByteArray(408) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
                var received: ByteArray? = null
                val collector =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        received = withTimeout(3_000L) { nodeB.inboundFrames.first().bytes }
                    }

                assertEquals(SendResult.Sent, nodeA.send(sampleFrame))
                collector.join()
                assertArrayEquals(sampleFrame, received)
            } finally {
                nodeA.stop()
                nodeB.stop()
            }
        }
}
