package com.omnimesh.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.omnimesh.core.service.ChatMessage
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.ContactRecord
import com.omnimesh.core.service.ConversationSummary
import com.omnimesh.core.service.DeliveryState
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.service.MessageId
import com.omnimesh.core.service.MessagingServiceContractRules
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.service.VerificationStatus

@Composable
public fun ContactAvatar(
    displayName: String,
    size: Dp = 44.dp,
) {
    val colors = MaterialTheme.colorScheme
    val initials =
        displayName
            .trim()
            .split(" ")
            .filter { it.isNotBlank() }
            .take(2)
            .joinToString("") { it.take(1).uppercase() }
            .ifEmpty { "?" }
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(colors.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initials,
            color = colors.onPrimaryContainer,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
public fun ChatListScreen(
    conversations: List<ConversationSummary>,
    requestCount: Int,
    onOpenConversation: (ContactId) -> Unit,
    onOpenContacts: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (requestCount > 0) {
            item {
                Surface(
                    onClick = onOpenContacts,
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Rounded.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = "$requestCount new message request(s) — tap to review",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
        if (conversations.isEmpty()) {
            item { EmptyChatsHero(onOpenContacts = onOpenContacts) }
        }
        items(conversations, key = { it.contact.id.value }) { summary ->
            ConversationRowCard(
                summary = summary,
                onClick = { onOpenConversation(summary.contact.id) },
                modifier = Modifier.animateItem(),
            )
        }
    }
}

@Composable
private fun EmptyChatsHero(onOpenContacts: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(56.dp)
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(26.dp),
                )
            }
            Text("Start a private chat", style = MaterialTheme.typography.headlineLarge)
            Text(
                text = "Add a contact by QR code, then send an encrypted message over an available connection.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onOpenContacts,
                shape = MaterialTheme.shapes.medium,
            ) { Text("Add a contact") }
        }
    }
}

@Composable
private fun ConversationRowCard(
    summary: ConversationSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ContactAvatar(displayName = summary.contact.displayName, size = 46.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = summary.contact.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (summary.contact.verificationStatus == VerificationStatus.VERIFIED) {
                        Icon(
                            imageVector = Icons.Rounded.Verified,
                            contentDescription = "Verified",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Text(
                    text = summary.lastMessagePreview ?: "Tap to send an encrypted message",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ConversationBadges(unread = summary.unreadCount, pending = summary.pendingOutboundCount)
        }
    }
}

@Composable
private fun ConversationBadges(
    unread: Int,
    pending: Int,
) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (unread > 0) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Text(
                    text = unread.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
        if (pending > 0) {
            Text(
                text = "$pending sending",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
public fun ChatThreadScreen(
    contact: ContactRecord,
    messages: List<ChatMessage>,
    isFakeService: Boolean,
    blePeerCount: Int,
    onSendMessage: (String) -> Unit,
    onRetryMessage: (MessageId) -> Unit,
    onSimulateState: (MessageId, DeliveryState) -> Unit,
    onSimulateBlePeers: (Int) -> Unit,
    onAcknowledgeKeyChange: (Boolean) -> Unit,
) {
    var draft by rememberSaveable(contact.id.value) { mutableStateOf("") }
    var showFakeTools by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val draftBytes = draft.encodeToByteArray().size
    val overLimit = draftBytes > MessagingServiceContractRules.MAX_CHAT_TEXT_BYTES

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (contact.verificationStatus == VerificationStatus.KEY_CHANGED) {
            KeyChangeWarningBanner(
                displayName = contact.displayName,
                onAcceptNewKey = { onAcknowledgeKeyChange(true) },
                onBlock = { onAcknowledgeKeyChange(false) },
            )
        }
        if (isFakeService) {
            FakeServiceToggleHeader(
                showFakeTools = showFakeTools,
                onToggle = { showFakeTools = !showFakeTools },
                latestOutbound = messages.lastOrNull { it.direction == MessageDirection.OUTBOUND },
                blePeerCount = blePeerCount,
                onSimulateState = onSimulateState,
                onSimulateBlePeers = onSimulateBlePeers,
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (messages.isEmpty()) {
                item { EncryptedEmptyNotice(displayName = contact.displayName) }
            }
            items(messages, key = { it.id.value }) { msg ->
                MessageBubbleRow(message = msg, onRetry = { onRetryMessage(msg.id) }, modifier = Modifier.animateItem())
            }
        }

        ChatComposerBar(
            draft = draft,
            overLimit = overLimit,
            onDraftChange = { draft = it },
            onSend = {
                val trimmed = draft.trim()
                if (trimmed.isNotEmpty() && !overLimit) {
                    onSendMessage(trimmed)
                    draft = ""
                }
            },
        )
    }
}

@Composable
private fun EncryptedEmptyNotice(displayName: String) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "Chats with $displayName are encrypted. Messages wait on your phone for an available route.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChatComposerBar(
    draft: String,
    overLimit: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Write a message") },
                    shape = MaterialTheme.shapes.large,
                    isError = overLimit,
                    maxLines = 4,
                    colors =
                        OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = MaterialTheme.colorScheme.background,
                            focusedContainerColor = MaterialTheme.colorScheme.background,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        ),
                )
                FilledIconButton(
                    onClick = onSend,
                    enabled = draft.isNotBlank() && !overLimit,
                    modifier = Modifier.size(50.dp),
                    shape = MaterialTheme.shapes.medium,
                    colors =
                        IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send message")
                }
            }
        }
    }
}

@Composable
private fun MessageBubbleRow(
    message: ChatMessage,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isOutbound = message.direction == MessageDirection.OUTBOUND
    val bubbleShape =
        if (isOutbound) {
            RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 4.dp)
        } else {
            RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 4.dp, bottomEnd = 18.dp)
        }
    val containerColor =
        if (isOutbound) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    val contentColor =
        if (isOutbound) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val border = if (isOutbound) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    val canRetry =
        isOutbound &&
            (
                message.deliveryState is DeliveryState.Queued ||
                    message.deliveryState is DeliveryState.WaitingInternetOff ||
                    message.deliveryState is DeliveryState.SentUnconfirmed
            )

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = if (isOutbound) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            shape = bubbleShape,
            color = containerColor,
            contentColor = contentColor,
            border = border,
            modifier = Modifier.widthIn(min = 96.dp, max = 304.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(text = message.body, style = MaterialTheme.typography.bodyLarge)
                Spacer(modifier = Modifier.height(4.dp))
                MessageMetaFooter(
                    message = message,
                    isOutbound = isOutbound,
                    canRetry = canRetry,
                    contentColor = contentColor,
                    onRetry = onRetry,
                )
            }
        }
    }
}

@Composable
private fun MessageMetaFooter(
    message: ChatMessage,
    isOutbound: Boolean,
    canRetry: Boolean,
    contentColor: Color,
    onRetry: () -> Unit,
) {
    val subtleColor = contentColor.copy(alpha = 0.68f)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (message.hasInternetTransport) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = Color(0xFFB91C1C),
                contentColor = Color.White,
            ) {
                Text(
                    text = "NET",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }
        if (isOutbound) {
            DeliveryStatusIcon(state = message.deliveryState, tint = subtleColor)
        }
        Text(
            text = deliveryStateLabel(message.deliveryState),
            style = MaterialTheme.typography.labelSmall,
            color = subtleColor,
        )
        if (canRetry) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = "Retry sending",
                tint = contentColor,
                modifier = Modifier.size(16.dp).clickable(onClick = onRetry),
            )
        }
    }
}

@Composable
private fun DeliveryStatusIcon(
    state: DeliveryState,
    tint: Color,
) {
    val icon =
        when (state) {
            is DeliveryState.Delivered -> Icons.Rounded.DoneAll
            is DeliveryState.Sent, is DeliveryState.SentUnconfirmed -> Icons.Rounded.Done
            else -> Icons.Rounded.Schedule
        }
    Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
}

@Composable
private fun FakeServiceToggleHeader(
    showFakeTools: Boolean,
    onToggle: () -> Unit,
    latestOutbound: ChatMessage?,
    blePeerCount: Int,
    onSimulateState: (MessageId, DeliveryState) -> Unit,
    onSimulateBlePeers: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Preview Mode", style = MaterialTheme.typography.labelMedium)
        TextButton(onClick = onToggle) {
            Text(if (showFakeTools) "Hide Controls" else "Test Controls")
        }
    }
    if (showFakeTools) {
        FakeSimulationControls(
            latestOutbound = latestOutbound,
            blePeerCount = blePeerCount,
            onSimulateState = onSimulateState,
            onSimulateBlePeers = onSimulateBlePeers,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FakeSimulationControls(
    latestOutbound: ChatMessage?,
    blePeerCount: Int,
    onSimulateState: (MessageId, DeliveryState) -> Unit,
    onSimulateBlePeers: (Int) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(onClick = { onSimulateBlePeers(if (blePeerCount == 0) 2 else 0) }) {
                    Text(if (blePeerCount == 0) "Peers -> 2" else "Peers -> 0")
                }
                if (latestOutbound != null) {
                    val now = System.currentTimeMillis()
                    OutlinedButton(onClick = { onSimulateState(latestOutbound.id, DeliveryState.Queued) }) {
                        Text("Queued")
                    }
                    OutlinedButton(
                        onClick = { onSimulateState(latestOutbound.id, DeliveryState.Sent(TransportKind.BLE, now)) },
                    ) { Text("Sent") }
                    OutlinedButton(
                        onClick = {
                            onSimulateState(
                                latestOutbound.id,
                                DeliveryState.Delivered(TransportKind.INTERNET_NOSTR, now),
                            )
                        },
                    ) { Text("Delivered") }
                }
            }
        }
    }
}

@Composable
public fun VerificationBadge(status: VerificationStatus) {
    val (label, color) =
        when (status) {
            VerificationStatus.VERIFIED -> "Verified" to MaterialTheme.colorScheme.primary
            VerificationStatus.UNVERIFIED -> "Unverified" to MaterialTheme.colorScheme.onSurfaceVariant
            VerificationStatus.KEY_CHANGED -> "Key Changed" to Color(0xFFB91C1C)
        }
    Text(text = label, style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun KeyChangeWarningBanner(
    displayName: String,
    onAcceptNewKey: () -> Unit,
    onBlock: () -> Unit,
) {
    Surface(color = Color(0xFFFEE2E2), contentColor = Color(0xFF7F1D1D), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    text = "$displayName's security key changed. Verify out-of-band before continuing.",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAcceptNewKey) { Text("Accept New Key") }
                OutlinedButton(onClick = onBlock) { Text("Block") }
            }
        }
    }
}

public fun deliveryStateLabel(state: DeliveryState): String =
    when (state) {
        DeliveryState.Queued -> "Sending automatically..."
        DeliveryState.WaitingInternetOff -> "Waiting for nearby peer"
        is DeliveryState.Sent -> "Sent via ${transportDisplayName(state.transport)}"
        is DeliveryState.SentUnconfirmed -> "Sent (${transportDisplayName(state.transport)})"
        is DeliveryState.Delivered -> "Delivered • ${transportDisplayName(state.transport)}"
        is DeliveryState.Expired -> "Expired"
        is DeliveryState.Failed -> "Failed (${state.reason.name})"
    }

private fun transportDisplayName(kind: TransportKind): String =
    when (kind) {
        TransportKind.BLE -> "Bluetooth"
        TransportKind.WIFI -> "Wi-Fi"
        TransportKind.INTERNET_NOSTR -> "Internet"
        TransportKind.SNEAKERNET -> "File"
        TransportKind.QR_OPTICAL -> "QR"
        else -> kind.name
    }
