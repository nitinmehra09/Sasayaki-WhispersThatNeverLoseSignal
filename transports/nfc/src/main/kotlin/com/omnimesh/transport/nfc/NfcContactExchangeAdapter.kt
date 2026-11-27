package com.omnimesh.transport.nfc

import android.content.Context
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import com.omnimesh.core.service.MessagingServiceContractRules

public enum class NfcAvailability {
    READY,
    DISABLED_USE_QR_FALLBACK,
    UNSUPPORTED_USE_QR_FALLBACK,
}

public sealed interface NfcContactResult {
    public data class ContactCardUri(
        val uri: String,
    ) : NfcContactResult

    public data class Rejected(
        val reason: String,
    ) : NfcContactResult
}

/**
 * Phase 2 NFC tag contact-exchange adapter (`< 1 KB` contact cards only, with static QR fallback).
 */
public object NfcContactExchangeAdapter {
    public const val TRANSPORT_ID: String = "nfc"
    public const val MAX_CONTACT_PAYLOAD_BYTES: Int = 1_024

    public fun checkAvailability(context: Context): NfcAvailability {
        val adapter = NfcAdapter.getDefaultAdapter(context)
        return when {
            adapter == null -> NfcAvailability.UNSUPPORTED_USE_QR_FALLBACK
            !adapter.isEnabled -> NfcAvailability.DISABLED_USE_QR_FALLBACK
            else -> NfcAvailability.READY
        }
    }

    public fun buildContactNdefMessage(contactCardUri: String): NdefMessage? {
        val trimmed = contactCardUri.trim()
        val byteLen = trimmed.encodeToByteArray().size
        val valid =
            MessagingServiceContractRules.isValidContactCardUri(trimmed) &&
                byteLen in 1..MAX_CONTACT_PAYLOAD_BYTES
        return if (valid) {
            NdefMessage(arrayOf(NdefRecord.createUri(trimmed)))
        } else {
            null
        }
    }

    public fun parseContactNdefMessage(message: NdefMessage): NfcContactResult {
        val uriRecord = message.records.firstOrNull { it.toUri() != null }
        val candidate = uriRecord?.toUri()?.toString()?.trim()
        return when {
            candidate == null -> NfcContactResult.Rejected("NFC tag does not contain an OmniMesh URI record")
            candidate.encodeToByteArray().size > MAX_CONTACT_PAYLOAD_BYTES ->
                NfcContactResult.Rejected("NFC contact card exceeds $MAX_CONTACT_PAYLOAD_BYTES-byte cap")
            !MessagingServiceContractRules.isValidContactCardUri(candidate) ->
                NfcContactResult.Rejected("NFC URI is not a valid omnimesh://c/v1/ contact card")
            else -> NfcContactResult.ContactCardUri(candidate)
        }
    }
}
