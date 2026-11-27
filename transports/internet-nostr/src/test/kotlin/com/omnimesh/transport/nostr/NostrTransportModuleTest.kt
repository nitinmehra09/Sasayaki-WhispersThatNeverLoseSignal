package com.omnimesh.transport.nostr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NostrTransportModuleTest {
    @Test
    fun `nostr transport module id matches specification`() {
        assertEquals("internet-nostr", NostrTransportModule.TRANSPORT_ID)
    }
}
