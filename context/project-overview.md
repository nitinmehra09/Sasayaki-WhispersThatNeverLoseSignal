# OmniMesh Project Overview

[Start the two-person build plan](../docs/build-plan.md) after reading this context. The [Markdown project brief](../docs/OmniMesh-Project-Doc.md) is the source of truth.

Read these files in order before planning a build unit.

1. [Project overview](project-overview.md)
2. [Architecture](architecture.md)
3. [UI context](ui-context.md)
4. [Code standards](code-standards.md)
5. [AI workflow rules](ai-workflow-rules.md)
6. [Progress tracker](progress-tracker.md)

## Overview

OmniMesh is an Android-first messenger for situations where connectivity is intermittent or unavailable. It stores messages and forwards them over enabled routes as those routes become available. Nearby phones can relay a message across a Bluetooth LE mesh. An optional internet path extends reach through relays when users opt in. The same core handles message protection and delivery across transports.

## Goals

- Keep messaging usable during outages by prioritizing eventual delivery and persisting queued messages across app restarts.
- Let people use the offline mesh with on-device identities and without registering an account, providing a phone number or email, or depending on a central server.
- Protect content and authenticate messages independently of the transport. Explain internet metadata exposure before the first opt-in.
- Ship a working BLE-and-internet MVP before adding extra channels. Keep each transport behind the same interface.

## Core User Flow

1. The app generates the user's identity on the device. The user adds a contact via static QR or copy/paste, can verify the contact by fingerprint, and composes a message.
2. The core signs the inner message, compresses if smaller, pads, encrypts, fragments as needed, and durably queues it before attempting a send.
3. The router forwards over enabled routes. Nearby devices can relay a message subject to its expiry, hop limit, and deduplication.
4. The recipient reassembles, decrypts, and verifies the message. An encrypted, signed receipt can return over an enabled route. The sender sees confirmed delivery after verifying it.

## Scope

### Phase 0 — Foundations

Write the protocol and threat model together. Person B runs a BLE feasibility spike on two or three real phones while Person A drafts protocol and storage contracts. The phase gate is joint approval of the five contracts, documented spike results, and a successful empty-project build in CI.

### Phase 1 — MVP

- Android chat, contacts, transport status, and panic wipe.
- On-device identity, a versioned envelope, vetted cryptography, an encrypted persistent queue, and bounded relay behavior.
- BLE discovery and multi-hop relay using controlled flooding.
- Nostr as the first optional internet transport, global consent with separate bridge opt-in, and an app-wide Internet Mode alert.
- A simulator with virtual nodes, fake links, and packet loss.

Voice and video calls, large transfers over slow links, and anonymity guarantees against a global observer are outside v1 scope.

### Later phases

| Phase | Scope |
| --- | --- |
| 2 | Signed bundles of already-encrypted envelopes, animated QR transfer, and NFC tag contact exchange with static QR fallback |
| 3 | Local Wi-Fi, resumable larger transfers, cost-based and smarter DTN routing, and iOS development |
| 4 | Experimental short-payload audio transport |
| 5 | LoRa bridge using external hardware |
| 6 | Radio audio, starting with receive-only |
| 7 | Satellite-backed internet and research into dedicated access |
| 8 | Security review, battery and accessibility work, field testing, documentation, and release |

## MVP Success Criteria

- Two devices exchange a message over BLE without internet. A third device can relay between two peers that are out of range of one another.
- A queued message survives an app restart and delivers when a route appears.
- A message arriving over both BLE and internet appears once.
- The airplane-mode demo shows the relay on three real phones across Android versions, with queue persistence verified separately.

The roadmap also tracks delivery rate, delay, battery drain, reliable transports, and known critical vulnerabilities at release. Phase 0 turns the starting values into testable protocol and verification requirements.

The scope and success criteria come from §§1–4 and 10–14 of the [project brief](../docs/OmniMesh-Project-Doc.md). See the [progress tracker](progress-tracker.md) for decisions and phase status.
