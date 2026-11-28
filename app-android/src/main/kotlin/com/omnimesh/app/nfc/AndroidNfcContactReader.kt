package com.omnimesh.app.nfc

import android.app.Activity
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Build
import com.omnimesh.core.nfc.NfcContactPayloadCodec
import com.omnimesh.transport.nfc.NfcContactExchangeAdapter
import com.omnimesh.transport.nfc.NfcContactResult

/**
 * Live Android NFC tag contact-exchange bridge (`Phase 2`).
 *
 * Connects Android NFC foreground reader mode and `ACTION_NDEF_DISCOVERED` intents directly to
 * [NfcContactExchangeAdapter] and [NfcContactPayloadCodec] (`< 1 KB` contact cards only), while
 * keeping static QR as the universal fallback when NFC is unavailable or disabled.
 */
public object AndroidNfcContactReader {
    private const val READER_FLAGS: Int =
        NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V

    public fun enableForegroundTagReading(
        activity: Activity,
        onContactResult: (NfcContactResult) -> Unit,
    ): Boolean {
        val adapter = NfcAdapter.getDefaultAdapter(activity)
        val ready = adapter != null && adapter.isEnabled
        if (ready) {
            runCatching {
                adapter.enableReaderMode(
                    activity,
                    { tag ->
                        val result = readContactFromTag(tag)
                        activity.runOnUiThread { onContactResult(result) }
                    },
                    READER_FLAGS,
                    null,
                )
            }
        }
        return ready
    }

    public fun disableForegroundTagReading(activity: Activity) {
        runCatching { NfcAdapter.getDefaultAdapter(activity)?.disableReaderMode(activity) }
    }

    public fun parseNdefFromIntent(intent: Intent?): NfcContactResult? {
        val validAction =
            intent != null &&
                (
                    intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED ||
                        intent.action == NfcAdapter.ACTION_TAG_DISCOVERED
                )
        return if (!validAction) {
            null
        } else {
            val firstNdef = extractFirstNdefMessage(intent)
            if (firstNdef != null) {
                parseNdefMessageWithCoreFallback(firstNdef)
            } else {
                val tag = extractTag(intent)
                tag?.let(::readContactFromTag)
            }
        }
    }

    public fun readContactFromTag(tag: Tag): NfcContactResult {
        val ndef = Ndef.get(tag)
        return if (ndef == null) {
            NfcContactResult.Rejected("NFC tag is not NDEF formatted — use Static QR fallback")
        } else {
            runCatching {
                ndef.connect()
                val msg = ndef.ndefMessage ?: ndef.cachedNdefMessage
                if (msg != null) {
                    parseNdefMessageWithCoreFallback(msg)
                } else {
                    NfcContactResult.Rejected("Empty NFC tag — use Static QR fallback")
                }
            }.also {
                runCatching { ndef.close() }
            }.getOrElse { err ->
                NfcContactResult.Rejected("NFC read failed: ${err.message ?: "unknown error"}")
            }
        }
    }

    /**
     * Parses [message] via [NfcContactExchangeAdapter] and cross-checks raw NDEF bytes with
     * pure-Kotlin [NfcContactPayloadCodec] when Android URI extraction is absent.
     */
    public fun parseNdefMessageWithCoreFallback(message: NdefMessage): NfcContactResult {
        val primary = NfcContactExchangeAdapter.parseContactNdefMessage(message)
        return if (primary is NfcContactResult.ContactCardUri) {
            primary
        } else {
            val rawUri = runCatching { NfcContactPayloadCodec.extractContactUri(message.toByteArray()) }.getOrNull()
            if (rawUri != null) {
                NfcContactResult.ContactCardUri(rawUri)
            } else {
                primary
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractFirstNdefMessage(intent: Intent): NdefMessage? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)?.firstOrNull()
        } else {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)?.firstOrNull() as? NdefMessage
        }

    @Suppress("DEPRECATION")
    private fun extractTag(intent: Intent): Tag? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        }
}
