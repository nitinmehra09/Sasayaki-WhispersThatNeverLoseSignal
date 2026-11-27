pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "OmniMesh"

include(":core")
include(":transports:ble-mesh")
include(":transports:internet-nostr")
include(":transports:sneakernet")
include(":transports:qr-optical")
include(":transports:nfc")
include(":transports:wifi")
include(":transports:audio-ultrasonic")
include(":transports:lora-bridge")
include(":transports:radio-audio")
include(":simulator")
include(":app-android")
