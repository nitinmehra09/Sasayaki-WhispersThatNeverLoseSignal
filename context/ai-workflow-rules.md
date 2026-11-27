# AI Workflow Rules

## Approach

Start with the [context reading order](project-overview.md), choose Person A or B in the [build plan](../docs/build-plan.md), and check the [progress tracker](progress-tracker.md). The context files use the six-file structure from the [methodology ZIP](../Six-File%2BContext%2BMethodology.zip).

The [Markdown project brief](../docs/OmniMesh-Project-Doc.md) is the source of truth. If a PDF surfaces later, reconcile it once into the brief. Keep the build plan and context aligned with accepted decisions.

## Scope Each Unit

- Work on one small feature unit with a clear outcome, dependencies, and verification appropriate to its phase.
- Separate work when it spans unrelated concerns or depends on an unresolved requirement. For example, queue behavior can be verified with virtual links before adding device-specific BLE behavior.
- Use the roadmap to limit scope. Phase 0 establishes the protocol, threat model, and CI. Phase 1 adds the core, simulator, BLE, and opt-in internet. Additional transports belong to later phases.
- Start Phase 0 together. Person B runs the real-phone BLE feasibility spike while Person A drafts the protocol and persistence contracts. In Phase 1, the core, simulator, and in-memory stores proceed in parallel with BLE and fake-service UI. Add durable storage, Keystore, and Nostr during the second half, alongside the app wiring, foreground service, and red Internet Mode UI.

## Parallel Work for Two Contributors

**Person A owns core and data.** This includes the messaging core, simulator, the storage and keystore interfaces and Android implementations, and Nostr. A verifies core behavior with virtual links and owns save-before-send, idempotent retries, and key-first wipe.

**Person B owns Android and radio.** This includes the Android app shell, permissions, connected-device foreground service, UI and red theme, BLE adapter, and physical device tests. B uses a fake `MessagingService` for the UI and raw-frame tests for BLE. B owns app wiring and coordinates with A on the Android storage and Keystore implementations.

### Handoffs

1. Pair on the protocol, crypto, and storage. Freeze the wire format with Protobuf and golden vectors, `Transport`, `MessagingService`, storage interfaces, and `KeyStore` in Phase 0. Changes require the other person's approval.
2. Use one transport conformance suite for the in-memory, BLE, and Nostr adapters. Update fixtures, fakes, and consumers when contracts change.
3. Keep pull requests small and require passing CI before merge. Cross-review security-critical work, especially crypto, key storage, wipe, and internet mode.
4. Both contributors keep the whole app buildable and runnable and hold a short weekly sync. Run the three-phone airplane-mode relay together at the Phase 1 gate.

## Handling Missing Requirements

- Use written requirements and confirmed decisions. Add missing or conflicting requirements to the tracker as `⚠ OPEN`.
- Record the relevant phase and owner for new questions. Resolve decisions needed by the current unit before implementing the affected behavior. Use the build plan's Phase 0 tasks to turn accepted starting values into exact contracts and evidence.
- Document the chosen behavior and its source in the relevant context file. Update the protocol spec or threat model when the decision affects either.

## Source and File Boundaries

- Maintain the project brief as the canonical source and keep the methodology ZIP as template material.
- Use the methodology for document structure. OmniMesh uses its own Android/Kotlin stack and build verification.

## Keeping Context in Sync

- After a meaningful change, record what changed, what was verified, and what remains open in the progress tracker.
- Update the corresponding context when feature scope, module boundaries, storage, security, UI behavior, or implementation conventions change.
- Mark only verified units complete. Keep planned work and completed work visible in the tracker.

## Before Moving to the Next Unit

1. Check the unit's outcome against its written scope.
2. Check the affected architecture invariants and security or consent behavior.
3. Run the relevant build, tests, simulation, or device scenarios as available. Record checks that could not be run.
4. Update the tracker with the evidence and the next unit.
