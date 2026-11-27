# OmniMesh Contributor Instructions

## Before Build Work

Read the [project brief](docs/OmniMesh-Project-Doc.md), the [build plan](docs/build-plan.md), and the six context files in the order listed in the [project overview](context/project-overview.md). Use the [progress tracker](context/progress-tracker.md) to determine the active phase. Check the current branch and working tree before editing.

## Role Prompts

- **“I am A, start building”** selects Person A. Work only on ready `A` tasks in the active phase. A owns the messaging core, simulator, Android storage and keystore integration, and Nostr.
- **“I am B, start building”** selects Person B. Work only on ready `B` tasks in the active phase. B owns the Android UI, lifecycle, permissions, foreground service, BLE, app wiring, and real-phone testing.
- Task IDs starting with `AB` represent joint work. Prepare the selected person's contribution when it is ready. Completion requires the recorded input, approvals, or test evidence from both contributors specified in the plan.

Start with the lowest-numbered unfinished task for the selected role whose dependencies are satisfied. Continue with other ready tasks for that role when one is blocked. Record the blocker or handoff in the tracker. Start the next phase after the preceding phase's exit checks pass and the tracker records it as active.

Keep changes on the selected contributor's branch. Respect task ownership even when both contributors work in `app-android/`. Shared contract changes require the other contributor's approval. The contributor handles any push or merge unless they explicitly ask Codex to do it.

## Verification

Run the checks required by the task. Update the build checklist and progress tracker with verified outcomes and the next handoff. Keep pending CI runs, device tests, and approvals visible in the tracker.
