# OmniMesh Security Policy & Vulnerability Disclosure

> **Pre-Audit Disclaimer:** OmniMesh is **experimental and unaudited**. Do **not** rely on OmniMesh for high-risk or life-safety operational security until an independent third-party cryptographic and protocol security audit has been completed and published (Phase 8 release gate).

## Scope of Security Model (v1)

See [docs/threat-model.md](docs/threat-model.md) and [docs/protocol-spec.md](docs/protocol-spec.md) for full details:
- **In scope:** End-to-end confidentiality and authenticity (Ed25519 + ephemeral X25519 + HKDF-SHA256 + XChaCha20-Poly1305), sender-identity hiding inside ciphertext, parser/reassembly/LZ4 memory safety, opaque relay bounds, Room/SQLCipher + Android Keystore wrapping, key-first Panic Wipe, opt-in Internet Mode isolation (`InternetMode.OFF` zero-I/O invariant), and Phase 6 public-mode rejection of encrypted frames.
- **Out of scope for v1:** Global passive traffic analysis, rooted/compromised devices, and unlocked physical device seizure prior to Panic Wipe.

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for suspected security vulnerabilities.

1. Use GitHub's **Private Vulnerability Reporting** ("Security" tab → "Report a vulnerability") on this repository, or contact the maintainers privately.
2. Include:
   - Affected module/component (`:core`, `:transports:internet-nostr`, `:transports:ble-mesh`, `:app-android`).
   - Exact reproduction steps, malformed wire frame hex (if applicable), or proof-of-concept test case.
   - Expected vs. actual security invariant outcome.
3. Maintainers aim to acknowledge reports within **72 hours**, verify severity, coordinate a fix with regression/golden-vector tests, and credit reporters (if desired) upon coordinated disclosure.

## Security-Critical Review Policy

Changes to cryptography, wire parsing, fragmentation/reassembly, key storage/wrapping, Panic Wipe, Internet Mode consent/shutdown, or Phase 6 public-mode boundaries require cross-review by both contributors and passing CI (including golden-vector verification and property/fuzz tests).
