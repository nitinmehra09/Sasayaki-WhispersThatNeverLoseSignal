#!/usr/bin/env python3
"""
OmniMesh Phase 0 Protocol Golden Vector Generator & Verifier (A0.1).

Verifies:
  1. HChaCha20 and AEAD_XChaCha20_Poly1305 against official draft-irtf-cfrg-xchacha
     Appendix A.2 and Appendix A.3.1 test vectors (matching libsodium 1.0.20).
  2. Raw LZ4 block compression and safe bounds-checked decompression.
  3. Canonical Protobuf v3 tag-ordered encoding/decoding matching docs/proto/omnimesh.proto.
  4. All OmniMesh Phase 0 golden vectors (GV-01..GV-06), including:
       - GV-01: Short direct message (uncompressed, 320B bucket, 1 frame, Nostr mailbox tag)
       - GV-02: Compressible long message (LZ4 compressed, 512B bucket, 2 frames)
       - GV-03: Recipient-signed encrypted delivery receipt (msg_type = 0x02)
       - GV-04: Relayed frame TTL decrement (7 -> 6) and mutable-field-independent dedupe digest
       - GV-05: Phase 1 static QR ContactCard URI, key_id, and 120-bit fingerprint
       - GV-06: 10 negative & forward-compatibility rejection/handling vectors (NEG-01..NEG-10)

Usage:
  python docs/vectors/verify_vectors.py            # Verify existing JSON golden vectors
  python docs/vectors/verify_vectors.py --generate # Regenerate JSON and verify immediately
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import math
import pathlib
import struct
import sys
from typing import Any

from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

# ---------------------------------------------------------------------------
# Protocol Constants (must match docs/protocol-spec.md)
# ---------------------------------------------------------------------------
PROTOCOL_VERSION = 0x01
V1_HEADER_LEN = 32
MSG_TYPE_DIRECT_MESSAGE = 0x01
MSG_TYPE_DELIVERY_RECEIPT = 0x02
MSG_TYPE_PUBLIC_SIGNED_RESERVED = 0x80

FLAG_FORWARD_COMPAT = 0x01
IMMUTABLE_FLAGS_MASK = 0x7F

DEFAULT_TTL = 7
MAX_HEADER_TTL = 15
MAX_RELAYED_TTL = 6

CODEC_NONE = 0x00
CODEC_LZ4_BLOCK = 0x01
CODEC_ZSTD_RESERVED = 0x02

PADDING_BUCKETS = (320, 512, 1024, 2048, 4096)
ENC_BLOB_OVERHEAD = 56  # 8B recipient_tag + 32B eph_pk + 16B Poly1305 tag
VALID_BLOB_LENS = tuple(b + ENC_BLOB_OVERHEAD for b in PADDING_BUCKETS)
MAX_UNCOMPRESSED_BYTES = 4091
MAX_LZ4_RATIO = 16
CANONICAL_FRAG_PAYLOAD_BYTES = 448
MAX_FRAG_TOTAL = 32
CLOCK_SKEW_GRACE_MS = 300_000
RELAY_EXPIRY_QUANTUM_SEC = 3600

DOMAIN_KEYID = b"omnimesh.v1.keyid"
DOMAIN_FINGERPRINT = b"omnimesh.v1.fingerprint"
DOMAIN_PAYLOAD = b"omnimesh.v1.payload"
DOMAIN_SIGN = b"omnimesh.v1.sign"
DOMAIN_HKDF_SALT = b"omnimesh.v1.envelope.hkdf.salt"
DOMAIN_AEAD_KEY = b"omnimesh.v1.envelope.aead.key"
DOMAIN_AEAD_NONCE = b"omnimesh.v1.envelope.aead.nonce"
DOMAIN_RCPT_TAG = b"omnimesh.v1.rcpt"
DOMAIN_AEAD_AAD = b"omnimesh.v1.aead"
DOMAIN_NOSTR_MAILBOX = b"omnimesh.v1.nostr.mailbox"

HKDF_SALT = hashlib.sha256(DOMAIN_HKDF_SALT).digest()

VECTORS_PATH = pathlib.Path(__file__).with_name("phase0-golden-vectors.json")


# ---------------------------------------------------------------------------
# 1. HChaCha20 & AEAD_XChaCha20_Poly1305 (draft-irtf-cfrg-xchacha / libsodium)
# ---------------------------------------------------------------------------
def _rotl32(v: int, c: int) -> int:
    return ((v << c) & 0xFFFFFFFF) | (v >> (32 - c))


def _quarter_round(state: list[int], a: int, b: int, c: int, d: int) -> None:
    state[a] = (state[a] + state[b]) & 0xFFFFFFFF
    state[d] = _rotl32(state[d] ^ state[a], 16)
    state[c] = (state[c] + state[d]) & 0xFFFFFFFF
    state[b] = _rotl32(state[b] ^ state[c], 12)
    state[a] = (state[a] + state[b]) & 0xFFFFFFFF
    state[d] = _rotl32(state[d] ^ state[a], 8)
    state[c] = (state[c] + state[d]) & 0xFFFFFFFF
    state[b] = _rotl32(state[b] ^ state[c], 7)


def hchacha20(key: bytes, nonce16: bytes) -> bytes:
    if len(key) != 32 or len(nonce16) != 16:
        raise ValueError("HChaCha20 requires 32-byte key and 16-byte nonce")
    state = [
        0x61707865,
        0x3320646E,
        0x79622D32,
        0x6B206574,
        *struct.unpack("<8I", key),
        *struct.unpack("<4I", nonce16),
    ]
    for _ in range(10):
        # Column rounds
        _quarter_round(state, 0, 4, 8, 12)
        _quarter_round(state, 1, 5, 9, 13)
        _quarter_round(state, 2, 6, 10, 14)
        _quarter_round(state, 3, 7, 11, 15)
        # Diagonal rounds
        _quarter_round(state, 0, 5, 10, 15)
        _quarter_round(state, 1, 6, 11, 12)
        _quarter_round(state, 2, 7, 8, 13)
        _quarter_round(state, 3, 4, 9, 14)
    return struct.pack("<8I", *(state[0:4] + state[12:16]))


def xchacha20_poly1305_encrypt(key: bytes, nonce24: bytes, plaintext: bytes, aad: bytes) -> bytes:
    if len(key) != 32 or len(nonce24) != 24:
        raise ValueError("XChaCha20-Poly1305 requires 32-byte key and 24-byte nonce")
    subkey = hchacha20(key, nonce24[:16])
    chacha_nonce = b"\x00\x00\x00\x00" + nonce24[16:24]
    return ChaCha20Poly1305(subkey).encrypt(chacha_nonce, plaintext, aad)


def xchacha20_poly1305_decrypt(key: bytes, nonce24: bytes, ciphertext: bytes, aad: bytes) -> bytes:
    if len(key) != 32 or len(nonce24) != 24:
        raise ValueError("XChaCha20-Poly1305 requires 32-byte key and 24-byte nonce")
    subkey = hchacha20(key, nonce24[:16])
    chacha_nonce = b"\x00\x00\x00\x00" + nonce24[16:24]
    return ChaCha20Poly1305(subkey).decrypt(chacha_nonce, ciphertext, aad)


def self_test_xchacha20_rfc() -> None:
    # draft-irtf-cfrg-xchacha Appendix A.2 (HChaCha20)
    h_key = bytes(range(0x00, 0x20))
    h_nonce = bytes.fromhex("000000090000004a0000000031415927")
    expected_subkey = bytes.fromhex(
        "82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc"
    )
    actual_subkey = hchacha20(h_key, h_nonce)
    assert actual_subkey == expected_subkey, (
        f"HChaCha20 RFC A.2 mismatch: {actual_subkey.hex()} != {expected_subkey.hex()}"
    )

    # draft-irtf-cfrg-xchacha Appendix A.3.1 (AEAD_XChaCha20_Poly1305)
    key = bytes.fromhex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
    nonce = bytes.fromhex("404142434445464748494a4b4c4d4e4f5051525354555657")
    aad = bytes.fromhex("50515253c0c1c2c3c4c5c6c7")
    pt = (
        b"Ladies and Gentlemen of the class of '99: "
        b"If I could offer you only one tip for the future, sunscreen would be it."
    )
    ct_and_tag = xchacha20_poly1305_encrypt(key, nonce, pt, aad)
    ct, tag = ct_and_tag[:-16], ct_and_tag[-16:]
    assert ct[:16] == bytes.fromhex("bd6d179d3e83d43b9576579493c0e939"), (
        f"XChaCha20-Poly1305 RFC A.3.1 ciphertext prefix mismatch: {ct[:16].hex()}"
    )
    assert tag == bytes.fromhex("c0875924c1c7987947deafd8780acf49"), (
        f"XChaCha20-Poly1305 RFC A.3.1 tag mismatch: {tag.hex()}"
    )
    assert xchacha20_poly1305_decrypt(key, nonce, ct_and_tag, aad) == pt


# ---------------------------------------------------------------------------
# 2. Raw LZ4 Block Compressor & Strict Bounds-Checked Safe Decompressor
# ---------------------------------------------------------------------------
def lz4_block_compress(src: bytes) -> bytes:
    """Deterministic raw LZ4 block compressor (standard LZ4 block format)."""
    n = len(src)
    if n == 0:
        return b""
    out = bytearray()
    hash_table: dict[bytes, int] = {}
    anchor = 0
    ip = 0
    # LZ4 spec: last 5 bytes are always literals; match search stops at n - 12
    mflimit = n - 12

    while ip <= mflimit:
        key4 = src[ip : ip + 4]
        ref = hash_table.get(key4)
        hash_table[key4] = ip
        if ref is not None and 1 <= (ip - ref) <= 65535 and src[ref : ref + 4] == key4:
            # Extend match (stop at n - 5 to guarantee last 5 bytes remain literals)
            match_limit = n - 5
            match_len = 4
            while ip + match_len < match_limit and src[ref + match_len] == src[ip + match_len]:
                match_len += 1

            lit_len = ip - anchor
            lit_token = min(lit_len, 15)
            ml_token = min(match_len - 4, 15)
            out.append((lit_token << 4) | ml_token)

            if lit_len >= 15:
                rem = lit_len - 15
                while rem >= 255:
                    out.append(255)
                    rem -= 255
                out.append(rem)

            out.extend(src[anchor:ip])
            out.extend(struct.pack("<H", ip - ref))

            if match_len - 4 >= 15:
                rem = (match_len - 4) - 15
                while rem >= 255:
                    out.append(255)
                    rem -= 255
                out.append(rem)

            ip += match_len
            anchor = ip
            # Index penultimate position for better compression
            if ip - 2 >= 0 and ip - 2 <= mflimit:
                hash_table[src[ip - 2 : ip + 2]] = ip - 2
        else:
            ip += 1

    # Emit final literals sequence (no match offset)
    last_lit_len = n - anchor
    out.append((min(last_lit_len, 15) << 4) | 0)
    if last_lit_len >= 15:
        rem = last_lit_len - 15
        while rem >= 255:
            out.append(255)
            rem -= 255
        out.append(rem)
    out.extend(src[anchor:n])
    return bytes(out)


def lz4_block_decompress_safe(src: bytes, expected_len: int) -> bytes:
    """Strict bounds-checked raw LZ4 block decompressor."""
    if expected_len < 0 or expected_len > MAX_UNCOMPRESSED_BYTES:
        raise ValueError("INVALID_UNCOMPRESSED_LEN")
    out = bytearray()
    ip = 0
    src_len = len(src)

    while ip < src_len:
        token = src[ip]
        ip += 1

        lit_len = token >> 4
        if lit_len == 15:
            while True:
                if ip >= src_len:
                    raise ValueError("LZ4_TRUNCATED_LIT_LEN")
                b = src[ip]
                ip += 1
                lit_len += b
                if b != 255:
                    break

        if ip + lit_len > src_len or len(out) + lit_len > expected_len:
            raise ValueError("LZ4_LIT_OUT_OF_BOUNDS")
        out.extend(src[ip : ip + lit_len])
        ip += lit_len

        if ip == src_len:
            # Final sequence MUST have zero match-length nibble
            if (token & 0x0F) != 0:
                raise ValueError("LZ4_NONZERO_FINAL_MATCH")
            break

        if ip + 2 > src_len:
            raise ValueError("LZ4_TRUNCATED_OFFSET")
        offset = struct.unpack_from("<H", src, ip)[0]
        ip += 2
        if offset == 0 or offset > len(out):
            raise ValueError("LZ4_INVALID_OFFSET")

        match_len = (token & 0x0F) + 4
        if (token & 0x0F) == 15:
            while True:
                if ip >= src_len:
                    raise ValueError("LZ4_TRUNCATED_MATCH_LEN")
                b = src[ip]
                ip += 1
                match_len += b
                if b != 255:
                    break

        if len(out) + match_len > expected_len:
            raise ValueError("LZ4_MATCH_OUT_OF_BOUNDS")
        for _ in range(match_len):
            out.append(out[-offset])

    if len(out) != expected_len:
        raise ValueError("LZ4_OUTPUT_LENGTH_MISMATCH")
    return bytes(out)


def self_test_lz4() -> None:
    sample = b"We are safe at the school. " * 25
    comp = lz4_block_compress(sample)
    assert len(comp) < len(sample), "LZ4 failed to compress repetitive text"
    assert lz4_block_decompress_safe(comp, len(sample)) == sample
    short = b"abc"
    comp_short = lz4_block_compress(short)
    assert lz4_block_decompress_safe(comp_short, len(short)) == short


# ---------------------------------------------------------------------------
# 3. Canonical Protobuf v3 Wire Codec (matching docs/proto/omnimesh.proto)
# ---------------------------------------------------------------------------
def _encode_varint(value: int) -> bytes:
    if value < 0:
        value &= (1 << 64) - 1
    out = bytearray()
    while True:
        to_write = value & 0x7F
        value >>= 7
        if value:
            out.append(to_write | 0x80)
        else:
            out.append(to_write)
            break
    return bytes(out)


def _decode_varint(buf: bytes, pos: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while True:
        if pos >= len(buf):
            raise ValueError("PROTO_TRUNCATED_VARINT")
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if not (b & 0x80):
            return result, pos
        shift += 7
        if shift >= 64:
            raise ValueError("PROTO_VARINT_OVERFLOW")


def _pb_varint(field_num: int, value: int) -> bytes:
    if value == 0:
        return b""
    return _encode_varint((field_num << 3) | 0) + _encode_varint(value)


def _pb_bytes(field_num: int, data: bytes) -> bytes:
    if len(data) == 0:
        return b""
    return _encode_varint((field_num << 3) | 2) + _encode_varint(len(data)) + data


def _pb_parse_fields(buf: bytes) -> dict[int, list[tuple[int, Any]]]:
    fields: dict[int, list[tuple[int, Any]]] = {}
    pos = 0
    while pos < len(buf):
        tag, pos = _decode_varint(buf, pos)
        field_num = tag >> 3
        wire_type = tag & 0x07
        if wire_type == 0:
            val, pos = _decode_varint(buf, pos)
        elif wire_type == 2:
            length, pos = _decode_varint(buf, pos)
            if pos + length > len(buf):
                raise ValueError("PROTO_TRUNCATED_LDELIM")
            val = buf[pos : pos + length]
            pos += length
        else:
            raise ValueError(f"PROTO_UNSUPPORTED_WIRE_TYPE:{wire_type}")
        fields.setdefault(field_num, []).append((wire_type, val))
    return fields


def encode_text_chat_body(text: str, reply_to_msg_id_hex: str = "") -> bytes:
    return _pb_bytes(1, text.encode("utf-8")) + _pb_bytes(2, reply_to_msg_id_hex.encode("utf-8"))


def decode_text_chat_body(buf: bytes) -> dict[str, str]:
    f = _pb_parse_fields(buf)
    text = f[1][-1][1].decode("utf-8") if 1 in f else ""
    reply = f[2][-1][1].decode("utf-8") if 2 in f else ""
    return {"text": text, "reply_to_msg_id_hex": reply}


def encode_delivery_receipt_body(acked_msg_id: bytes, received_at_ms: int) -> bytes:
    return _pb_bytes(1, acked_msg_id) + _pb_varint(2, received_at_ms)


def decode_delivery_receipt_body(buf: bytes) -> dict[str, Any]:
    f = _pb_parse_fields(buf)
    acked = f[1][-1][1] if 1 in f else b""
    rec_ms = f[2][-1][1] if 2 in f else 0
    return {"acked_msg_id": acked, "received_at_ms": rec_ms}


def encode_inner_message(
    *,
    protocol_version: int,
    msg_id: bytes,
    sender_ed25519_pk: bytes,
    sender_key_id: bytes,
    recipient_ed25519_pk: bytes,
    recipient_key_id: bytes,
    created_at_ms: int,
    expires_at_ms: int,
    signature: bytes,
    chat_body: bytes | None,
    receipt_body: bytes | None,
    sender_x25519_pk: bytes,
) -> bytes:
    out = bytearray()
    out.extend(_pb_varint(1, protocol_version))
    out.extend(_pb_bytes(2, msg_id))
    out.extend(_pb_bytes(3, sender_ed25519_pk))
    out.extend(_pb_bytes(4, sender_key_id))
    out.extend(_pb_bytes(5, recipient_ed25519_pk))
    out.extend(_pb_bytes(6, recipient_key_id))
    out.extend(_pb_varint(7, created_at_ms))
    out.extend(_pb_varint(8, expires_at_ms))
    out.extend(_pb_bytes(9, signature))
    if chat_body is not None:
        out.extend(_pb_bytes(10, chat_body))
    if receipt_body is not None:
        out.extend(_pb_bytes(11, receipt_body))
    out.extend(_pb_bytes(12, sender_x25519_pk))
    return bytes(out)


def decode_inner_message(buf: bytes) -> dict[str, Any]:
    f = _pb_parse_fields(buf)
    return {
        "protocol_version": f[1][-1][1] if 1 in f else 0,
        "msg_id": f[2][-1][1] if 2 in f else b"",
        "sender_ed25519_pk": f[3][-1][1] if 3 in f else b"",
        "sender_key_id": f[4][-1][1] if 4 in f else b"",
        "recipient_ed25519_pk": f[5][-1][1] if 5 in f else b"",
        "recipient_key_id": f[6][-1][1] if 6 in f else b"",
        "created_at_ms": f[7][-1][1] if 7 in f else 0,
        "expires_at_ms": f[8][-1][1] if 8 in f else 0,
        "signature": f[9][-1][1] if 9 in f else b"",
        "chat": decode_text_chat_body(f[10][-1][1]) if 10 in f else None,
        "receipt": decode_delivery_receipt_body(f[11][-1][1]) if 11 in f else None,
        "sender_x25519_pk": f[12][-1][1] if 12 in f else b"",
    }


def encode_contact_card(
    *,
    card_version: int,
    display_name: str,
    ed25519_pk: bytes,
    x25519_pk: bytes,
    key_id: bytes,
) -> bytes:
    return (
        _pb_varint(1, card_version)
        + _pb_bytes(2, display_name.encode("utf-8"))
        + _pb_bytes(3, ed25519_pk)
        + _pb_bytes(4, x25519_pk)
        + _pb_bytes(5, key_id)
    )


def decode_contact_card(buf: bytes) -> dict[str, Any]:
    f = _pb_parse_fields(buf)
    return {
        "card_version": f[1][-1][1] if 1 in f else 0,
        "display_name": f[2][-1][1].decode("utf-8") if 2 in f else "",
        "ed25519_pk": f[3][-1][1] if 3 in f else b"",
        "x25519_pk": f[4][-1][1] if 4 in f else b"",
        "key_id": f[5][-1][1] if 5 in f else b"",
    }


# ---------------------------------------------------------------------------
# 4. OmniMesh Protocol Helpers
# ---------------------------------------------------------------------------
def hmac_sha256(key32: bytes, msg: bytes) -> bytes:
    assert len(key32) == 32, "Protocol mandates 32-byte HMAC-SHA256 keys for libsodium parity"
    return hmac.new(key32, msg, hashlib.sha256).digest()


def derive_key_id(ed25519_pk: bytes, x25519_pk: bytes) -> bytes:
    return hashlib.sha256(DOMAIN_KEYID + ed25519_pk + x25519_pk).digest()[:8]


def derive_fingerprint(ed25519_pk: bytes, x25519_pk: bytes) -> str:
    raw = hashlib.sha256(DOMAIN_FINGERPRINT + ed25519_pk + x25519_pk).digest()[:15].hex().upper()
    return "-".join(raw[i : i + 5] for i in range(0, 30, 5))


def derive_nostr_mailbox_tag(recipient_x25519_pk: bytes, day_bucket: int) -> str:
    digest = hmac_sha256(recipient_x25519_pk, DOMAIN_NOSTR_MAILBOX + struct.pack(">Q", day_bucket))
    return "om1-m-" + digest[:16].hex()


def quantize_relay_expiry_sec(expires_at_ms: int) -> int:
    return ((expires_at_ms + 3_599_999) // 3_600_000) * 3600


def compute_payload_hash(msg_type: int, body_canonical_bytes: bytes) -> bytes:
    return hashlib.sha256(DOMAIN_PAYLOAD + bytes([msg_type]) + body_canonical_bytes).digest()


def build_canonical_signed_bytes(
    *,
    protocol_version: int,
    msg_type: int,
    msg_id: bytes,
    sender_ed25519_pk: bytes,
    sender_x25519_pk: bytes,
    sender_key_id: bytes,
    recipient_ed25519_pk: bytes,
    recipient_key_id: bytes,
    created_at_ms: int,
    expires_at_ms: int,
    payload_hash: bytes,
) -> bytes:
    res = (
        DOMAIN_SIGN
        + bytes([protocol_version, msg_type])
        + msg_id
        + sender_ed25519_pk
        + sender_x25519_pk
        + sender_key_id
        + recipient_ed25519_pk
        + recipient_key_id
        + struct.pack(">qq", created_at_ms, expires_at_ms)
        + payload_hash
    )
    assert len(res) == 194
    return res


def build_aead_aad(
    *,
    version: int,
    msg_type: int,
    immutable_flags: int,
    msg_id: bytes,
    relay_expiry_sec: int,
    total_encrypted_len: int,
    recipient_tag: bytes,
    eph_pk: bytes,
) -> bytes:
    aad = (
        DOMAIN_AEAD_AAD
        + bytes([version, msg_type, immutable_flags])
        + msg_id
        + struct.pack(">IH", relay_expiry_sec, total_encrypted_len)
        + recipient_tag
        + eph_pk
    )
    assert len(aad) == 81
    return aad


def compute_recipient_tag(recipient_x25519_pk: bytes, msg_id: bytes, eph_pk: bytes) -> bytes:
    return hmac_sha256(recipient_x25519_pk, DOMAIN_RCPT_TAG + msg_id + eph_pk)[:8]


def compute_dedupe_content_digest(frame: bytes) -> bytes:
    """16-byte SHA-256 prefix over all immutable frame bytes (excluding ttl and flag bit 7)."""
    version, header_len, msg_type, flags, _ttl, frag_index, frag_total, reserved = struct.unpack_from(
        ">BBBBBBBB", frame, 0
    )
    msg_id = frame[8:24]
    relay_expiry_sec, payload_len, total_encrypted_len = struct.unpack_from(">IHH", frame, 24)
    header_ext = frame[32:header_len]
    frag_payload = frame[header_len : header_len + payload_len]
    immutable_prefix = (
        bytes([version, header_len, msg_type, flags & IMMUTABLE_FLAGS_MASK, frag_index, frag_total, reserved])
        + msg_id
        + struct.pack(">IHH", relay_expiry_sec, payload_len, total_encrypted_len)
        + header_ext
        + frag_payload
    )
    return hashlib.sha256(immutable_prefix).digest()[:16]


def pack_plaintext_container(proto_bytes: bytes) -> tuple[int, bytes, bytes]:
    assert 1 <= len(proto_bytes) <= MAX_UNCOMPRESSED_BYTES
    lz4_bytes = lz4_block_compress(proto_bytes)
    if len(lz4_bytes) < len(proto_bytes):
        codec_id = CODEC_LZ4_BLOCK
        data = lz4_bytes
    else:
        codec_id = CODEC_NONE
        data = proto_bytes

    bucket = next((b for b in PADDING_BUCKETS if 5 + len(data) <= b), None)
    if bucket is None:
        raise ValueError("PAYLOAD_TOO_LARGE")

    header = struct.pack(">BHH", codec_id, len(data), len(proto_bytes))
    pad_len = bucket - 5 - len(data)
    container = header + data + (b"\x00" * pad_len)
    assert len(container) == bucket
    return codec_id, data, container


def unpack_plaintext_container(container: bytes) -> tuple[int, bytes]:
    if len(container) not in PADDING_BUCKETS:
        raise ValueError("INVALID_PADDING_BUCKET")
    codec_id, data_len, uncompressed_len = struct.unpack_from(">BHH", container, 0)
    if data_len < 1 or 5 + data_len > len(container):
        raise ValueError("INVALID_CONTAINER_LEN")
    if uncompressed_len < 1 or uncompressed_len > MAX_UNCOMPRESSED_BYTES:
        raise ValueError("INVALID_UNCOMPRESSED_LEN")
    padding = container[5 + data_len :]
    if any(b != 0 for b in padding):
        raise ValueError("NONZERO_PADDING")
    data = container[5 : 5 + data_len]
    if codec_id == CODEC_NONE:
        if data_len != uncompressed_len:
            raise ValueError("RAW_LENGTH_MISMATCH")
        return codec_id, data
    if codec_id == CODEC_LZ4_BLOCK:
        if data_len >= uncompressed_len:
            raise ValueError("LZ4_NOT_SMALLER")
        if uncompressed_len > min(MAX_UNCOMPRESSED_BYTES, data_len * MAX_LZ4_RATIO):
            raise ValueError("LZ4_RATIO_EXCEEDED")
        return codec_id, lz4_block_decompress_safe(data, uncompressed_len)
    raise ValueError("UNSUPPORTED_CODEC")


def encode_wire_frame(
    *,
    version: int,
    header_len: int,
    msg_type: int,
    flags: int,
    ttl: int,
    frag_index: int,
    frag_total: int,
    reserved: int,
    msg_id: bytes,
    relay_expiry_sec: int,
    total_encrypted_len: int,
    frag_payload: bytes,
    header_ext: bytes = b"",
) -> bytes:
    assert header_len == 32 + len(header_ext)
    hdr = struct.pack(
        ">BBBBBBBB16sIHH",
        version,
        header_len,
        msg_type,
        flags,
        ttl,
        frag_index,
        frag_total,
        reserved,
        msg_id,
        relay_expiry_sec,
        len(frag_payload),
        total_encrypted_len,
    )
    return hdr + header_ext + frag_payload


def parse_and_validate_wire_frame(frame: bytes, now_sec: int) -> dict[str, Any]:
    if len(frame) < V1_HEADER_LEN:
        raise ValueError("MALFORMED_FRAME")
    (
        version,
        header_len,
        msg_type,
        flags,
        ttl,
        frag_index,
        frag_total,
        reserved,
        msg_id,
        relay_expiry_sec,
        payload_len,
        total_encrypted_len,
    ) = struct.unpack_from(">BBBBBBBB16sIHH", frame, 0)

    if version == 0:
        raise ValueError("UNSUPPORTED_VERSION")

    if version > PROTOCOL_VERSION:
        if (
            (flags & FLAG_FORWARD_COMPAT) == FLAG_FORWARD_COMPAT
            and 32 <= header_len <= 64
            and len(frame) == header_len + payload_len
            and 1 <= payload_len <= CANONICAL_FRAG_PAYLOAD_BYTES
            and total_encrypted_len <= 4608
            and 1 <= frag_total <= MAX_FRAG_TOTAL
            and frag_index < frag_total
            and ttl <= MAX_HEADER_TTL
            and msg_type not in (0x00, MSG_TYPE_PUBLIC_SIGNED_RESERVED)
        ):
            if relay_expiry_sec + 300 < now_sec:
                raise ValueError("EXPIRED")
            return {
                "forward_compat_relay_only": True,
                "version": version,
                "header_len": header_len,
                "msg_type": msg_type,
                "flags": flags,
                "ttl": ttl,
                "frag_index": frag_index,
                "frag_total": frag_total,
                "reserved": reserved,
                "msg_id": msg_id,
                "relay_expiry_sec": relay_expiry_sec,
                "payload_len": payload_len,
                "total_encrypted_len": total_encrypted_len,
                "header_ext": frame[32:header_len],
                "frag_payload": frame[header_len:],
            }
        raise ValueError("UNSUPPORTED_VERSION")

    # Strict v1 validation
    if header_len != V1_HEADER_LEN or len(frame) != V1_HEADER_LEN + payload_len:
        raise ValueError("MALFORMED_FRAME")
    if payload_len < 1 or payload_len > CANONICAL_FRAG_PAYLOAD_BYTES:
        raise ValueError("INVALID_PAYLOAD_LEN")
    if reserved != 0 or (flags & 0xFE) != 0:
        raise ValueError("INVALID_HEADER_FLAGS")
    if msg_type not in (MSG_TYPE_DIRECT_MESSAGE, MSG_TYPE_DELIVERY_RECEIPT):
        raise ValueError("UNSUPPORTED_MSG_TYPE")
    if ttl > MAX_HEADER_TTL:
        raise ValueError("INVALID_TTL")
    if frag_total < 1 or frag_total > MAX_FRAG_TOTAL or frag_index >= frag_total:
        raise ValueError("INVALID_FRAGMENT_BOUNDS")
    if total_encrypted_len not in VALID_BLOB_LENS:
        raise ValueError("INVALID_ENCRYPTED_LEN")
    if frag_total == 1 and payload_len != total_encrypted_len:
        raise ValueError("SINGLE_FRAG_LEN_MISMATCH")
    if relay_expiry_sec + 300 < now_sec:
        raise ValueError("EXPIRED")

    return {
        "forward_compat_relay_only": False,
        "version": version,
        "header_len": header_len,
        "msg_type": msg_type,
        "flags": flags,
        "ttl": ttl,
        "frag_index": frag_index,
        "frag_total": frag_total,
        "reserved": reserved,
        "msg_id": msg_id,
        "relay_expiry_sec": relay_expiry_sec,
        "payload_len": payload_len,
        "total_encrypted_len": total_encrypted_len,
        "header_ext": b"",
        "frag_payload": frame[header_len:],
    }


def make_identity(seed_byte: int, name: str) -> dict[str, Any]:
    ed_seed = bytes([(seed_byte + i) & 0xFF for i in range(32)])
    x_seed = bytes([(seed_byte + 0x80 + i) & 0xFF for i in range(32)])
    ed_priv = ed25519.Ed25519PrivateKey.from_private_bytes(ed_seed)
    ed_pk = ed_priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
    x_priv = x25519.X25519PrivateKey.from_private_bytes(x_seed)
    x_pk = x_priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
    key_id = derive_key_id(ed_pk, x_pk)
    return {
        "name": name,
        "ed25519_sk_seed_hex": ed_seed.hex(),
        "ed25519_pk_hex": ed_pk.hex(),
        "x25519_sk_hex": x_seed.hex(),
        "x25519_pk_hex": x_pk.hex(),
        "key_id_hex": key_id.hex(),
        "fingerprint": derive_fingerprint(ed_pk, x_pk),
    }


def build_message_vector(
    *,
    vector_id: str,
    description: str,
    sender: dict[str, Any],
    recipient: dict[str, Any],
    msg_type: int,
    msg_id: bytes,
    eph_sk: bytes,
    created_at_ms: int,
    expires_at_ms: int,
    text: str | None = None,
    reply_to_msg_id_hex: str = "",
    acked_msg_id: bytes | None = None,
    received_at_ms: int | None = None,
    override_signature: bytes | None = None,
) -> dict[str, Any]:
    s_ed_sk = ed25519.Ed25519PrivateKey.from_private_bytes(bytes.fromhex(sender["ed25519_sk_seed_hex"]))
    s_ed_pk = bytes.fromhex(sender["ed25519_pk_hex"])
    s_x_pk = bytes.fromhex(sender["x25519_pk_hex"])
    s_key_id = bytes.fromhex(sender["key_id_hex"])

    r_ed_pk = bytes.fromhex(recipient["ed25519_pk_hex"])
    r_x_pk = bytes.fromhex(recipient["x25519_pk_hex"])
    r_key_id = bytes.fromhex(recipient["key_id_hex"])

    if msg_type == MSG_TYPE_DIRECT_MESSAGE:
        assert text is not None
        t_bytes = text.encode("utf-8")
        rep_bytes = reply_to_msg_id_hex.encode("utf-8")
        body_canonical = struct.pack(">I", len(t_bytes)) + t_bytes + struct.pack(">H", len(rep_bytes)) + rep_bytes
        chat_pb = encode_text_chat_body(text, reply_to_msg_id_hex)
        receipt_pb = None
    elif msg_type == MSG_TYPE_DELIVERY_RECEIPT:
        assert acked_msg_id is not None and received_at_ms is not None
        body_canonical = acked_msg_id + struct.pack(">q", received_at_ms)
        chat_pb = None
        receipt_pb = encode_delivery_receipt_body(acked_msg_id, received_at_ms)
    else:
        raise ValueError("Unsupported msg_type")

    payload_hash = compute_payload_hash(msg_type, body_canonical)
    canonical_signed = build_canonical_signed_bytes(
        protocol_version=PROTOCOL_VERSION,
        msg_type=msg_type,
        msg_id=msg_id,
        sender_ed25519_pk=s_ed_pk,
        sender_x25519_pk=s_x_pk,
        sender_key_id=s_key_id,
        recipient_ed25519_pk=r_ed_pk,
        recipient_key_id=r_key_id,
        created_at_ms=created_at_ms,
        expires_at_ms=expires_at_ms,
        payload_hash=payload_hash,
    )
    signature = override_signature if override_signature is not None else s_ed_sk.sign(canonical_signed)

    proto_bytes = encode_inner_message(
        protocol_version=PROTOCOL_VERSION,
        msg_id=msg_id,
        sender_ed25519_pk=s_ed_pk,
        sender_key_id=s_key_id,
        recipient_ed25519_pk=r_ed_pk,
        recipient_key_id=r_key_id,
        created_at_ms=created_at_ms,
        expires_at_ms=expires_at_ms,
        signature=signature,
        chat_body=chat_pb,
        receipt_body=receipt_pb,
        sender_x25519_pk=s_x_pk,
    )

    codec_id, container_data, plaintext_container = pack_plaintext_container(proto_bytes)

    eph_priv = x25519.X25519PrivateKey.from_private_bytes(eph_sk)
    eph_pk = eph_priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
    shared_secret = eph_priv.exchange(x25519.X25519PublicKey.from_public_bytes(r_x_pk))
    assert any(b != 0 for b in shared_secret)

    prk = hmac_sha256(HKDF_SALT, shared_secret)
    kdf_ctx = eph_pk + r_x_pk + msg_id
    aead_key = hmac_sha256(prk, DOMAIN_AEAD_KEY + kdf_ctx + b"\x01")
    aead_nonce = hmac_sha256(prk, DOMAIN_AEAD_NONCE + kdf_ctx + b"\x01")[:24]
    recipient_tag = compute_recipient_tag(r_x_pk, msg_id, eph_pk)

    total_encrypted_len = len(plaintext_container) + ENC_BLOB_OVERHEAD
    relay_expiry_sec = quantize_relay_expiry_sec(expires_at_ms)
    aead_aad = build_aead_aad(
        version=PROTOCOL_VERSION,
        msg_type=msg_type,
        immutable_flags=0x00,
        msg_id=msg_id,
        relay_expiry_sec=relay_expiry_sec,
        total_encrypted_len=total_encrypted_len,
        recipient_tag=recipient_tag,
        eph_pk=eph_pk,
    )
    ciphertext_and_tag = xchacha20_poly1305_encrypt(aead_key, aead_nonce, plaintext_container, aead_aad)
    encrypted_blob = recipient_tag + eph_pk + ciphertext_and_tag
    assert len(encrypted_blob) == total_encrypted_len

    # Fragment canonically
    frag_total = math.ceil(total_encrypted_len / CANONICAL_FRAG_PAYLOAD_BYTES)
    frames = []
    dedupe_digests = []
    for idx in range(frag_total):
        start = idx * CANONICAL_FRAG_PAYLOAD_BYTES
        chunk = encrypted_blob[start : start + CANONICAL_FRAG_PAYLOAD_BYTES]
        frame = encode_wire_frame(
            version=PROTOCOL_VERSION,
            header_len=V1_HEADER_LEN,
            msg_type=msg_type,
            flags=0x00,
            ttl=DEFAULT_TTL,
            frag_index=idx,
            frag_total=frag_total,
            reserved=0x00,
            msg_id=msg_id,
            relay_expiry_sec=relay_expiry_sec,
            total_encrypted_len=total_encrypted_len,
            frag_payload=chunk,
        )
        frames.append(frame.hex())
        dedupe_digests.append(compute_dedupe_content_digest(frame).hex())

    day_bucket = created_at_ms // 86_400_000
    nostr_mailbox_tag = derive_nostr_mailbox_tag(r_x_pk, day_bucket)

    return {
        "id": vector_id,
        "description": description,
        "inputs": {
            "sender": sender["name"],
            "recipient": recipient["name"],
            "msg_type": msg_type,
            "msg_id_hex": msg_id.hex(),
            "eph_sk_hex": eph_sk.hex(),
            "created_at_ms": created_at_ms,
            "expires_at_ms": expires_at_ms,
            "text": text,
            "reply_to_msg_id_hex": reply_to_msg_id_hex,
            "acked_msg_id_hex": acked_msg_id.hex() if acked_msg_id is not None else None,
            "received_at_ms": received_at_ms,
        },
        "expected": {
            "relay_expiry_sec": relay_expiry_sec,
            "payload_hash_hex": payload_hash.hex(),
            "canonical_signed_bytes_hex": canonical_signed.hex(),
            "signature_hex": signature.hex(),
            "proto_bytes_hex": proto_bytes.hex(),
            "codec_id": codec_id,
            "container_data_len": len(container_data),
            "padding_bucket_size": len(plaintext_container),
            "plaintext_container_hex": plaintext_container.hex(),
            "eph_pk_hex": eph_pk.hex(),
            "shared_secret_hex": shared_secret.hex(),
            "prk_hex": prk.hex(),
            "aead_key_hex": aead_key.hex(),
            "aead_nonce_hex": aead_nonce.hex(),
            "recipient_tag_hex": recipient_tag.hex(),
            "aead_aad_hex": aead_aad.hex(),
            "total_encrypted_len": total_encrypted_len,
            "encrypted_blob_hex": encrypted_blob.hex(),
            "frag_total": frag_total,
            "wire_frames_hex": frames,
            "dedupe_content_digests_hex": dedupe_digests,
            "nostr_day_bucket": day_bucket,
            "nostr_mailbox_tag": nostr_mailbox_tag,
        },
    }


def decrypt_and_verify_frames(
    frames_hex: list[str],
    recipient: dict[str, Any],
    now_ms: int,
) -> dict[str, Any]:
    now_sec = now_ms // 1000
    parsed = [parse_and_validate_wire_frame(bytes.fromhex(h), now_sec) for h in frames_hex]
    first = parsed[0]
    if first["forward_compat_relay_only"]:
        return {"status": "FORWARD_COMPAT_RELAY_ONLY", "ttl": first["ttl"]}

    # Verify all fragments agree on immutable message invariants
    frag_map: dict[int, bytes] = {}
    for p in parsed:
        for k in ("version", "msg_type", "frag_total", "relay_expiry_sec", "total_encrypted_len", "msg_id"):
            if p[k] != first[k]:
                raise ValueError("CONFLICTING_FRAGMENT")
        if (p["flags"] & IMMUTABLE_FLAGS_MASK) != (first["flags"] & IMMUTABLE_FLAGS_MASK):
            raise ValueError("CONFLICTING_FRAGMENT")
        idx = p["frag_index"]
        if idx in frag_map and frag_map[idx] != p["frag_payload"]:
            raise ValueError("CONFLICTING_FRAGMENT")
        frag_map[idx] = p["frag_payload"]

    if len(frag_map) != first["frag_total"]:
        raise ValueError("INCOMPLETE_FRAGMENTS")

    blob = b"".join(frag_map[i] for i in range(first["frag_total"]))
    if len(blob) != first["total_encrypted_len"]:
        raise ValueError("REASSEMBLY_LEN_MISMATCH")

    recipient_tag = blob[:8]
    eph_pk = blob[8:40]
    ciphertext_and_tag = blob[40:]
    if eph_pk == b"\x00" * 32:
        raise ValueError("INVALID_EPHEMERAL_KEY")

    r_x_pk = bytes.fromhex(recipient["x25519_pk_hex"])
    r_ed_pk = bytes.fromhex(recipient["ed25519_pk_hex"])
    r_key_id = bytes.fromhex(recipient["key_id_hex"])
    expected_tag = compute_recipient_tag(r_x_pk, first["msg_id"], eph_pk)
    if not hmac.compare_digest(recipient_tag, expected_tag):
        raise ValueError("NOT_FOR_RECIPIENT")

    r_x_priv = x25519.X25519PrivateKey.from_private_bytes(bytes.fromhex(recipient["x25519_sk_hex"]))
    shared_secret = r_x_priv.exchange(x25519.X25519PublicKey.from_public_bytes(eph_pk))
    if not any(b != 0 for b in shared_secret):
        raise ValueError("INVALID_EPHEMERAL_KEY")

    prk = hmac_sha256(HKDF_SALT, shared_secret)
    kdf_ctx = eph_pk + r_x_pk + first["msg_id"]
    aead_key = hmac_sha256(prk, DOMAIN_AEAD_KEY + kdf_ctx + b"\x01")
    aead_nonce = hmac_sha256(prk, DOMAIN_AEAD_NONCE + kdf_ctx + b"\x01")[:24]
    aead_aad = build_aead_aad(
        version=first["version"],
        msg_type=first["msg_type"],
        immutable_flags=first["flags"] & IMMUTABLE_FLAGS_MASK,
        msg_id=first["msg_id"],
        relay_expiry_sec=first["relay_expiry_sec"],
        total_encrypted_len=first["total_encrypted_len"],
        recipient_tag=recipient_tag,
        eph_pk=eph_pk,
    )

    try:
        plaintext_container = xchacha20_poly1305_decrypt(aead_key, aead_nonce, ciphertext_and_tag, aead_aad)
    except InvalidTag as exc:
        raise ValueError("AEAD_AUTH_FAILED") from exc

    codec_id, proto_bytes = unpack_plaintext_container(plaintext_container)
    inner = decode_inner_message(proto_bytes)

    # Cross-layer checks
    if inner["protocol_version"] != first["version"] or inner["msg_id"] != first["msg_id"]:
        raise ValueError("INNER_OUTER_MISMATCH")
    if inner["recipient_ed25519_pk"] != r_ed_pk or inner["recipient_key_id"] != r_key_id:
        raise ValueError("RECIPIENT_MISMATCH")
    if inner["sender_key_id"] != derive_key_id(inner["sender_ed25519_pk"], inner["sender_x25519_pk"]):
        raise ValueError("SENDER_KEY_ID_MISMATCH")
    if inner["expires_at_ms"] <= inner["created_at_ms"]:
        raise ValueError("INVALID_TIMESTAMPS")
    if inner["created_at_ms"] > now_ms + CLOCK_SKEW_GRACE_MS:
        raise ValueError("FUTURE_MESSAGE")
    if inner["expires_at_ms"] + CLOCK_SKEW_GRACE_MS < now_ms:
        raise ValueError("EXPIRED")
    if first["relay_expiry_sec"] != quantize_relay_expiry_sec(inner["expires_at_ms"]):
        raise ValueError("RELAY_EXPIRY_MISMATCH")

    if first["msg_type"] == MSG_TYPE_DIRECT_MESSAGE:
        if inner["chat"] is None or inner["receipt"] is not None:
            raise ValueError("BODY_TYPE_MISMATCH")
        t_b = inner["chat"]["text"].encode("utf-8")
        r_b = inner["chat"]["reply_to_msg_id_hex"].encode("utf-8")
        body_canonical = struct.pack(">I", len(t_b)) + t_b + struct.pack(">H", len(r_b)) + r_b
    else:
        if inner["receipt"] is None or inner["chat"] is not None:
            raise ValueError("BODY_TYPE_MISMATCH")
        body_canonical = inner["receipt"]["acked_msg_id"] + struct.pack(">q", inner["receipt"]["received_at_ms"])

    payload_hash = compute_payload_hash(first["msg_type"], body_canonical)
    canonical_signed = build_canonical_signed_bytes(
        protocol_version=inner["protocol_version"],
        msg_type=first["msg_type"],
        msg_id=inner["msg_id"],
        sender_ed25519_pk=inner["sender_ed25519_pk"],
        sender_x25519_pk=inner["sender_x25519_pk"],
        sender_key_id=inner["sender_key_id"],
        recipient_ed25519_pk=inner["recipient_ed25519_pk"],
        recipient_key_id=inner["recipient_key_id"],
        created_at_ms=inner["created_at_ms"],
        expires_at_ms=inner["expires_at_ms"],
        payload_hash=payload_hash,
    )
    try:
        ed25519.Ed25519PublicKey.from_public_bytes(inner["sender_ed25519_pk"]).verify(
            inner["signature"], canonical_signed
        )
    except InvalidSignature as exc:
        raise ValueError("INVALID_SIGNATURE") from exc

    return {"status": "OK", "codec_id": codec_id, "inner": inner, "ttl": first["ttl"]}


def generate_golden_vectors() -> dict[str, Any]:
    alice = make_identity(0x11, "alice")
    bob = make_identity(0x41, "bob")

    # Reference wall time: 2026-11-27T12:00:00.000Z
    base_ms = 1_795_694_400_000
    expiry_ms = base_ms + 86_400_000  # +24h

    # GV-01: Short uncompressed direct message (1 frame)
    gv01 = build_message_vector(
        vector_id="GV-01",
        description="Short direct chat message; LZ4 does not shrink so codec=NONE, 320B bucket, 1 frame.",
        sender=alice,
        recipient=bob,
        msg_type=MSG_TYPE_DIRECT_MESSAGE,
        msg_id=bytes.fromhex("0102030405060708090a0b0c0d0e0f10"),
        eph_sk=bytes.fromhex("a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"),
        created_at_ms=base_ms,
        expires_at_ms=expiry_ms,
        text="We are safe at the school.",
    )
    assert gv01["expected"]["codec_id"] == CODEC_NONE
    assert gv01["expected"]["frag_total"] == 1

    # GV-02: Compressible multi-fragment message (LZ4 shrinks, 2 frames)
    long_text = (
        "SHELTER STATUS UPDATE [SECTOR-04]: Power grid offline, potable water available at North Gym. "
        "Medical team on site. Repeat: SHELTER STATUS UPDATE [SECTOR-04]: Power grid offline, potable water available at North Gym. "
    ) * 5
    gv02 = build_message_vector(
        vector_id="GV-02",
        description="Compressible emergency broadcast; LZ4 shrinks payload -> codec=LZ4_BLOCK, 512B bucket, 2 frames.",
        sender=alice,
        recipient=bob,
        msg_type=MSG_TYPE_DIRECT_MESSAGE,
        msg_id=bytes.fromhex("2122232425262728292a2b2c2d2e2f30"),
        eph_sk=bytes.fromhex("c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf"),
        created_at_ms=base_ms + 60_000,
        expires_at_ms=expiry_ms + 60_000,
        text=long_text,
    )
    assert gv02["expected"]["codec_id"] == CODEC_LZ4_BLOCK
    assert gv02["expected"]["frag_total"] == 2

    # GV-03: Recipient-signed Delivery Receipt acknowledging GV-01
    gv03 = build_message_vector(
        vector_id="GV-03",
        description="Bob's recipient-signed encrypted DELIVERY_RECEIPT acknowledging GV-01.",
        sender=bob,
        recipient=alice,
        msg_type=MSG_TYPE_DELIVERY_RECEIPT,
        msg_id=bytes.fromhex("3132333435363738393a3b3c3d3e3f40"),
        eph_sk=bytes.fromhex("e0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"),
        created_at_ms=base_ms + 120_000,
        expires_at_ms=expiry_ms + 120_000,
        acked_msg_id=bytes.fromhex(gv01["inputs"]["msg_id_hex"]),
        received_at_ms=base_ms + 119_500,
    )
    assert gv03["expected"]["frag_total"] == 1

    # GV-04: Relayed frame TTL decrement (7 -> 6) with identical dedupe digest
    gv01_frame0 = bytearray(bytes.fromhex(gv01["expected"]["wire_frames_hex"][0]))
    relayed_frame0 = bytearray(gv01_frame0)
    relayed_frame0[4] = 6  # decrement ttl: 7 -> 6
    gv04 = {
        "id": "GV-04",
        "description": "GV-01 wire frame after 1 relay hop (ttl 7 -> 6); dedupe digest unchanged and AEAD still decrypts.",
        "original_frame_hex": bytes(gv01_frame0).hex(),
        "relayed_frame_hex": bytes(relayed_frame0).hex(),
        "expected_dedupe_digest_hex": compute_dedupe_content_digest(bytes(relayed_frame0)).hex(),
    }
    assert gv04["expected_dedupe_digest_hex"] == gv01["expected"]["dedupe_content_digests_hex"][0]

    # GV-05: Static QR ContactCard + URI + 120-bit Fingerprint
    card_bytes = encode_contact_card(
        card_version=1,
        display_name="Alice",
        ed25519_pk=bytes.fromhex(alice["ed25519_pk_hex"]),
        x25519_pk=bytes.fromhex(alice["x25519_pk_hex"]),
        key_id=bytes.fromhex(alice["key_id_hex"]),
    )
    card_uri = "omnimesh://c/v1/" + base64.urlsafe_b64encode(card_bytes).rstrip(b"=").decode("ascii")
    gv05 = {
        "id": "GV-05",
        "description": "Alice's Phase 1 static QR / copy-paste ContactCard Protobuf, URI, key_id, and 6x5 hex fingerprint.",
        "card_version": 1,
        "display_name": "Alice",
        "ed25519_pk_hex": alice["ed25519_pk_hex"],
        "x25519_pk_hex": alice["x25519_pk_hex"],
        "key_id_hex": alice["key_id_hex"],
        "fingerprint": alice["fingerprint"],
        "contact_card_proto_hex": card_bytes.hex(),
        "contact_card_uri": card_uri,
    }

    # GV-06: 10 Negative & Forward-Compatibility Cases
    # NEG-01: Flip 1 bit in encrypted ciphertext
    neg01_frame = bytearray(gv01_frame0)
    neg01_frame[-1] ^= 0x01

    # NEG-02: Tamper relay_expiry_sec in header (bound in AEAD AAD)
    neg02_frame = bytearray(gv01_frame0)
    struct.pack_into(">I", neg02_frame, 24, gv01["expected"]["relay_expiry_sec"] + 3600)

    # NEG-03: Tamper msg_type in header (0x01 -> 0x02, bound in AEAD AAD)
    neg03_frame = bytearray(gv01_frame0)
    neg03_frame[2] = MSG_TYPE_DELIVERY_RECEIPT

    # NEG-04: Unsupported version 0x02 without FLAG_FORWARD_COMPAT
    neg04_frame = bytearray(gv01_frame0)
    neg04_frame[0] = 0x02
    neg04_frame[3] = 0x00

    # NEG-05: Forward-compatible version 0x02 WITH FLAG_FORWARD_COMPAT and 4-byte extension header
    neg05_ext = b"\xde\xad\xbe\xef"
    neg05_payload = bytes(gv01_frame0[32:])
    neg05_frame = encode_wire_frame(
        version=0x02,
        header_len=36,
        msg_type=MSG_TYPE_DIRECT_MESSAGE,
        flags=FLAG_FORWARD_COMPAT,
        ttl=5,
        frag_index=0,
        frag_total=1,
        reserved=0x00,
        msg_id=bytes.fromhex(gv01["inputs"]["msg_id_hex"]),
        relay_expiry_sec=gv01["expected"]["relay_expiry_sec"],
        total_encrypted_len=gv01["expected"]["total_encrypted_len"],
        frag_payload=neg05_payload,
        header_ext=neg05_ext,
    )

    # NEG-06: Conflicting fragment content for same (msg_id, frag_index)
    neg06_conflict_frame = bytearray(gv01_frame0)
    neg06_conflict_frame[40] ^= 0xFF  # alter payload byte inside same (msg_id, frag_index=0)

    # NEG-07: Validly encrypted envelope containing corrupted inner Ed25519 signature
    bad_sig = bytearray(bytes.fromhex(gv01["expected"]["signature_hex"]))
    bad_sig[0] ^= 0x80
    neg07_vec = build_message_vector(
        vector_id="NEG-07-BUILD",
        description="Corrupt inner Ed25519 signature",
        sender=alice,
        recipient=bob,
        msg_type=MSG_TYPE_DIRECT_MESSAGE,
        msg_id=bytes.fromhex("7172737475767778797a7b7c7d7e7f80"),
        eph_sk=bytes.fromhex("101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f"),
        created_at_ms=base_ms,
        expires_at_ms=expiry_ms,
        text="Tampered signature test",
        override_signature=bytes(bad_sig),
    )

    # NEG-08: Expired message (evaluated at expires_at_ms + 10 minutes)
    neg08_eval_now_ms = expiry_ms + 600_000

    # NEG-09: ttl == 0 frame (deliver locally if recipient, MUST NOT relay)
    neg09_frame = bytearray(gv01_frame0)
    neg09_frame[4] = 0

    # NEG-10: Low-order all-zero X25519 ephemeral public key (0x00 * 32)
    neg10_frame = bytearray(gv01_frame0)
    neg10_frame[32 + 8 : 32 + 40] = b"\x00" * 32

    gv06 = {
        "id": "GV-06",
        "description": "Negative, tampering, expiry, TTL, and forward-compatibility test cases.",
        "cases": [
            {
                "case_id": "NEG-01",
                "description": "1-bit flip in XChaCha20-Poly1305 ciphertext/tag",
                "frame_hex": bytes(neg01_frame).hex(),
                "eval_now_ms": base_ms + 1000,
                "expected_error": "AEAD_AUTH_FAILED",
            },
            {
                "case_id": "NEG-02",
                "description": "Tampered immutable relay_expiry_sec in header",
                "frame_hex": bytes(neg02_frame).hex(),
                "eval_now_ms": base_ms + 1000,
                "expected_error": "AEAD_AUTH_FAILED",
            },
            {
                "case_id": "NEG-03",
                "description": "Tampered immutable msg_type (DIRECT_MESSAGE -> DELIVERY_RECEIPT)",
                "frame_hex": bytes(neg03_frame).hex(),
                "eval_now_ms": base_ms + 1000,
                "expected_error": "AEAD_AUTH_FAILED",
            },
            {
                "case_id": "NEG-04",
                "description": "Unknown version 0x02 without FLAG_FORWARD_COMPAT",
                "frame_hex": bytes(neg04_frame).hex(),
                "eval_now_ms": base_ms + 1000,
                "expected_error": "UNSUPPORTED_VERSION",
            },
            {
                "case_id": "NEG-05",
                "description": "Unknown version 0x02 WITH FLAG_FORWARD_COMPAT and 4-byte header extension (relay-only accept)",
                "frame_hex": neg05_frame.hex(),
                "eval_now_ms": base_ms + 1000,
                "expected_status": "FORWARD_COMPAT_RELAY_ONLY",
                "expected_relayed_ttl": 4,
            },
            {
                "case_id": "NEG-06",
                "description": "Conflicting fragment content for same (msg_id, frag_index=0)",
                "original_frame_hex": bytes(gv01_frame0).hex(),
                "conflicting_frame_hex": bytes(neg06_conflict_frame).hex(),
                "expected_original_digest_hex": compute_dedupe_content_digest(bytes(gv01_frame0)).hex(),
                "expected_conflicting_digest_hex": compute_dedupe_content_digest(bytes(neg06_conflict_frame)).hex(),
                "expected_error": "CONFLICTING_FRAGMENT",
            },
            {
                "case_id": "NEG-07",
                "description": "Valid AEAD encryption wrapping an invalid inner Ed25519 signature",
                "frame_hex": neg07_vec["expected"]["wire_frames_hex"][0],
                "eval_now_ms": base_ms + 1000,
                "expected_error": "INVALID_SIGNATURE",
            },
            {
                "case_id": "NEG-08",
                "description": "Valid GV-01 frame evaluated 10 minutes past expires_at_ms",
                "frame_hex": bytes(gv01_frame0).hex(),
                "eval_now_ms": neg08_eval_now_ms,
                "expected_error": "EXPIRED",
            },
            {
                "case_id": "NEG-09",
                "description": "Frame with ttl=0 delivers locally to recipient but MUST NOT be relayed",
                "frame_hex": bytes(neg09_frame).hex(),
                "eval_now_ms": base_ms + 1000,
                "expected_status": "DELIVER_LOCAL_ONLY_NO_RELAY",
            },
            {
                "case_id": "NEG-10",
                "description": "All-zero low-order X25519 ephemeral public key",
                "frame_hex": bytes(neg10_frame).hex(),
                "eval_now_ms": base_ms + 1000,
                "expected_error": "INVALID_EPHEMERAL_KEY",
            },
        ],
    }

    return {
        "spec_version": "0.1-phase0-draft",
        "protocol_version": PROTOCOL_VERSION,
        "hkdf_salt_hex": HKDF_SALT.hex(),
        "identities": {"alice": alice, "bob": bob},
        "vectors": {
            "GV-01": gv01,
            "GV-02": gv02,
            "GV-03": gv03,
            "GV-04": gv04,
            "GV-05": gv05,
            "GV-06": gv06,
        },
    }


def verify_vectors_file(path: pathlib.Path) -> None:
    self_test_xchacha20_rfc()
    self_test_lz4()

    doc = json.loads(path.read_text(encoding="utf-8"))
    assert doc["hkdf_salt_hex"] == HKDF_SALT.hex(), "HKDF salt mismatch"
    alice = doc["identities"]["alice"]
    bob = doc["identities"]["bob"]
    identities = {"alice": alice, "bob": bob}

    # Verify identities derive key_id and fingerprint accurately
    for ident in (alice, bob):
        ed_pk = bytes.fromhex(ident["ed25519_pk_hex"])
        x_pk = bytes.fromhex(ident["x25519_pk_hex"])
        assert derive_key_id(ed_pk, x_pk).hex() == ident["key_id_hex"]
        assert derive_fingerprint(ed_pk, x_pk) == ident["fingerprint"]

    # Verify GV-01, GV-02, GV-03 byte-for-byte encode + decode + verify
    for vid in ("GV-01", "GV-02", "GV-03"):
        vec = doc["vectors"][vid]
        inp = vec["inputs"]
        rebuilt = build_message_vector(
            vector_id=vid,
            description=vec["description"],
            sender=identities[inp["sender"]],
            recipient=identities[inp["recipient"]],
            msg_type=inp["msg_type"],
            msg_id=bytes.fromhex(inp["msg_id_hex"]),
            eph_sk=bytes.fromhex(inp["eph_sk_hex"]),
            created_at_ms=inp["created_at_ms"],
            expires_at_ms=inp["expires_at_ms"],
            text=inp["text"],
            reply_to_msg_id_hex=inp["reply_to_msg_id_hex"],
            acked_msg_id=bytes.fromhex(inp["acked_msg_id_hex"]) if inp["acked_msg_id_hex"] else None,
            received_at_ms=inp["received_at_ms"],
        )
        assert rebuilt["expected"] == vec["expected"], f"{vid} deterministic re-encode mismatch"

        # Verify decryption & full validation in reversed fragment order (tests out-of-order reassembly!)
        frames_reversed = list(reversed(vec["expected"]["wire_frames_hex"]))
        dec = decrypt_and_verify_frames(frames_reversed, identities[inp["recipient"]], inp["created_at_ms"] + 5000)
        assert dec["status"] == "OK"
        assert dec["codec_id"] == vec["expected"]["codec_id"]
        if inp["msg_type"] == MSG_TYPE_DIRECT_MESSAGE:
            assert dec["inner"]["chat"]["text"] == inp["text"]
        else:
            assert dec["inner"]["receipt"]["acked_msg_id"].hex() == inp["acked_msg_id_hex"]
            assert dec["inner"]["receipt"]["received_at_ms"] == inp["received_at_ms"]

    # Verify GV-04 (TTL decrement & dedupe digest stability)
    gv04 = doc["vectors"]["GV-04"]
    orig_d = compute_dedupe_content_digest(bytes.fromhex(gv04["original_frame_hex"])).hex()
    relayed_d = compute_dedupe_content_digest(bytes.fromhex(gv04["relayed_frame_hex"])).hex()
    assert orig_d == relayed_d == gv04["expected_dedupe_digest_hex"]
    gv01_created = doc["vectors"]["GV-01"]["inputs"]["created_at_ms"]
    dec_relayed = decrypt_and_verify_frames([gv04["relayed_frame_hex"]], bob, gv01_created + 5000)
    assert dec_relayed["status"] == "OK" and dec_relayed["ttl"] == 6

    # Verify GV-05 (ContactCard URI & round-trip decode)
    gv05 = doc["vectors"]["GV-05"]
    assert gv05["contact_card_uri"].startswith("omnimesh://c/v1/")
    b64_part = gv05["contact_card_uri"].removeprefix("omnimesh://c/v1/")
    b64_padded = b64_part + "=" * (-len(b64_part) % 4)
    card_raw = base64.urlsafe_b64decode(b64_padded)
    assert card_raw.hex() == gv05["contact_card_proto_hex"]
    card = decode_contact_card(card_raw)
    assert card["card_version"] == 1
    assert card["display_name"] == gv05["display_name"]
    assert card["ed25519_pk"].hex() == gv05["ed25519_pk_hex"]
    assert card["x25519_pk"].hex() == gv05["x25519_pk_hex"]
    assert card["key_id"].hex() == gv05["key_id_hex"]
    assert derive_key_id(card["ed25519_pk"], card["x25519_pk"]) == card["key_id"]
    assert derive_fingerprint(card["ed25519_pk"], card["x25519_pk"]) == gv05["fingerprint"]

    # Verify GV-06 (All 10 negative & forward-compat cases)
    for case in doc["vectors"]["GV-06"]["cases"]:
        cid = case["case_id"]
        if cid == "NEG-05":
            res = decrypt_and_verify_frames([case["frame_hex"]], bob, case["eval_now_ms"])
            assert res["status"] == "FORWARD_COMPAT_RELAY_ONLY"
            assert min(res["ttl"] - 1, MAX_RELAYED_TTL) == case["expected_relayed_ttl"]
        elif cid == "NEG-06":
            d1 = compute_dedupe_content_digest(bytes.fromhex(case["original_frame_hex"])).hex()
            d2 = compute_dedupe_content_digest(bytes.fromhex(case["conflicting_frame_hex"])).hex()
            assert d1 == case["expected_original_digest_hex"]
            assert d2 == case["expected_conflicting_digest_hex"]
            assert d1 != d2, "NEG-06 conflicting fragment must yield distinct dedupe digest"
        elif cid == "NEG-09":
            res = decrypt_and_verify_frames([case["frame_hex"]], bob, case["eval_now_ms"])
            assert res["status"] == "OK" and res["ttl"] == 0, "NEG-09 must deliver locally with ttl=0"
        else:
            try:
                decrypt_and_verify_frames([case["frame_hex"]], bob, case["eval_now_ms"])
            except ValueError as err:
                assert str(err) == case["expected_error"], (
                    f"{cid}: expected {case['expected_error']}, got {err}"
                )
            else:
                raise AssertionError(f"{cid}: expected failure {case['expected_error']} but succeeded")

    print("ALL CHECKS PASSED:")
    print("  - draft-irtf-cfrg-xchacha Appendix A.2 (HChaCha20) & A.3.1 (XChaCha20-Poly1305) RFC vectors")
    print("  - Raw LZ4 block compression & safe bounds-checked decompression")
    print("  - GV-01 (short message), GV-02 (LZ4 + 2-frag out-of-order reassembly), GV-03 (signed receipt)")
    print("  - GV-04 (TTL decrement + dedupe digest), GV-05 (ContactCard URI + 120-bit fingerprint)")
    print("  - GV-06 (NEG-01..NEG-10: tampering, expiry, forward-compat relay, conflict, bad sig, low-order key)")


def main() -> int:
    if "--generate" in sys.argv:
        self_test_xchacha20_rfc()
        self_test_lz4()
        vectors = generate_golden_vectors()
        VECTORS_PATH.write_text(json.dumps(vectors, indent=2) + "\n", encoding="utf-8")
        print(f"Generated {VECTORS_PATH}")
    verify_vectors_file(VECTORS_PATH)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
