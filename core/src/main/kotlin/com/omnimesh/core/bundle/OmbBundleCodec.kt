package com.omnimesh.core.bundle

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.store.Bytes
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

public data class OmbBundle(
    val version: Int,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val exporterEd25519Pk: Bytes,
    val frames: List<Bytes>,
)

/**
 * Phase 2 Signed `.omb` Sneakernet Bundle Container (`docs/OmniMesh-Project-Doc.md` §10 Phase 2).
 *
 * Wraps already-encrypted OmniMesh wire frames with a signed binary header & index,
 * enforcing a 7-day hard retention cap, structural validation, and frame deduplication on import.
 */
public object OmbBundleCodec {
    private val MAGIC = byteArrayOf('O'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
    private val SIGN_DOMAIN = "omnimesh.v1.omb.bundle".toByteArray(Charsets.US_ASCII)
    public const val VERSION: Int = 1
    public const val MAX_ENTRIES: Int = 1_000
    public const val MAX_BUNDLE_BYTES: Int = 2 * 1024 * 1024 // 2 MB Phase 2 cap
    public const val MAX_RETENTION_MS: Long = ProtocolConstants.SNEAKERNET_MAX_RETENTION_SEC * 1000L

    public suspend fun exportSignedBundle(
        crypto: CryptoBackend,
        keyStore: KeyStore,
        encryptedWireFrames: List<Bytes>,
        createdAtMs: Long,
        retentionMs: Long = MAX_RETENTION_MS,
    ): ByteArray {
        require(encryptedWireFrames.isNotEmpty() && encryptedWireFrames.size <= MAX_ENTRIES) {
            "Bundle frame count must be 1..$MAX_ENTRIES"
        }
        val clampedRetention = retentionMs.coerceIn(60_000L, MAX_RETENTION_MS)
        val expiresAtMs = createdAtMs + clampedRetention
        val exporter = keyStore.getOrCreateIdentity()

        val bodyOut = ByteArrayOutputStream()
        val headerBuf = ByteBuffer.allocate(4 + 1 + 8 + 8 + 32 + 4).order(ByteOrder.BIG_ENDIAN)
        headerBuf.put(MAGIC)
        headerBuf.put(VERSION.toByte())
        headerBuf.putLong(createdAtMs)
        headerBuf.putLong(expiresAtMs)
        headerBuf.put(exporter.ed25519PublicKey.toByteArray())
        headerBuf.putInt(encryptedWireFrames.size)
        bodyOut.write(headerBuf.array())

        // Index + frames
        for (frame in encryptedWireFrames) {
            val raw = frame.toByteArray()
            require(raw.size in ProtocolConstants.V1_HEADER_LEN..ProtocolConstants.MAX_V1_FRAME_BYTES) {
                "Invalid frame size in bundle: ${raw.size}"
            }
            val lenBuf =
                ByteBuffer
                    .allocate(2)
                    .order(ByteOrder.BIG_ENDIAN)
                    .putShort(raw.size.toShort())
                    .array()
            bodyOut.write(lenBuf)
            bodyOut.write(raw)
        }

        val unsignedBytes = bodyOut.toByteArray()
        require(unsignedBytes.size + 64 <= MAX_BUNDLE_BYTES) { "Bundle exceeds $MAX_BUNDLE_BYTES bytes" }
        val signInput = SIGN_DOMAIN + crypto.sha256(unsignedBytes)
        val sig = keyStore.signCanonicalBytes(Bytes.copyOf(signInput)).toByteArray()
        return unsignedBytes + sig
    }

    /**
     * Validates `.omb` magic, bounds, Ed25519 signature, expiry, and each embedded wire frame header,
     * deduplicating identical frames before returning them for router ingestion.
     */
    public fun importAndValidateBundle(
        crypto: CryptoBackend,
        rawBundle: ByteArray,
        nowWallMs: Long,
    ): OmbBundle {
        require(rawBundle.size in (57 + 64)..MAX_BUNDLE_BYTES) { "Invalid .omb size: ${rawBundle.size}" }
        val unsignedLen = rawBundle.size - 64
        val unsignedBytes = rawBundle.copyOfRange(0, unsignedLen)
        val signature = rawBundle.copyOfRange(unsignedLen, rawBundle.size)

        val buf = ByteBuffer.wrap(unsignedBytes).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4).also { buf.get(it) }
        require(magic.contentEquals(MAGIC)) { "Invalid .omb magic header" }
        val version = buf.get().toInt() and 0xFF
        require(version == VERSION) { "Unsupported .omb version: $version" }
        val createdAtMs = buf.getLong()
        val expiresAtMs = buf.getLong()
        val exporterPk = ByteArray(32).also { buf.get(it) }
        val entryCount = buf.getInt()

        require(entryCount in 1..MAX_ENTRIES) { "Invalid .omb entry count: $entryCount" }
        require(expiresAtMs > createdAtMs && expiresAtMs - createdAtMs <= MAX_RETENTION_MS) {
            "Invalid .omb retention window"
        }
        require(expiresAtMs + ProtocolConstants.CLOCK_SKEW_GRACE_MS >= nowWallMs) { "Bundle expired" }

        val signInput = SIGN_DOMAIN + crypto.sha256(unsignedBytes)
        require(crypto.ed25519VerifyDetached(signature, signInput, exporterPk)) {
            "Invalid .omb Ed25519 signature"
        }

        val seenDigests = LinkedHashSet<Bytes>()
        val frames = mutableListOf<Bytes>()
        repeat(entryCount) {
            require(buf.remaining() >= 2) { "Truncated .omb frame length" }
            val len = buf.getShort().toInt() and 0xFFFF
            require(
                len in ProtocolConstants.V1_HEADER_LEN..ProtocolConstants.MAX_V1_FRAME_BYTES && buf.remaining() >= len,
            ) {
                "Invalid .omb frame entry length: $len"
            }
            val frameRaw = ByteArray(len).also { buf.get(it) }
            // Validate frame header structure (allow up to 7-day sneakernet window)
            WireFrameCodec.parseAndValidate(frameRaw, nowWallMs / 1000L)
            val digest = WireFrameCodec.computeDedupeContentDigest(crypto, frameRaw)
            if (seenDigests.add(digest)) {
                frames.add(Bytes.copyOf(frameRaw))
            }
        }
        require(buf.remaining() == 0) { "Trailing bytes in .omb container" }

        return OmbBundle(
            version = version,
            createdAtMs = createdAtMs,
            expiresAtMs = expiresAtMs,
            exporterEd25519Pk = Bytes.copyOf(exporterPk),
            frames = frames,
        )
    }
}
