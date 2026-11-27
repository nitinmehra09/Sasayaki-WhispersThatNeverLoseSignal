package com.omnimesh.app

import com.omnimesh.app.fake.FakeMessagingService
import com.omnimesh.core.service.MessagingService

/**
 * Simple app-level service locator holding the active [MessagingService].
 * Uses [FakeMessagingService] for pre-freeze `B1.1`/`B1.4` UI development and switches
 * cleanly to Person A's real core service during `B1.3` wiring.
 */
public object OmniMeshServiceLocator {
    @Volatile
    public var service: MessagingService = FakeMessagingService(seedDemoData = true)

    public val fakeServiceOrNull: FakeMessagingService?
        get() = service as? FakeMessagingService
}
