package com.omnimesh.core.rotation

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactStore
import com.omnimesh.core.store.ContactTrustState
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Phase 8 Contact Key Rotation Statement (`docs/OmniMesh-Project-Doc.md` §10 Phase 8).
 *
 * Dual-signed by BOTH the retiring Ed25519 private key (proving continuity from the verified identity)
 * and the new Ed25519 private key (proving possession of the target identity).
 * Verified contacts accept a valid transition automatically without losing VERIFIED status.
 */
public data class KeyRotationStatement(
    val version: Int = 1,
    val oldEd25519Pk: Bytes,
    val oldKeyId: Bytes,
    val newEd25519Pk: Bytes,
    val newX25519Pk: Bytes,
    val newKeyId: Bytes,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val oldKeySignature: Bytes,
    val newKeySignature: Bytes,
)

public sealed interface KeyRotationResult {
    public data class AutoAcceptedVerified(
        val newKeyId: Bytes,
    ) : KeyRotationResult

    public data class RequiresUserConfirmation(
        val newKeyId: Bytes,
    ) : KeyRotationResult

    public data class Rejected(
        val reason: String,
    ) : KeyRotationResult
}

public object KeyRotationManager {
    private val DOMAIN_OLD = "omnimesh.v1.keyrot.old".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_NEW = "omnimesh.v1.keyrot.new".toByteArray(Charsets.US_ASCII)

    public fun createSignedStatement(
        crypto: CryptoBackend,
        oldEd25519Seed: ByteArray,
        oldKeyId: Bytes,
        newEd25519Seed: ByteArray,
        newX25519Pk: Bytes,
        issuedAtMs: Long,
        expiresAtMs: Long,
    ): KeyRotationStatement {
        val oldEdPk = Bytes.copyOf(crypto.ed25519PublicFromSeed(oldEd25519Seed))
        val newEdPk = Bytes.copyOf(crypto.ed25519PublicFromSeed(newEd25519Seed))
        val newKeyId = ProtocolCrypto.deriveKeyId(crypto, newEdPk.toByteArray(), newX25519Pk.toByteArray())
        val body = canonicalBody(1, oldEdPk, oldKeyId, newEdPk, newX25519Pk, newKeyId, issuedAtMs, expiresAtMs)
        val oldSig = Bytes.copyOf(crypto.ed25519SignDetached(DOMAIN_OLD + body, oldEd25519Seed))
        val newSig = Bytes.copyOf(crypto.ed25519SignDetached(DOMAIN_NEW + body, newEd25519Seed))
        return KeyRotationStatement(
            version = 1,
            oldEd25519Pk = oldEdPk,
            oldKeyId = oldKeyId,
            newEd25519Pk = newEdPk,
            newX25519Pk = newX25519Pk,
            newKeyId = newKeyId,
            issuedAtMs = issuedAtMs,
            expiresAtMs = expiresAtMs,
            oldKeySignature = oldSig,
            newKeySignature = newSig,
        )
    }

    public fun verifyStatement(
        crypto: CryptoBackend,
        stmt: KeyRotationStatement,
        nowWallMs: Long,
    ): Boolean {
        val structureOk = isStructurallyValid(stmt, nowWallMs)
        return structureOk && verifyKeyIdAndSignatures(crypto, stmt)
    }

    private fun isStructurallyValid(
        stmt: KeyRotationStatement,
        nowWallMs: Long,
    ): Boolean {
        val sizesOk =
            stmt.oldEd25519Pk.size == 32 &&
                stmt.newEd25519Pk.size == 32 &&
                stmt.newX25519Pk.size == 32 &&
                stmt.oldKeyId.size == 8 &&
                stmt.newKeyId.size == 8 &&
                stmt.oldKeySignature.size == 64 &&
                stmt.newKeySignature.size == 64
        val timesOk = stmt.expiresAtMs > stmt.issuedAtMs && nowWallMs <= stmt.expiresAtMs
        return stmt.version == 1 && sizesOk && timesOk && !ProtocolCrypto.isAllZero(stmt.newX25519Pk.toByteArray())
    }

    private fun verifyKeyIdAndSignatures(
        crypto: CryptoBackend,
        stmt: KeyRotationStatement,
    ): Boolean {
        val expectedNewKeyId =
            ProtocolCrypto.deriveKeyId(crypto, stmt.newEd25519Pk.toByteArray(), stmt.newX25519Pk.toByteArray())
        val body =
            canonicalBody(
                stmt.version,
                stmt.oldEd25519Pk,
                stmt.oldKeyId,
                stmt.newEd25519Pk,
                stmt.newX25519Pk,
                stmt.newKeyId,
                stmt.issuedAtMs,
                stmt.expiresAtMs,
            )
        val oldOk =
            crypto.ed25519VerifyDetached(
                stmt.oldKeySignature.toByteArray(),
                DOMAIN_OLD + body,
                stmt.oldEd25519Pk.toByteArray(),
            )
        val newOk =
            crypto.ed25519VerifyDetached(
                stmt.newKeySignature.toByteArray(),
                DOMAIN_NEW + body,
                stmt.newEd25519Pk.toByteArray(),
            )
        return stmt.newKeyId == expectedNewKeyId && oldOk && newOk
    }

    /**
     * Applies a verified key rotation to [contactStore]:
     * - If contact is `VERIFIED` and matches `oldKeyId`: automatically updates contact keys and preserves `VERIFIED`.
     * - If contact is `UNVERIFIED`: updates keys with `KEY_CHANGED` requiring user confirmation.
     * - If contact is `BLOCKED` or unknown or signature invalid: rejects transition.
     */
    public suspend fun applyRotation(
        crypto: CryptoBackend,
        contactStore: ContactStore,
        stmt: KeyRotationStatement,
        nowWallMs: Long,
    ): KeyRotationResult {
        val existing =
            if (verifyStatement(
                    crypto,
                    stmt,
                    nowWallMs,
                )
            ) {
                contactStore.getByEd25519Pk(stmt.oldEd25519Pk)
            } else {
                null
            }
        return when {
            !verifyStatement(crypto, stmt, nowWallMs) ->
                KeyRotationResult.Rejected("Invalid or expired key rotation signature")

            existing == null -> KeyRotationResult.Rejected("Unknown contact")
            existing.trustState == ContactTrustState.BLOCKED -> KeyRotationResult.Rejected("Contact is blocked")
            existing.keyId != stmt.oldKeyId -> KeyRotationResult.Rejected("Old key_id does not match stored contact")
            else -> commitVerifiedRotation(crypto, contactStore, existing, stmt, nowWallMs)
        }
    }

    private suspend fun commitVerifiedRotation(
        crypto: CryptoBackend,
        contactStore: ContactStore,
        existing: com.omnimesh.core.store.StoredContact,
        stmt: KeyRotationStatement,
        nowWallMs: Long,
    ): KeyRotationResult {
        val newFp =
            ProtocolCrypto.deriveFingerprint(
                crypto,
                stmt.newEd25519Pk.toByteArray(),
                stmt.newX25519Pk.toByteArray(),
            )
        val isVerified = existing.trustState == ContactTrustState.VERIFIED
        contactStore.upsertContact(
            existing.copy(
                ed25519Pk = stmt.newEd25519Pk,
                x25519Pk = stmt.newX25519Pk,
                previousKeyId = existing.keyId,
                keyId = stmt.newKeyId,
                fingerprint = newFp,
                trustState = if (isVerified) ContactTrustState.VERIFIED else ContactTrustState.KEY_CHANGED,
                verifiedAtMs = if (isVerified) nowWallMs else null,
            ),
        )
        return if (isVerified) {
            KeyRotationResult.AutoAcceptedVerified(stmt.newKeyId)
        } else {
            KeyRotationResult.RequiresUserConfirmation(stmt.newKeyId)
        }
    }

    private fun canonicalBody(
        version: Int,
        oldEdPk: Bytes,
        oldKeyId: Bytes,
        newEdPk: Bytes,
        newXPk: Bytes,
        newKeyId: Bytes,
        issuedAtMs: Long,
        expiresAtMs: Long,
    ): ByteArray =
        ByteBuffer
            .allocate(1 + 32 + 8 + 32 + 32 + 8 + 8 + 8)
            .order(ByteOrder.BIG_ENDIAN)
            .put(version.toByte())
            .put(oldEdPk.toByteArray())
            .put(oldKeyId.toByteArray())
            .put(newEdPk.toByteArray())
            .put(newXPk.toByteArray())
            .put(newKeyId.toByteArray())
            .putLong(issuedAtMs)
            .putLong(expiresAtMs)
            .array()
}
