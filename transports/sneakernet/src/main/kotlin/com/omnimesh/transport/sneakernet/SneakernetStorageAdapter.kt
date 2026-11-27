package com.omnimesh.transport.sneakernet

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

public sealed interface SneakernetIoResult<out T> {
    public data class Success<T>(
        val value: T,
    ) : SneakernetIoResult<T>

    public data class Failure(
        val reason: String,
    ) : SneakernetIoResult<Nothing>
}

/**
 * Android Storage Access Framework (SAF) file-picker I/O adapter for Phase 2 Sneakernet `.omb`
 * encrypted bundles (local storage, USB-OTG, or SD card).
 *
 * Pre-validates `.omb` magic prefix and hard size bounds before handing opaque bundle bytes to
 * Person A's Phase 2 signed-container parser and dedupe/enqueue logic.
 */
public object SneakernetStorageAdapter {
    public const val TRANSPORT_ID: String = "sneakernet"
    public const val FILE_EXTENSION: String = ".omb"
    public const val MIME_TYPE: String = "application/octet-stream"
    public const val MAX_BUNDLE_BYTES: Int = 16 * 1024 * 1024 // 16 MiB hard import cap
    public const val DEFAULT_HARD_EXPIRY_DAYS: Int = 7

    public val OMB_MAGIC: ByteArray = byteArrayOf(0x4F, 0x4D, 0x42, 0x31) // "OMB1"

    public fun defaultExportFileName(timestampEpochSec: Long): String = "omnimesh-$timestampEpochSec$FILE_EXTENSION"

    public fun exportBundle(
        contentResolver: ContentResolver,
        destinationUri: Uri,
        bundleBytes: ByteArray,
    ): SneakernetIoResult<Int> {
        val output = contentResolver.openOutputStream(destinationUri)
        return if (output == null) {
            SneakernetIoResult.Failure("Unable to open output stream for selected file")
        } else {
            output.use { writeBundleStream(it, bundleBytes) }
        }
    }

    public fun importBundle(
        contentResolver: ContentResolver,
        sourceUri: Uri,
    ): SneakernetIoResult<ByteArray> {
        val input = contentResolver.openInputStream(sourceUri)
        return if (input == null) {
            SneakernetIoResult.Failure("Unable to open input stream for selected .omb file")
        } else {
            input.use { readAndPreValidateBundle(it) }
        }
    }

    public fun writeBundleStream(
        outputStream: OutputStream,
        bundleBytes: ByteArray,
    ): SneakernetIoResult<Int> {
        val valid = hasValidMagicAndBounds(bundleBytes)
        return if (!valid) {
            SneakernetIoResult.Failure("Invalid .omb header or bundle size outside 1..$MAX_BUNDLE_BYTES bytes")
        } else {
            runCatching {
                outputStream.write(bundleBytes)
                outputStream.flush()
                bundleBytes.size
            }.fold(
                onSuccess = { SneakernetIoResult.Success(it) },
                onFailure = { err -> SneakernetIoResult.Failure(err.message ?: "Export write failed") },
            )
        }
    }

    public fun readAndPreValidateBundle(
        inputStream: InputStream,
        maxBytes: Int = MAX_BUNDLE_BYTES,
    ): SneakernetIoResult<ByteArray> {
        val buffer = ByteArray(8_192)
        val out = ByteArrayOutputStream()
        var totalRead = 0
        var exceededLimit = false
        var read = inputStream.read(buffer)
        while (read > 0 && !exceededLimit) {
            totalRead += read
            if (totalRead > maxBytes) {
                exceededLimit = true
            } else {
                out.write(buffer, 0, read)
                read = inputStream.read(buffer)
            }
        }
        val bytes = out.toByteArray()
        return when {
            exceededLimit -> SneakernetIoResult.Failure("Bundle exceeds maximum allowed size ($maxBytes bytes)")
            !hasValidMagicAndBounds(bytes, maxBytes) ->
                SneakernetIoResult.Failure("File is not a valid OmniMesh .omb bundle")
            else -> SneakernetIoResult.Success(bytes)
        }
    }

    public fun hasValidMagicAndBounds(
        bytes: ByteArray,
        maxBytes: Int = MAX_BUNDLE_BYTES,
    ): Boolean =
        bytes.size > OMB_MAGIC.size &&
            bytes.size <= maxBytes &&
            OMB_MAGIC.indices.all { index -> bytes[index] == OMB_MAGIC[index] }
}
