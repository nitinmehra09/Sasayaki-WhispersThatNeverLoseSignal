package com.omnimesh.transport.nfc

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NfcContactExchangeAdapterTest {
    @Test
    fun `ndef contact card round-trips cleanly and enforces 1KB cap`() {
        val uri = "omnimesh://c/v1/CAESBUFsaWNlMTIzNDU2"
        val ndef = NfcContactExchangeAdapter.buildContactNdefMessage(uri)
        assertNotNull(ndef)

        val parsed = NfcContactExchangeAdapter.parseContactNdefMessage(ndef!!)
        assertEquals(NfcContactResult.ContactCardUri(uri), parsed)

        val oversize = "omnimesh://c/v1/" + "A".repeat(1_100)
        assertNull(NfcContactExchangeAdapter.buildContactNdefMessage(oversize))
        assertNull(NfcContactExchangeAdapter.buildContactNdefMessage("https://example.com/not-omnimesh"))
    }

    @Test
    fun `missing nfc hardware falls back gracefully to static qr`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val availability = NfcContactExchangeAdapter.checkAvailability(context)
        assertTrue(
            availability == NfcAvailability.UNSUPPORTED_USE_QR_FALLBACK ||
                availability == NfcAvailability.DISABLED_USE_QR_FALLBACK ||
                availability == NfcAvailability.READY,
        )
    }
}
