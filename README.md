# Sasayaki

**Whispers that never lose signal.**

Sasayaki is an Android messenger for unreliable connections. Chats are end-to-end encrypted and can travel over Bluetooth, local Wi-Fi, or opt-in internet. Messages stay queued when a route is unavailable. Nearby phones can also transfer messages by scanning animated QR codes.

## Get started

1. Download the [Android preview](https://sasayaki.lookwhatibuilt.live/) on both phones. It requires Android 8 or later.
2. In **Contacts**, scan each other’s contact QR codes. Open a chat and send a message.
3. To transfer messages with Bluetooth, Wi-Fi, and internet off, open **Settings → Air-Gap & Hardware Transports**. Tap **Show Animated QR** on one phone and **Scan Animated QR** on the other.

## Tech stack

Kotlin and Jetpack Compose for Android, Room with SQLCipher for local storage, libsodium for encryption, and Nostr relays for internet delivery.

## Build locally

With JDK 21 and Android SDK 36 installed, run `./gradlew :app-android:assembleDebug`. On Windows, use `.\gradlew.bat :app-android:assembleDebug`.

See the [project brief](docs/OmniMesh-Project-Doc.md), [contributor instructions](AGENTS.md), [build plan](docs/build-plan.md), and [progress tracker](context/progress-tracker.md) for more detail.
