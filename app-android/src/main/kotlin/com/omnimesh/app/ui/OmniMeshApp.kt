package com.omnimesh.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.PeopleOutline
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omnimesh.app.R
import com.omnimesh.app.fake.FakeMessagingService
import com.omnimesh.app.spike.BleSpikeScreen
import com.omnimesh.app.ui.components.BridgeOptInDisclosureDialog
import com.omnimesh.app.ui.components.InternetFirstUseDisclosureDialog
import com.omnimesh.app.ui.components.OmniMeshTopBar
import com.omnimesh.app.ui.components.OnboardingDialog
import com.omnimesh.app.ui.components.PanicWipeCountdownDialog
import com.omnimesh.app.ui.components.TransportStatusBanner
import com.omnimesh.app.ui.components.WipedStateScreen
import com.omnimesh.app.ui.screens.ChatListScreen
import com.omnimesh.app.ui.screens.ChatThreadScreen
import com.omnimesh.app.ui.screens.ContactsScreen
import com.omnimesh.app.ui.screens.SettingsScreen
import com.omnimesh.app.ui.screens.TransportsHubScreen
import com.omnimesh.app.ui.theme.OmniMeshTheme
import com.omnimesh.core.service.ContactRecord
import com.omnimesh.core.service.ConversationSummary
import com.omnimesh.core.service.DisclosureType
import com.omnimesh.core.service.IdentitySummary
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MeshStatus
import com.omnimesh.core.service.MessagingService
import com.omnimesh.core.service.ServiceError
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.VerificationStatus
import com.omnimesh.core.service.WipeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

private enum class MainTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    CHATS("Chats", Icons.Rounded.ChatBubble, Icons.Rounded.ChatBubbleOutline),
    CONTACTS("Contacts", Icons.Rounded.People, Icons.Rounded.PeopleOutline),
    SETTINGS("Settings", Icons.Rounded.Tune, Icons.Rounded.Tune),
}

private data class OmniMeshUiSnapshot(
    val localIdentity: IdentitySummary?,
    val conversations: List<ConversationSummary>,
    val contacts: List<ContactRecord>,
    val messageRequests: List<ContactRecord>,
    val meshStatus: MeshStatus,
    val internetConsent: InternetConsentState,
    val wipeState: WipeState,
)

@Composable
public fun OmniMeshApp(
    service: MessagingService,
    fakeService: FakeMessagingService? = service as? FakeMessagingService,
    missingMeshPermissions: Boolean = false,
    onRequestMeshPermissions: () -> Unit = {},
    externalAlerts: Flow<String> = emptyFlow(),
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val snackbarHostState = remember { SnackbarHostState() }
    val snapshot = collectServiceSnapshot(service)

    var selectedTab by rememberSaveable { mutableStateOf(MainTab.CHATS) }
    var activeChatId by rememberSaveable { mutableStateOf<String?>(null) }
    var showOfflineTools by rememberSaveable { mutableStateOf(false) }
    var showBleSpike by rememberSaveable { mutableStateOf(false) }
    var showWipeCountdown by rememberSaveable { mutableStateOf(false) }
    var showOnboarding by rememberSaveable { mutableStateOf(false) }
    var pendingInternetRequest by remember { mutableStateOf<Pair<InternetMode, Long?>?>(null) }
    var activeDisclosure by remember { mutableStateOf<DisclosureType?>(null) }
    var previousInternetActive by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(service) { service.start() }
    LaunchedEffect(externalAlerts) {
        externalAlerts.collect { message -> snackbarHostState.showSnackbar(message) }
    }
    LaunchedEffect(snapshot.internetConsent.isInternetActive) {
        val prev = previousInternetActive
        if (prev != null && prev != snapshot.internetConsent.isInternetActive) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
        previousInternetActive = snapshot.internetConsent.isInternetActive
    }

    val requestModeChange: (InternetMode, Long?, Boolean, Boolean) -> Unit = { mode, autoOffMs, ackFirst, ackBridge ->
        scope.launch {
            val result = service.setInternetMode(mode, ackFirst, ackBridge, autoOffMs)
            if (result is ServiceResult.Failure) {
                if (result.error is ServiceError.DisclosureRequired) {
                    pendingInternetRequest = mode to autoOffMs
                    activeDisclosure = (result.error as ServiceError.DisclosureRequired).disclosureType
                } else {
                    snackbarHostState.showSnackbar(formatServiceError(result.error))
                }
            }
        }
    }

    OmniMeshTheme(isInternetMode = snapshot.internetConsent.isInternetActive) {
        when {
            showBleSpike -> BleSpikeScreen(onBack = { showBleSpike = false })
            snapshot.wipeState == WipeState.Completed ->
                WipedStateScreen(onStartFresh = { scope.launch { service.start() } })
            else ->
                OmniMeshMainScaffold(
                    service = service,
                    fakeService = fakeService,
                    snapshot = snapshot,
                    selectedTab = selectedTab,
                    activeChatId = activeChatId,
                    showOfflineTools = showOfflineTools,
                    missingMeshPermissions = missingMeshPermissions,
                    snackbarHostState = snackbarHostState,
                    scope = scope,
                    onSelectTab = { selectedTab = it },
                    onOpenChat = { activeChatId = it },
                    onSetOfflineTools = { showOfflineTools = it },
                    onRequestMeshPermissions = onRequestMeshPermissions,
                    onRequestModeChange = { mode, duration -> requestModeChange(mode, duration, false, false) },
                    onTriggerWipe = { showWipeCountdown = true },
                    onOpenBleSpike = { showBleSpike = true },
                    onOpenOnboarding = { showOnboarding = true },
                )
        }
        if (showOnboarding) {
            OnboardingDialog(onDismiss = { showOnboarding = false })
        }
        OmniMeshModalDialogs(
            showWipeCountdown = showWipeCountdown,
            activeDisclosure = activeDisclosure,
            pendingInternetRequest = pendingInternetRequest,
            onCancelWipe = { showWipeCountdown = false },
            onConfirmWipe = {
                showWipeCountdown = false
                activeChatId = null
                showOfflineTools = false
                scope.launch { service.requestPanicWipe() }
            },
            onAcceptFirstUse = { mode, duration ->
                activeDisclosure = null
                requestModeChange(mode, duration, true, false)
            },
            onAcceptBridge = { mode, duration ->
                activeDisclosure = null
                requestModeChange(mode, duration, true, true)
            },
            onDismissDisclosure = {
                activeDisclosure = null
                pendingInternetRequest = null
            },
        )
    }
}

@Composable
private fun collectServiceSnapshot(service: MessagingService): OmniMeshUiSnapshot {
    val localIdentity by service.localIdentity.collectAsStateWithLifecycle()
    val conversations by service.conversations.collectAsStateWithLifecycle()
    val contacts by service.contacts.collectAsStateWithLifecycle()
    val messageRequests by service.messageRequests.collectAsStateWithLifecycle()
    val meshStatus by service.meshStatus.collectAsStateWithLifecycle()
    val internetConsent by service.internetConsent.collectAsStateWithLifecycle()
    val wipeState by service.wipeState.collectAsStateWithLifecycle()
    return OmniMeshUiSnapshot(
        localIdentity = localIdentity,
        conversations = conversations,
        contacts = contacts,
        messageRequests = messageRequests,
        meshStatus = meshStatus,
        internetConsent = internetConsent,
        wipeState = wipeState,
    )
}

@Suppress("LongParameterList")
@Composable
private fun OmniMeshMainScaffold(
    service: MessagingService,
    fakeService: FakeMessagingService?,
    snapshot: OmniMeshUiSnapshot,
    selectedTab: MainTab,
    activeChatId: String?,
    showOfflineTools: Boolean,
    missingMeshPermissions: Boolean,
    snackbarHostState: SnackbarHostState,
    scope: CoroutineScope,
    onSelectTab: (MainTab) -> Unit,
    onOpenChat: (String?) -> Unit,
    onSetOfflineTools: (Boolean) -> Unit,
    onRequestMeshPermissions: () -> Unit,
    onRequestModeChange: (InternetMode, Long?) -> Unit,
    onTriggerWipe: () -> Unit,
    onOpenBleSpike: () -> Unit,
    onOpenOnboarding: () -> Unit,
) {
    val openContact = activeChatId?.let { id -> snapshot.contacts.firstOrNull { it.id.value == id } }
    var showClearChatDialog by remember { mutableStateOf(false) }
    val inSubScreen = openContact != null || showOfflineTools

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                ScaffoldTopBar(
                    isInternetMode = snapshot.internetConsent.isInternetActive,
                    openContact = openContact,
                    showOfflineTools = showOfflineTools,
                    onBack = {
                        if (openContact != null) onOpenChat(null) else onSetOfflineTools(false)
                    },
                    onRequestClearChat = { showClearChatDialog = true },
                    onTripleTapLogo = onTriggerWipe,
                )
                TransportStatusBanner(
                    consent = snapshot.internetConsent,
                    meshStatus = snapshot.meshStatus,
                    missingMeshPermissions = missingMeshPermissions,
                    onRequestMeshPermissions = onRequestMeshPermissions,
                    onQuickToggleInternet = { onRequestModeChange(InternetMode.OWN_MESSAGES, null) },
                    onDisableInternet = { scope.launch { service.disableInternetImmediately() } },
                )
            }
        },
        bottomBar = {
            if (!inSubScreen) {
                Column {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp,
                    ) {
                        MainTab.entries.forEach { tab ->
                            val isSelected = selectedTab == tab
                            NavigationBarItem(
                                selected = isSelected,
                                onClick = { onSelectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (isSelected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = null,
                                    )
                                },
                                label = { Text(tab.label) },
                                colors =
                                    NavigationBarItemDefaults.colors(
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    ),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when {
                openContact != null ->
                    ActiveChatRoute(
                        service = service,
                        fakeService = fakeService,
                        contact = openContact,
                        blePeerCount = snapshot.meshStatus.blePeerCount,
                        snackbarHostState = snackbarHostState,
                        scope = scope,
                    )
                showOfflineTools ->
                    TransportsHubScreen(
                        consent = snapshot.internetConsent,
                        onOpenOnboarding = onOpenOnboarding,
                    )
                else ->
                    TabContentRoute(
                        service = service,
                        fakeService = fakeService,
                        snapshot = snapshot,
                        selectedTab = selectedTab,
                        snackbarHostState = snackbarHostState,
                        scope = scope,
                        onSelectTab = onSelectTab,
                        onOpenChat = onOpenChat,
                        onOpenOfflineTools = { onSetOfflineTools(true) },
                        onRequestModeChange = onRequestModeChange,
                        onOpenBleSpike = onOpenBleSpike,
                    )
            }
        }
    }
    if (showClearChatDialog && openContact != null) {
        ClearChatConfirmDialog(
            displayName = openContact.displayName,
            onDismiss = { showClearChatDialog = false },
            onConfirm = {
                showClearChatDialog = false
                scope.launch {
                    service.clearConversation(openContact.id)
                    snackbarHostState.showSnackbar("Chat history cleared")
                }
            },
        )
    }
}

@Composable
private fun ScaffoldTopBar(
    isInternetMode: Boolean,
    openContact: ContactRecord?,
    showOfflineTools: Boolean,
    onBack: () -> Unit,
    onRequestClearChat: () -> Unit,
    onTripleTapLogo: () -> Unit,
) {
    val title =
        when {
            openContact != null -> openContact.displayName
            showOfflineTools -> "Offline & Radio Tools"
            else -> stringResource(R.string.app_name)
        }
    val subtitle =
        when {
            showOfflineTools -> null
            openContact == null -> stringResource(R.string.app_tagline)
            openContact.verificationStatus == VerificationStatus.VERIFIED -> "Verified contact"
            else -> "End-to-end encrypted"
        }
    OmniMeshTopBar(
        isInternetMode = isInternetMode,
        title = title,
        subtitle = subtitle,
        navigationAction =
            if (openContact != null || showOfflineTools) {
                {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            } else {
                null
            },
        trailingAction =
            openContact?.let {
                {
                    IconButton(onClick = onRequestClearChat) {
                        Icon(Icons.Outlined.DeleteSweep, contentDescription = "Clear chat history")
                    }
                }
            },
        onTripleTapLogo = onTripleTapLogo,
    )
}

@Composable
private fun ClearChatConfirmDialog(
    displayName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear chat history?") },
        text = { Text("Delete all local messages with $displayName? Your contact and identity stay saved.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Clear") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ActiveChatRoute(
    service: MessagingService,
    fakeService: FakeMessagingService?,
    contact: ContactRecord,
    blePeerCount: Int,
    snackbarHostState: SnackbarHostState,
    scope: CoroutineScope,
) {
    val messages by service.observeMessages(contact.id).collectAsStateWithLifecycle(initialValue = emptyList())
    ChatThreadScreen(
        contact = contact,
        messages = messages,
        isFakeService = fakeService != null,
        blePeerCount = blePeerCount,
        onSendMessage = { body ->
            scope.launch { showErrorIfFailed(service.sendMessage(contact.id, body), snackbarHostState) }
        },
        onRetryMessage = { id -> scope.launch { service.retryMessage(id) } },
        onSimulateState = { id, state -> scope.launch { fakeService?.simulateAdvanceDeliveryState(id, state) } },
        onSimulateBlePeers = { count -> scope.launch { fakeService?.simulateBlePeerCount(count) } },
        onAcknowledgeKeyChange = { accept -> scope.launch { service.acknowledgeKeyChange(contact.id, accept) } },
    )
}

@Suppress("LongParameterList")
@Composable
private fun TabContentRoute(
    service: MessagingService,
    fakeService: FakeMessagingService?,
    snapshot: OmniMeshUiSnapshot,
    selectedTab: MainTab,
    snackbarHostState: SnackbarHostState,
    scope: CoroutineScope,
    onSelectTab: (MainTab) -> Unit,
    onOpenChat: (String?) -> Unit,
    onOpenOfflineTools: () -> Unit,
    onRequestModeChange: (InternetMode, Long?) -> Unit,
    onOpenBleSpike: () -> Unit,
) {
    when (selectedTab) {
        MainTab.CHATS ->
            ChatListScreen(
                conversations = snapshot.conversations,
                requestCount = snapshot.messageRequests.size,
                onOpenConversation = { id ->
                    onOpenChat(id.value)
                    scope.launch { service.markConversationRead(id) }
                },
                onOpenContacts = { onSelectTab(MainTab.CONTACTS) },
            )
        MainTab.CONTACTS ->
            ContactsScreen(
                localIdentity = snapshot.localIdentity,
                contacts = snapshot.contacts,
                messageRequests = snapshot.messageRequests,
                isFakeService = fakeService != null,
                onUpdateDisplayName = { name ->
                    scope.launch {
                        val res = service.setDisplayName(name)
                        if (res is ServiceResult.Success) {
                            snackbarHostState.showSnackbar("Display name saved")
                        } else {
                            showErrorIfFailed(res, snackbarHostState)
                        }
                    }
                },
                onImportContactCard = { uri ->
                    scope.launch {
                        val res = service.importContactCard(uri)
                        if (res is ServiceResult.Success) {
                            snackbarHostState.showSnackbar("Contact added: ${res.value.displayName}")
                        } else {
                            showErrorIfFailed(res, snackbarHostState)
                        }
                    }
                },
                onOpenChat = { id ->
                    onOpenChat(id.value)
                    scope.launch { service.markConversationRead(id) }
                },
                onVerifyContact = { id, fp ->
                    scope.launch { showErrorIfFailed(service.markContactVerified(id, fp), snackbarHostState) }
                },
                onAcceptRequest = { id -> scope.launch { service.acceptMessageRequest(id) } },
                onBlockContact = { id -> scope.launch { service.blockContact(id) } },
                onUnblockContact = { id -> scope.launch { service.unblockContact(id) } },
                onSimulateRequest = {
                    scope.launch {
                        fakeService?.simulateIncomingRequest("Nearby Relay User", "Hello from offline BLE neighbor!")
                    }
                },
                onSimulateKeyChange = { id -> scope.launch { fakeService?.simulateContactKeyChange(id) } },
            )
        MainTab.SETTINGS ->
            SettingsScreen(
                consent = snapshot.internetConsent,
                onSelectInternetMode = onRequestModeChange,
                onUpdateRelays = { relays ->
                    scope.launch { showErrorIfFailed(service.updateNostrRelays(relays), snackbarHostState) }
                },
                onClearAllChatHistory = {
                    scope.launch {
                        service.clearAllChatHistory()
                        snackbarHostState.showSnackbar("All chat history cleared")
                    }
                },
                onOpenOfflineTools = onOpenOfflineTools,
                onOpenBleSpike = onOpenBleSpike,
            )
    }
}

@Composable
private fun OmniMeshModalDialogs(
    showWipeCountdown: Boolean,
    activeDisclosure: DisclosureType?,
    pendingInternetRequest: Pair<InternetMode, Long?>?,
    onCancelWipe: () -> Unit,
    onConfirmWipe: () -> Unit,
    onAcceptFirstUse: (InternetMode, Long?) -> Unit,
    onAcceptBridge: (InternetMode, Long?) -> Unit,
    onDismissDisclosure: () -> Unit,
) {
    if (showWipeCountdown) {
        PanicWipeCountdownDialog(onCancel = onCancelWipe, onCountdownFinished = onConfirmWipe)
    }
    when (activeDisclosure) {
        DisclosureType.INTERNET_FIRST_USE ->
            InternetFirstUseDisclosureDialog(
                onAccept = { pendingInternetRequest?.let { (mode, dur) -> onAcceptFirstUse(mode, dur) } },
                onDismiss = onDismissDisclosure,
            )
        DisclosureType.BRIDGE_OPT_IN ->
            BridgeOptInDisclosureDialog(
                onAccept = { pendingInternetRequest?.let { (mode, dur) -> onAcceptBridge(mode, dur) } },
                onDismiss = onDismissDisclosure,
            )
        null -> Unit
    }
}

private suspend fun showErrorIfFailed(
    result: ServiceResult<*>,
    snackbarHostState: SnackbarHostState,
) {
    if (result is ServiceResult.Failure) {
        snackbarHostState.showSnackbar(formatServiceError(result.error))
    }
}

private fun formatServiceError(error: ServiceError): String =
    when (error) {
        is ServiceError.InvalidInput -> error.reason
        is ServiceError.ContactNotFound -> "Contact not found"
        is ServiceError.ContactBlocked -> "Contact is blocked"
        is ServiceError.FingerprintMismatch -> "Fingerprint does not match"
        is ServiceError.MessageNotFound -> "Message not found"
        is ServiceError.MessageTooLarge -> "Message too large (${error.actualBytes}/${error.maxBytes} bytes)"
        is ServiceError.DisclosureRequired -> "Disclosure required"
        is ServiceError.InvalidRelayUrl -> "Invalid relay URL: ${error.relayUrl}"
        ServiceError.ServiceWiped -> "Device wiped — start fresh"
        is ServiceError.StorageFailure -> error.reason
        is ServiceError.Unexpected -> error.reason
    }
