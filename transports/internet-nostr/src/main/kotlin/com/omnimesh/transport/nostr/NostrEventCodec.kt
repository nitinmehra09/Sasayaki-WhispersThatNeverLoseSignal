package com.omnimesh.transport.nostr

import com.omnimesh.core.store.Bytes
import fr.acinq.secp256k1.Secp256k1
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Phase 7 Satellite / Throttled Internet Slow-Link Profile (`docs/OmniMesh-Project-Doc.md` §10 Phase 7).
 */
public data class NostrLinkProfile(
    val name: String,
    val maxFrameBytes: Int,
    val connectTimeoutMs: Long,
    val publishTimeoutMs: Long,
    val allowBridging: Boolean,
    val allowLargeTransfers: Boolean,
) {
    public companion object {
        public val STANDARD: NostrLinkProfile =
            NostrLinkProfile(
                name = "standard",
                maxFrameBytes = 480,
                connectTimeoutMs = 10_000L,
                publishTimeoutMs = 5_000L,
                allowBridging = true,
                allowLargeTransfers = true,
            )

        /**
         * Minimum valid encrypted v1 wire frame size (`32 B` header + `320 B` smallest padding bucket +
         * `56 B` ephemeral X25519 + AEAD overhead = `408 B`). Allows short encrypted chat messages and
         * signed delivery receipts over Satellite Slow-Link while blocking multi-fragment `480 B` frames.
         */
        public const val SATELLITE_SLOW_LINK_MAX_FRAME_BYTES: Int = 408

        /**
         * Satellite-backed / constrained NTN profile: allows single-fragment short messages & receipts
         * (`408 B` wire frame), longer timeouts, bridging disabled, and large file transfers disabled.
         * Still honors global InternetMode opt-in.
         */
        public val SATELLITE_SLOW_LINK: NostrLinkProfile =
            NostrLinkProfile(
                name = "satellite-slow-link",
                maxFrameBytes = SATELLITE_SLOW_LINK_MAX_FRAME_BYTES,
                connectTimeoutMs = 30_000L,
                publishTimeoutMs = 20_000L,
                allowBridging = false,
                allowLargeTransfers = false,
            )
    }
}

public data class SignedNostrEvent(
    val id: String,
    val pubkey: String,
    val createdAt: Long,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String,
    val sig: String,
) {
    public fun toJsonObject(): JsonObject =
        buildJsonObject {
            put("id", id)
            put("pubkey", pubkey)
            put("created_at", createdAt)
            put("kind", kind)
            put(
                "tags",
                buildJsonArray {
                    for (tag in tags) {
                        add(buildJsonArray { tag.forEach { add(JsonPrimitive(it)) } })
                    }
                },
            )
            put("content", content)
            put("sig", sig)
        }
}

/**
 * NIP-01 + NIP-40 event codec with fresh throwaway secp256k1 BIP-340 Schnorr signing per event (`A1.4`).
 */
public class NostrEventCodec(
    secpProvider: () -> Secp256k1 = { Secp256k1.get() },
    private val random: SecureRandom = SecureRandom(),
) {
    private val secp256k1: Secp256k1 by lazy(secpProvider)

    public fun wrapAndSignFrame(
        wireFrame: ByteArray,
        routingTagValue: String,
        relayExpirySec: Long,
        nowWallSec: Long,
        enableJitter: Boolean = true,
    ): SignedNostrEvent {
        // Generate fresh throwaway secp256k1 keypair completely independent of OmniMesh identity
        val throwawaySk = ByteArray(32)
        val auxRand = ByteArray(32)
        try {
            do {
                random.nextBytes(throwawaySk)
            } while (!secp256k1.secKeyVerify(throwawaySk))
            random.nextBytes(auxRand)

            val pubCompressed = secp256k1.pubKeyCompress(secp256k1.pubkeyCreate(throwawaySk))
            val xOnlyPub = pubCompressed.copyOfRange(1, 33)
            val pubHex = Bytes.copyOf(xOnlyPub).toHexLower()

            val jitterSec = if (enableJitter) random.nextInt(MAX_CREATED_AT_JITTER_SEC + 1).toLong() else 0L
            val createdAt = maxOf(0L, nowWallSec - jitterSec)
            val tags =
                listOf(
                    listOf("t", routingTagValue),
                    listOf("expiration", relayExpirySec.toString()),
                )
            val content = Base64.getUrlEncoder().withoutPadding().encodeToString(wireFrame)

            val idBytes = computeEventId(pubHex, createdAt, OMNIMESH_NOSTR_KIND, tags, content)
            val idHex = Bytes.copyOf(idBytes).toHexLower()
            val sigBytes = secp256k1.signSchnorr(idBytes, throwawaySk, auxRand)
            val sigHex = Bytes.copyOf(sigBytes).toHexLower()

            return SignedNostrEvent(
                id = idHex,
                pubkey = pubHex,
                createdAt = createdAt,
                kind = OMNIMESH_NOSTR_KIND,
                tags = tags,
                content = content,
                sig = sigHex,
            )
        } finally {
            throwawaySk.fill(0)
            auxRand.fill(0)
        }
    }

    public fun verifyAndExtractFrame(
        eventJson: JsonObject,
        maxFrameBytes: Int,
    ): ByteArray? {
        val parsed = parseSignedEvent(eventJson)
        val raw =
            if (parsed != null && verifySignedEvent(parsed)) {
                runCatching { Base64.getUrlDecoder().decode(parsed.content) }.getOrNull()
            } else {
                null
            }
        return raw?.takeIf { it.isNotEmpty() && it.size <= maxFrameBytes }
    }

    private fun parseSignedEvent(eventJson: JsonObject): SignedNostrEvent? =
        runCatching {
            val kind = eventJson.getValue("kind").jsonPrimitive.intOrNull
            require(kind == OMNIMESH_NOSTR_KIND)
            SignedNostrEvent(
                id = eventJson.getValue("id").jsonPrimitive.content,
                pubkey = eventJson.getValue("pubkey").jsonPrimitive.content,
                createdAt = requireNotNull(eventJson.getValue("created_at").jsonPrimitive.longOrNull),
                kind = OMNIMESH_NOSTR_KIND,
                tags =
                    eventJson.getValue("tags").jsonArray.map { arr ->
                        arr.jsonArray.map { it.jsonPrimitive.content }
                    },
                content = eventJson.getValue("content").jsonPrimitive.content,
                sig = eventJson.getValue("sig").jsonPrimitive.content,
            )
        }.getOrNull()

    private fun verifySignedEvent(event: SignedNostrEvent): Boolean {
        val expectedId = computeEventId(event.pubkey, event.createdAt, event.kind, event.tags, event.content)
        val idMatches = Bytes.copyOf(expectedId).toHexLower() == event.id
        val pubBytes = runCatching { Bytes.fromHex(event.pubkey).toByteArray() }.getOrNull()
        val sigBytes = runCatching { Bytes.fromHex(event.sig).toByteArray() }.getOrNull()
        return idMatches &&
            pubBytes != null &&
            sigBytes != null &&
            pubBytes.size == 32 &&
            sigBytes.size == 64 &&
            secp256k1.verifySchnorr(sigBytes, expectedId, pubBytes)
    }

    public fun encodeEventPublishMessage(event: SignedNostrEvent): String =
        buildJsonArray {
            add(JsonPrimitive("EVENT"))
            add(event.toJsonObject())
        }.toString()

    public fun encodeReqMessage(
        subscriptionId: String,
        routingTags: Set<String>,
        sinceEpochSec: Long,
        limit: Int = 200,
    ): String =
        buildJsonArray {
            add(JsonPrimitive("REQ"))
            add(JsonPrimitive(subscriptionId))
            add(
                buildJsonObject {
                    put("kinds", buildJsonArray { add(JsonPrimitive(OMNIMESH_NOSTR_KIND)) })
                    put("#t", buildJsonArray { routingTags.sorted().forEach { add(JsonPrimitive(it)) } })
                    put("since", sinceEpochSec)
                    put("limit", limit)
                },
            )
        }.toString()

    public fun encodeCloseMessage(subscriptionId: String): String =
        buildJsonArray {
            add(JsonPrimitive("CLOSE"))
            add(JsonPrimitive(subscriptionId))
        }.toString()

    public fun parseRelayMessage(text: String): JsonArray? =
        runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull()

    private fun computeEventId(
        pubkeyHex: String,
        createdAt: Long,
        kind: Int,
        tags: List<List<String>>,
        content: String,
    ): ByteArray {
        val canonical =
            buildJsonArray {
                add(JsonPrimitive(0))
                add(JsonPrimitive(pubkeyHex))
                add(JsonPrimitive(createdAt))
                add(JsonPrimitive(kind))
                add(
                    buildJsonArray {
                        for (tag in tags) {
                            add(buildJsonArray { tag.forEach { add(JsonPrimitive(it)) } })
                        }
                    },
                )
                add(JsonPrimitive(content))
            }.toString()
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    }

    public companion object {
        public const val OMNIMESH_NOSTR_KIND: Int = 4949
        public const val BRIDGE_ROUTING_TAG: String = "om1-bridge"
        private const val MAX_CREATED_AT_JITTER_SEC = 300
    }
}
