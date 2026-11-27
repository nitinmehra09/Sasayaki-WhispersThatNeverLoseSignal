package com.omnimesh.core.envelope

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder

public data class SealedEnvelope(
    val msgId: Bytes,
    val msgType: Int,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val relayExpirySec: Long,
    val codecId: Int,
    val paddingBucketSize: Int,
    val encryptedBlob: Bytes,
    val wireFrames: List<Bytes>,
)

public data class OpenedEnvelope(
    val msgType: Int,
    val ttl: Int,
    val codecId: Int,
    val inner: InnerMessageData,
)

/**
 * End-to-end envelope sealer and opener implementing `docs/protocol-spec.md` Section 5.
 */
public class EnvelopeProcessor(
    private val crypto: CryptoBackend,
    private val keyStore: KeyStore,
    private val canonicalFragPayloadBytes: Int = ProtocolConstants.CANONICAL_FRAG_PAYLOAD_BYTES,
) {
    public suspend fun sealDirectMessage(
        recipientEd25519Pk: Bytes,
        recipientX25519Pk: Bytes,
        recipientKeyId: Bytes,
        chat: TextChatData,
        createdAtMs: Long,
        expiresAtMs: Long = createdAtMs + ProtocolConstants.DEFAULT_EXPIRY_MS,
        msgIdOverride: Bytes? = null,
        ephemeralSecretOverride: ByteArray? = null,
    ): SealedEnvelope {
        val textBytes = chat.text.toByteArray(Charsets.UTF_8)
        if (textBytes.isEmpty() || textBytes.size > ProtocolConstants.MAX_CHAT_TEXT_BYTES) {
            throw ProtocolException(ProtocolError.PAYLOAD_TOO_LARGE)
        }
        val replyBytes = chat.replyToMsgIdHex.toByteArray(Charsets.UTF_8)
        val bodyCanonical =
            ByteBuffer
                .allocate(4 + textBytes.size + 2 + replyBytes.size)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(textBytes.size)
                .put(textBytes)
                .putShort(replyBytes.size.toShort())
                .put(replyBytes)
                .array()

        return sealInternal(
            msgType = ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE,
            recipientEd25519Pk = recipientEd25519Pk,
            recipientX25519Pk = recipientX25519Pk,
            recipientKeyId = recipientKeyId,
            bodyCanonical = bodyCanonical,
            chat = chat,
            receipt = null,
            createdAtMs = createdAtMs,
            expiresAtMs = expiresAtMs,
            msgIdOverride = msgIdOverride,
            ephemeralSecretOverride = ephemeralSecretOverride,
        )
    }

    public suspend fun sealDeliveryReceipt(
        recipientEd25519Pk: Bytes,
        recipientX25519Pk: Bytes,
        recipientKeyId: Bytes,
        receipt: DeliveryReceiptData,
        createdAtMs: Long,
        expiresAtMs: Long = createdAtMs + ProtocolConstants.DEFAULT_EXPIRY_MS,
        msgIdOverride: Bytes? = null,
        ephemeralSecretOverride: ByteArray? = null,
    ): SealedEnvelope {
        require(receipt.ackedMsgId.size == 16) { "ackedMsgId must be 16 bytes" }
        val bodyCanonical =
            ByteBuffer
                .allocate(16 + 8)
                .order(ByteOrder.BIG_ENDIAN)
                .put(receipt.ackedMsgId.toByteArray())
                .putLong(receipt.receivedAtMs)
                .array()

        return sealInternal(
            msgType = ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT,
            recipientEd25519Pk = recipientEd25519Pk,
            recipientX25519Pk = recipientX25519Pk,
            recipientKeyId = recipientKeyId,
            bodyCanonical = bodyCanonical,
            chat = null,
            receipt = receipt,
            createdAtMs = createdAtMs,
            expiresAtMs = expiresAtMs,
            msgIdOverride = msgIdOverride,
            ephemeralSecretOverride = ephemeralSecretOverride,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun sealInternal(
        msgType: Int,
        recipientEd25519Pk: Bytes,
        recipientX25519Pk: Bytes,
        recipientKeyId: Bytes,
        bodyCanonical: ByteArray,
        chat: TextChatData?,
        receipt: DeliveryReceiptData?,
        createdAtMs: Long,
        expiresAtMs: Long,
        msgIdOverride: Bytes?,
        ephemeralSecretOverride: ByteArray?,
    ): SealedEnvelope {
        val senderId = keyStore.getOrCreateIdentity()
        val msgId = msgIdOverride ?: Bytes.copyOf(crypto.randomBytes(16))
        val msgIdBytes = msgId.toByteArray()
        val payloadHash = ProtocolCrypto.computePayloadHash(crypto, msgType, bodyCanonical)
        val canonicalSigned =
            ProtocolCrypto.buildCanonicalSignedBytes(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                msgType = msgType,
                msgId = msgIdBytes,
                senderIdentity = senderId,
                recipientEd25519Pk = recipientEd25519Pk.toByteArray(),
                recipientKeyId = recipientKeyId.toByteArray(),
                createdAtMs = createdAtMs,
                expiresAtMs = expiresAtMs,
                payloadHash = payloadHash,
            )
        val signature = keyStore.signCanonicalBytes(Bytes.copyOf(canonicalSigned))

        val inner =
            InnerMessageData(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                msgId = msgId,
                senderEd25519Pk = senderId.ed25519PublicKey,
                senderX25519Pk = senderId.x25519PublicKey,
                senderKeyId = senderId.keyId,
                recipientEd25519Pk = recipientEd25519Pk,
                recipientKeyId = recipientKeyId,
                createdAtMs = createdAtMs,
                expiresAtMs = expiresAtMs,
                signature = signature,
                chat = chat,
                receipt = receipt,
            )
        val protoBytes = ProtoCodec.encodeInnerMessage(inner)
        val packed = PlaintextContainerCodec.pack(protoBytes)

        val ephSk = ephemeralSecretOverride?.copyOf() ?: crypto.x25519GenerateKeyPair().privateKey
        val ephPk = crypto.x25519PublicFromPrivate(ephSk)
        val rXPkBytes = recipientX25519Pk.toByteArray()
        val sharedSecret =
            crypto.x25519ScalarMult(ephSk, rXPkBytes)
                ?: run {
                    crypto.zeroize(ephSk)
                    throw ProtocolException(ProtocolError.INVALID_EPHEMERAL_KEY)
                }

        val derived = ProtocolCrypto.deriveAeadMaterial(crypto, sharedSecret, ephPk, rXPkBytes, msgIdBytes)
        val recipientTag = ProtocolCrypto.computeRecipientTag(crypto, rXPkBytes, msgIdBytes, ephPk)
        val totalEncryptedLen = packed.bucketSize + ProtocolConstants.ENC_BLOB_OVERHEAD
        val relayExpirySec = ProtocolCrypto.quantizeRelayExpirySec(expiresAtMs)
        val aad =
            ProtocolCrypto.buildAeadAad(
                version = ProtocolConstants.PROTOCOL_VERSION,
                msgType = msgType,
                immutableFlags = 0,
                msgId = msgIdBytes,
                relayExpirySec = relayExpirySec,
                totalEncryptedLen = totalEncryptedLen,
                recipientTag = recipientTag,
                ephPk = ephPk,
            )

        val ciphertextAndTag =
            try {
                crypto.xChaCha20Poly1305Encrypt(
                    key32 = derived.aeadKey,
                    nonce24 = derived.aeadNonce,
                    plaintext = packed.containerBytes,
                    aad = aad,
                )
            } finally {
                crypto.zeroize(ephSk)
                crypto.zeroize(sharedSecret)
                derived.zeroize(crypto)
                crypto.zeroize(packed.containerBytes)
            }

        val blob = ByteArray(totalEncryptedLen)
        System.arraycopy(recipientTag, 0, blob, 0, 8)
        System.arraycopy(ephPk, 0, blob, 8, 32)
        System.arraycopy(ciphertextAndTag, 0, blob, 40, ciphertextAndTag.size)

        val frames =
            WireFrameCodec
                .fragmentEncryptedBlob(
                    msgId = msgId,
                    msgType = msgType,
                    relayExpirySec = relayExpirySec,
                    encryptedBlob = blob,
                    fragPayloadSize = canonicalFragPayloadBytes,
                ).map { Bytes.copyOf(it) }

        return SealedEnvelope(
            msgId = msgId,
            msgType = msgType,
            createdAtMs = createdAtMs,
            expiresAtMs = expiresAtMs,
            relayExpirySec = relayExpirySec,
            codecId = packed.codecId,
            paddingBucketSize = packed.bucketSize,
            encryptedBlob = Bytes.copyOf(blob),
            wireFrames = frames,
        )
    }

    /**
     * Decrypts and verifies a complete reassembled Encrypted Payload Blob for this device.
     * Throws [ProtocolException] with exact [ProtocolError] on any validation or crypto failure.
     */
    public suspend fun openReassembled(
        header: WireHeader,
        totalEncryptedLen: Int,
        encryptedBlob: ByteArray,
        nowWallMs: Long,
    ): OpenedEnvelope {
        requireProto(encryptedBlob.size == totalEncryptedLen, ProtocolError.REASSEMBLY_LEN_MISMATCH)
        requireProto(totalEncryptedLen in ProtocolConstants.VALID_BLOB_LENS, ProtocolError.REASSEMBLY_LEN_MISMATCH)
        val recipientTag = encryptedBlob.copyOfRange(0, 8)
        val ephPk = encryptedBlob.copyOfRange(8, 40)
        val ciphertextAndTag = encryptedBlob.copyOfRange(40, encryptedBlob.size)
        requireProto(!ProtocolCrypto.isAllZero(ephPk), ProtocolError.INVALID_EPHEMERAL_KEY)

        val msgIdBytes = header.msgId.toByteArray()
        val matchingKeys =
            keyStore.listDecryptionKeys().filter { desc ->
                val expected =
                    ProtocolCrypto.computeRecipientTag(
                        crypto,
                        desc.x25519PublicKey.toByteArray(),
                        msgIdBytes,
                        ephPk,
                    )
                crypto.constantTimeEquals(recipientTag, expected)
            }
        requireProto(matchingKeys.isNotEmpty(), ProtocolError.NOT_FOR_RECIPIENT)

        val aad =
            ProtocolCrypto.buildAeadAad(
                version = header.version,
                msgType = header.msgType,
                immutableFlags = header.immutableFlags,
                msgId = msgIdBytes,
                relayExpirySec = header.relayExpirySec,
                totalEncryptedLen = totalEncryptedLen,
                recipientTag = recipientTag,
                ephPk = ephPk,
            )

        val localIdentity = keyStore.getOrCreateIdentity()
        for (candidate in matchingKeys) {
            val sharedSecret =
                keyStore.computeX25519SharedSecret(candidate.keyId, Bytes.copyOf(ephPk))
                    ?: throw ProtocolException(ProtocolError.INVALID_EPHEMERAL_KEY)
            val derived =
                ProtocolCrypto.deriveAeadMaterial(
                    crypto = crypto,
                    sharedSecret = sharedSecret,
                    ephPk = ephPk,
                    recipientX25519Pk = candidate.x25519PublicKey.toByteArray(),
                    msgId = msgIdBytes,
                )
            val plaintext =
                try {
                    crypto.xChaCha20Poly1305Decrypt(
                        key32 = derived.aeadKey,
                        nonce24 = derived.aeadNonce,
                        ciphertextAndTag = ciphertextAndTag,
                        aad = aad,
                    )
                } finally {
                    crypto.zeroize(sharedSecret)
                    derived.zeroize(crypto)
                }
            if (plaintext != null) {
                return verifyOpenedPlaintext(
                    header = header,
                    plaintext = plaintext,
                    localEd25519Pk = localIdentity.ed25519PublicKey,
                    matchedKeyId = candidate.keyId,
                    nowWallMs = nowWallMs,
                )
            }
        }
        throw ProtocolException(ProtocolError.AEAD_AUTH_FAILED)
    }

    private fun verifyOpenedPlaintext(
        header: WireHeader,
        plaintext: ByteArray,
        localEd25519Pk: Bytes,
        matchedKeyId: Bytes,
        nowWallMs: Long,
    ): OpenedEnvelope {
        val unpacked = PlaintextContainerCodec.unpack(plaintext)
        val inner = ProtoCodec.decodeInnerMessage(unpacked.protoBytes)

        requireProto(inner.protocolVersion == header.version, ProtocolError.INNER_OUTER_MISMATCH)
        requireProto(inner.msgId == header.msgId, ProtocolError.INNER_OUTER_MISMATCH)
        requireProto(inner.recipientEd25519Pk == localEd25519Pk, ProtocolError.RECIPIENT_MISMATCH)
        requireProto(inner.recipientKeyId == matchedKeyId, ProtocolError.RECIPIENT_MISMATCH)
        requireProto(inner.senderEd25519Pk.size == 32, ProtocolError.SENDER_KEY_ID_MISMATCH)
        requireProto(inner.senderX25519Pk.size == 32, ProtocolError.SENDER_KEY_ID_MISMATCH)
        requireProto(inner.senderKeyId.size == 8, ProtocolError.SENDER_KEY_ID_MISMATCH)
        val expectedSenderKeyId =
            ProtocolCrypto.deriveKeyId(crypto, inner.senderEd25519Pk.toByteArray(), inner.senderX25519Pk.toByteArray())
        requireProto(inner.senderKeyId == expectedSenderKeyId, ProtocolError.SENDER_KEY_ID_MISMATCH)
        requireProto(inner.expiresAtMs > inner.createdAtMs, ProtocolError.INVALID_TIMESTAMPS)
        requireProto(
            inner.createdAtMs <= nowWallMs + ProtocolConstants.CLOCK_SKEW_GRACE_MS,
            ProtocolError.FUTURE_MESSAGE,
        )
        requireProto(inner.expiresAtMs + ProtocolConstants.CLOCK_SKEW_GRACE_MS >= nowWallMs, ProtocolError.EXPIRED)
        requireProto(
            header.relayExpirySec == ProtocolCrypto.quantizeRelayExpirySec(inner.expiresAtMs),
            ProtocolError.RELAY_EXPIRY_MISMATCH,
        )

        val bodyCanonical = buildBodyCanonicalForVerify(header.msgType, inner)
        val payloadHash = ProtocolCrypto.computePayloadHash(crypto, header.msgType, bodyCanonical)
        val senderPublicIdentity =
            com.omnimesh.core.crypto.PublicIdentity(
                ed25519PublicKey = inner.senderEd25519Pk,
                x25519PublicKey = inner.senderX25519Pk,
                keyId = inner.senderKeyId,
            )
        val canonicalSigned =
            ProtocolCrypto.buildCanonicalSignedBytes(
                protocolVersion = inner.protocolVersion,
                msgType = header.msgType,
                msgId = inner.msgId.toByteArray(),
                senderIdentity = senderPublicIdentity,
                recipientEd25519Pk = inner.recipientEd25519Pk.toByteArray(),
                recipientKeyId = inner.recipientKeyId.toByteArray(),
                createdAtMs = inner.createdAtMs,
                expiresAtMs = inner.expiresAtMs,
                payloadHash = payloadHash,
            )
        requireProto(inner.signature.size == 64, ProtocolError.INVALID_SIGNATURE)
        val sigOk =
            crypto.ed25519VerifyDetached(
                signature64 = inner.signature.toByteArray(),
                message = canonicalSigned,
                publicKey32 = inner.senderEd25519Pk.toByteArray(),
            )
        requireProto(sigOk, ProtocolError.INVALID_SIGNATURE)

        return OpenedEnvelope(
            msgType = header.msgType,
            ttl = header.ttl,
            codecId = unpacked.codecId,
            inner = inner,
        )
    }

    private fun buildBodyCanonicalForVerify(
        msgType: Int,
        inner: InnerMessageData,
    ): ByteArray =
        when (msgType) {
            ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE -> {
                requireProto(inner.chat != null && inner.receipt == null, ProtocolError.BODY_TYPE_MISMATCH)
                val chat = requireNotNull(inner.chat)
                val textBytes = chat.text.toByteArray(Charsets.UTF_8)
                val replyBytes = chat.replyToMsgIdHex.toByteArray(Charsets.UTF_8)
                ByteBuffer
                    .allocate(4 + textBytes.size + 2 + replyBytes.size)
                    .order(ByteOrder.BIG_ENDIAN)
                    .putInt(textBytes.size)
                    .put(textBytes)
                    .putShort(replyBytes.size.toShort())
                    .put(replyBytes)
                    .array()
            }

            ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT -> {
                val receipt = inner.receipt
                requireProto(receipt != null && inner.chat == null, ProtocolError.BODY_TYPE_MISMATCH)
                val validReceipt = requireNotNull(receipt)
                requireProto(validReceipt.ackedMsgId.size == 16, ProtocolError.BODY_TYPE_MISMATCH)
                ByteBuffer
                    .allocate(24)
                    .order(ByteOrder.BIG_ENDIAN)
                    .put(validReceipt.ackedMsgId.toByteArray())
                    .putLong(validReceipt.receivedAtMs)
                    .array()
            }

            else -> throw ProtocolException(ProtocolError.UNSUPPORTED_MSG_TYPE)
        }
}
