package com.omnimesh.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimesh.app.ui.qr.StaticQrGenerator
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.ContactRecord
import com.omnimesh.core.service.ContactRelation
import com.omnimesh.core.service.IdentitySummary
import com.omnimesh.core.service.VerificationStatus

@Composable
public fun ContactsScreen(
    localIdentity: IdentitySummary?,
    contacts: List<ContactRecord>,
    messageRequests: List<ContactRecord>,
    isFakeService: Boolean,
    onUpdateDisplayName: (String) -> Unit,
    onImportContactCard: (String) -> Unit,
    onVerifyContact: (ContactId, String) -> Unit,
    onAcceptRequest: (ContactId) -> Unit,
    onBlockContact: (ContactId) -> Unit,
    onUnblockContact: (ContactId) -> Unit,
    onSimulateRequest: () -> Unit,
    onSimulateKeyChange: (ContactId) -> Unit,
) {
    var verifyingContact by remember { mutableStateOf<ContactRecord?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (localIdentity != null) {
            item {
                OwnIdentityCard(identity = localIdentity, onUpdateDisplayName = onUpdateDisplayName)
            }
        }
        item {
            ImportContactCardBox(onImportContactCard = onImportContactCard)
        }
        if (messageRequests.isNotEmpty() || isFakeService) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Message Requests (${messageRequests.size})", style = MaterialTheme.typography.titleMedium)
                    if (isFakeService) {
                        TextButton(onClick = onSimulateRequest) { Text("+ Simulate Request") }
                    }
                }
            }
            items(messageRequests, key = { it.id.value }) { request ->
                RequestRowCard(
                    request = request,
                    onAccept = { onAcceptRequest(request.id) },
                    onBlock = { onBlockContact(request.id) },
                )
            }
        }
        item {
            HorizontalDivider()
            Text("Contacts (${contacts.size})", style = MaterialTheme.typography.titleMedium)
        }
        items(contacts, key = { it.id.value }) { contact ->
            ContactRowCard(
                contact = contact,
                isFakeService = isFakeService,
                onVerifyClick = { verifyingContact = contact },
                onBlock = { onBlockContact(contact.id) },
                onUnblock = { onUnblockContact(contact.id) },
                onSimulateKeyChange = { onSimulateKeyChange(contact.id) },
            )
        }
    }

    val target = verifyingContact
    if (target != null) {
        FingerprintVerificationDialog(
            contact = target,
            onConfirm = { input ->
                onVerifyContact(target.id, input)
                verifyingContact = null
            },
            onDismiss = { verifyingContact = null },
        )
    }
}

@Composable
private fun OwnIdentityCard(
    identity: IdentitySummary,
    onUpdateDisplayName: (String) -> Unit,
) {
    val context = LocalContext.current
    var nameDraft by rememberSaveable(identity.displayName) { mutableStateOf(identity.displayName) }
    val qrBitmap =
        remember(identity.contactCardPayload) {
            StaticQrGenerator.generateBitmap(identity.contactCardPayload, sizePx = 360)
        }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "My Static QR Contact Card",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            if (qrBitmap != null) {
                Image(
                    bitmap = qrBitmap.asImageBitmap(),
                    contentDescription = "Static QR contact card",
                    modifier = Modifier.size(180.dp),
                )
            }
            Text(
                text = identity.fingerprint,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Display Name") },
                    singleLine = true,
                )
                Button(onClick = { onUpdateDisplayName(nameDraft) }) { Text("Save") }
            }
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("OmniMesh Contact", identity.contactCardPayload))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Copy Contact Card URI")
            }
        }
    }
}

@Composable
private fun ImportContactCardBox(onImportContactCard: (String) -> Unit) {
    var uriInput by rememberSaveable { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Add Contact (Paste QR / Card URI)", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = uriInput,
                onValueChange = { uriInput = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("omnimesh://c/v1/...") },
                singleLine = true,
            )
            Button(
                onClick = {
                    onImportContactCard(uriInput)
                    uriInput = ""
                },
                enabled = uriInput.isNotBlank(),
            ) {
                Text("Import Contact")
            }
        }
    }
}

@Composable
private fun RequestRowCard(
    request: ContactRecord,
    onAccept: () -> Unit,
    onBlock: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(request.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(request.fingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAccept) { Text("Accept") }
                OutlinedButton(onClick = onBlock) { Text("Block") }
            }
        }
    }
}

@Composable
private fun ContactRowCard(
    contact: ContactRecord,
    isFakeService: Boolean,
    onVerifyClick: () -> Unit,
    onBlock: () -> Unit,
    onUnblock: () -> Unit,
    onSimulateKeyChange: () -> Unit,
) {
    val isBlocked = contact.relation == ContactRelation.BLOCKED
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = if (isBlocked) "${contact.displayName} (Blocked)" else contact.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                VerificationBadge(contact.verificationStatus)
            }
            Text(contact.fingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isBlocked && contact.verificationStatus != VerificationStatus.VERIFIED) {
                    Button(onClick = onVerifyClick) { Text("Verify") }
                }
                if (isBlocked) {
                    OutlinedButton(onClick = onUnblock) { Text("Unblock") }
                } else {
                    OutlinedButton(onClick = onBlock) { Text("Block") }
                }
                if (isFakeService && !isBlocked) {
                    TextButton(onClick = onSimulateKeyChange) { Text("Sim Key Change") }
                }
            }
        }
    }
}

@Composable
private fun FingerprintVerificationDialog(
    contact: ContactRecord,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var entered by rememberSaveable(contact.id.value) { mutableStateOf(contact.fingerprint) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Verify ${contact.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Compare this 120-bit fingerprint out-of-band (in person or voice call):")
                Text(
                    text = contact.fingerprint,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                )
                OutlinedTextField(
                    value = entered,
                    onValueChange = { entered = it },
                    label = { Text("Confirm fingerprint") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(entered) }) { Text("Mark Verified") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
