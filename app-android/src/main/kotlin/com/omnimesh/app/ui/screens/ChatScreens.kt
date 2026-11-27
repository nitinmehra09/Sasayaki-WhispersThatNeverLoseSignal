package com.omnimesh.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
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
public fun ChatListScreen(
    conversations: List<ConversationSummary>,
    requestCount: Int,
    onOpenConversation: (ContactId) -> Unit,
    onOpenContacts: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (requestCount > 0) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenContacts),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                ) {
                    Text(
                        text = "$requestCount pending message request(s) — tap Contacts to review",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
        if (conversations.isEmpty()) {
            item {
                Text(
                    text = "No conversations yet. Add a contact via QR or copy/paste in the Contacts tab.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        items(conversations, key = { it.contact.id.value }) { summary ->
            ConversationRowCard(summary = summary, onClick = { onOpenConversation(summary.contact.id) })
        }
    }
}

@Composable
private fun ConversationRowCard(
    summary: ConversationSummary,
    onClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    summary.contact.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                VerificationBadge(summary.contact.verificationStatus)
            }
            Text(
                text = summary.lastMessagePreview ?: "No messages yet",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
            )
            if (summary.unreadCount > 0 || summary.pendingOutboundCount > 0) {
                Text(
                    text = "Unread: ${summary.unreadCount} • Pending: ${summary.pendingOutboundCount}",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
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
    val draftBytes = draft.encodeToByteArray().size
    val overLimit = draftBytes > MessagingServiceContractRules.MAX_CHAT_TEXT_BYTES

    Column(modifier = Modifier.fillMaxSize()) {
        if (contact.verificationStatus == VerificationStatus.KEY_CHANGED) {
            KeyChangeWarningBanner(
                displayName = contact.displayName,
                onAcceptNewKey = { onAcknowledgeKeyChange(true) },
                onBlock = { onAcknowledgeKeyChange(false) },
            )
        }
        if (isFakeService) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Fake Service Mode (B1.1)", style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = { showFakeTools = !showFakeTools }) {
                    Text(if (showFakeTools) "Hide Test Controls" else "Show Test Controls")
                }
            }
            if (showFakeTools) {
                FakeSimulationControls(
                    latestOutbound = messages.lastOrNull { it.direction == MessageDirection.OUTBOUND },
                    blePeerCount = blePeerCount,
                    onSimulateState = onSimulateState,
                    onSimulateBlePeers = onSimulateBlePeers,
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(messages, key = { it.id.value }) { msg ->
                MessageBubbleCard(message = msg, onRetry = { onRetryMessage(msg.id) })
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.weight(1f),
                label = { Text("Message ($draftBytes/${MessagingServiceContractRules.MAX_CHAT_TEXT_BYTES} B)") },
                isError = overLimit,
                maxLines = 4,
            )
            Button(
                onClick = {
                    val trimmed = draft.trim()
                    if (trimmed.isNotEmpty() && !overLimit) {
                        onSendMessage(trimmed)
                        draft = ""
                    }
                },
                enabled = draft.isNotBlank() && !overLimit,
            ) {
                Text("Send")
            }
        }
    }
}

@Composable
private fun MessageBubbleCard(
    message: ChatMessage,
    onRetry: () -> Unit,
) {
    val isOutbound = message.direction == MessageDirection.OUTBOUND
    val containerColor =
        if (isOutbound) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
    val statusLabel = deliveryStateLabel(message.deliveryState)
    val canRetry =
        isOutbound &&
            (
                message.deliveryState is DeliveryState.Queued ||
                    message.deliveryState is DeliveryState.WaitingInternetOff ||
                    message.deliveryState is DeliveryState.Sent ||
                    message.deliveryState is DeliveryState.SentUnconfirmed
            )

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = if (isOutbound) "You" else "Contact",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (message.hasInternetTransport) {
                        Surface(color = Color(0xFFB91C1C), contentColor = Color.White) {
                            Text(
                                text = "NET",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    } else if (message.transportsUsed.contains(TransportKind.BLE)) {
                        Text("[BLE]", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Text(message.body, style = MaterialTheme.typography.bodyLarge)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(statusLabel, style = MaterialTheme.typography.labelSmall)
                if (canRetry) {
                    TextButton(onClick = onRetry) {
                        Text("Retry")
                    }
                }
            }
        }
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
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Simulate Delivery & Peers", style = MaterialTheme.typography.labelLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(onClick = { onSimulateBlePeers(if (blePeerCount == 0) 2 else 0) }) {
                    Text(if (blePeerCount == 0) "BLE Peers -> 2" else "BLE Peers -> 0")
                }
                if (latestOutbound != null) {
                    val now = System.currentTimeMillis()
                    OutlinedButton(onClick = { onSimulateState(latestOutbound.id, DeliveryState.Queued) }) {
                        Text("Queued")
                    }
                    OutlinedButton(
                        onClick = { onSimulateState(latestOutbound.id, DeliveryState.Sent(TransportKind.BLE, now)) },
                    ) {
                        Text("Sent (BLE)")
                    }
                    OutlinedButton(
                        onClick = {
                            onSimulateState(latestOutbound.id, DeliveryState.SentUnconfirmed(TransportKind.BLE, now))
                        },
                    ) {
                        Text("Unconfirmed")
                    }
                    OutlinedButton(
                        onClick = {
                            onSimulateState(
                                latestOutbound.id,
                                DeliveryState.Delivered(TransportKind.INTERNET_NOSTR, now),
                            )
                        },
                    ) {
                        Text("Delivered (NET)")
                    }
                }
            }
        }
    }
}

@Composable
public fun VerificationBadge(status: VerificationStatus) {
    val label =
        when (status) {
            VerificationStatus.VERIFIED -> "Verified"
            VerificationStatus.UNVERIFIED -> "Unverified"
            VerificationStatus.KEY_CHANGED -> "KEY CHANGED"
        }
    val color =
        when (status) {
            VerificationStatus.VERIFIED -> Color(0xFF15803D)
            VerificationStatus.UNVERIFIED -> MaterialTheme.colorScheme.secondary
            VerificationStatus.KEY_CHANGED -> Color(0xFFB91C1C)
        }
    Text(text = label, style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.Bold)
}

@Composable
private fun KeyChangeWarningBanner(
    displayName: String,
    onAcceptNewKey: () -> Unit,
    onBlock: () -> Unit,
) {
    Surface(color = Color(0xFFFEE2E2), contentColor = Color(0xFF7F1D1D), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Security Warning: $displayName's key has changed. Re-verify fingerprint out of band.",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAcceptNewKey) { Text("Accept New Key") }
                OutlinedButton(onClick = onBlock) { Text("Block") }
            }
        }
    }
}

public fun deliveryStateLabel(state: DeliveryState): String =
    when (state) {
        DeliveryState.Queued -> "Queued — sending when peer connects"
        DeliveryState.WaitingInternetOff -> "Queued — waiting for nearby BLE peer (or turn on Internet)"
        is DeliveryState.Sent -> "Sent via ${transportDisplayName(state.transport)}"
        is DeliveryState.SentUnconfirmed -> "Sent, unconfirmed (${transportDisplayName(state.transport)})"
        is DeliveryState.Delivered -> "Delivered (confirmed via ${transportDisplayName(state.transport)})"
        is DeliveryState.Expired -> "Expired"
        is DeliveryState.Failed -> "Failed (${state.reason.name})"
    }

private fun transportDisplayName(kind: TransportKind): String =
    when (kind) {
        TransportKind.BLE -> "BLE"
        TransportKind.INTERNET_NOSTR -> "Internet"
        else -> kind.name
    }
