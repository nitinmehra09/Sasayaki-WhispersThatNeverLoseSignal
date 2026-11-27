package com.omnimesh.app

import android.content.Context
import com.omnimesh.app.fake.FakeMessagingService
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.service.MessagingService

/**
 * App-level service locator holding the active [MessagingService] (`B1.3` wiring).
 *
 * Uses [AndroidOmniMeshService] (wired to Person A's real `CoreMessagingService`, Room/SQLCipher,
 * `AndroidKeyStoreManager`, `NostrTransport`, and Person B's `BleMeshTransport`) once initialized
 * with an Android [Context], while preserving explicit override support for [FakeMessagingService]
 * previews and unit tests.
 */
public object OmniMeshServiceLocator {
    @Volatile
    private var initializedRealRuntime: Boolean = false

    @Volatile
    private var overriddenForTests: Boolean = false

    @Volatile
    public var service: MessagingService = FakeMessagingService(seedDemoData = true)

    public val fakeServiceOrNull: FakeMessagingService?
        get() = service as? FakeMessagingService

    public val androidServiceOrNull: AndroidOmniMeshService?
        get() = service as? AndroidOmniMeshService

    public val activeCryptoOrNull: CryptoBackend?
        get() = androidServiceOrNull?.activeCryptoOrNull

    @Synchronized
    public fun initializeRealRuntime(context: Context): MessagingService {
        if (!initializedRealRuntime && !overriddenForTests) {
            service = AndroidOmniMeshService(context.applicationContext)
            initializedRealRuntime = true
        }
        return service
    }

    public fun applySatelliteSlowLink(isSlowLink: Boolean) {
        androidServiceOrNull?.applySatelliteSlowLink(isSlowLink)
    }

    @Synchronized
    public fun setServiceForTests(testService: MessagingService) {
        service = testService
        overriddenForTests = true
        initializedRealRuntime = false
    }

    @Synchronized
    public fun resetToFakeForTests(seedDemoData: Boolean = true) {
        service = FakeMessagingService(seedDemoData = seedDemoData)
        overriddenForTests = false
        initializedRealRuntime = false
    }
}
