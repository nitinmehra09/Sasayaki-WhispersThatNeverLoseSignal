# UI Context

## Theme

The Android UI uses Jetpack Compose Material 3. Offline mode uses the normal theme. Internet Mode selects a red color scheme at the app root. Preserve clear status in light and dark appearances and make the state recognizable through text and icons as well as color.

## Colors and Typography

Internet Mode calls for a red or red-tinted background, red app/status bars, and a red-styled Android notification. Use legible text contrast and a dark-mode variant. Person B selects Compose tokens consistent with Material 3.

## Surface and Layout Requirements

| Surface | Required behavior |
| --- | --- |
| Chat | Display messages and delivery states. Show the transport used and mark messages sent or received via internet with an internet icon. |
| Contacts | Exchange cards via static QR or copy/paste, allow fingerprint comparison, show Unverified or Verified, and warn on key changes. Put unknown senders in requests and support blocking. |
| Settings and main screen | Provide global internet control in Settings, a quick toggle on the main screen, and explicit bridge opt-in. Allow edits to the Nostr relay list. |
| Transport status | Keep a visible status banner. The brief gives BLE peer count as an example of normal-mode status. |
| Internet Mode | Change the theme app-wide and display “INTERNET MODE ON: messages may travel over the internet.” Add “BRIDGING for others” when bridge mode is active. |
| Android notification | In Internet Mode, show a persistent “Internet mode ON” notification with a one-tap “Turn off” action. The brief shows “Mesh running” as the offline counterpart. |
| Panic wipe | Triple-tap the app logo, then show a three-second “Wiping... tap to cancel” countdown. On completion, invoke the wipe operation through the service. |

## Consent and Mode Changes

- On first enable, explain that internet can extend reach across cities or countries and can expose IP address, timing, and the relay contacted. Subsequent activation is one tap. Consent is global, with no per-message prompts.
- Make changes noticeable with a short haptic response and a brief animation. Turning internet mode off stops internet sends, receives, and forwarding immediately. Queued messages remain available to local routes. Show “Waiting: internet mode is off” when no eligible local route is available for a waiting message.
- Bridge mode requires separate opt-in. Explain the IP exposure, data, and battery costs. Own-message mode sends the user's messages and receives those addressed to them.

## Delivery and Verification States

- **Queued** — stored pending a route.
- **Sent on a transport** — the app has sent the message on a specified route.
- **Delivered (confirmed)** — a signed delivery receipt was verified.
- **Sent, unconfirmed** — delivery has no verified receipt. This can happen on one-way routes.
- **Verified contact** — the contact's fingerprint has been verified.

## Later UI

Phase 2 adds file bundle import/export, animated QR scan/show with progress and resume support, and NFC tag contact exchange with static QR fallback. Phase 4 labels audio transport experimental. Phase 5 adds node pairing, signal quality, and airtime or duty-cycle warnings. Phase 6 uses an amber “PUBLIC, not encrypted” banner for the separate signed-only mode.

The UI requirements come from §§5–7 and 10 of the [project brief](../docs/OmniMesh-Project-Doc.md). See Person B's tasks in the [build plan](../docs/build-plan.md).
