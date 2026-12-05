package com.omnimesh.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.omnimesh.app.ui.qr.QrScannerActivity
import com.omnimesh.app.ui.qr.StaticQrGenerator
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.ContactRecord
import com.omnimesh.core.service.ContactRelation
import com.omnimesh.core.service.IdentitySummary
import com.omnimesh.core.service.VerificationStatus

@Suppress("LongParameterList")
@Composable
public fun ContactsScreen(
    localIdentity: IdentitySummary?,
    contacts: List<ContactRecord>,
    messageRequests: List<ContactRecord>,
    isFakeService: Boolean,
    onUpdateDisplayName: (String) -> Unit,
    onImportContactCard: (String) -> Unit,
    onOpenChat: (ContactId) -> Unit = {},
    onVerifyContact: (ContactId, String) -> Unit,
    onAcceptRequest: (ContactId) -> Unit,
    onBlockContact: (ContactId) -> Unit,
    onUnblockContact: (ContactId) -> Unit,
    onSimulateRequest: () -> Unit,
    onSimulateKeyChange: (ContactId) -> Unit,
) {
    var verifyingContact by remember { mutableStateOf<ContactRecord?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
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
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "REQUESTS (${messageRequests.size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (isFakeService) {
                        TextButton(onClick = onSimulateRequest) { Text("+ Simulate") }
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
            Text(
                text = "CONTACTS (${contacts.size})",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        items(contacts, key = { it.id.value }) { contact ->
            ContactRowCard(
                contact = contact,
                isFakeService = isFakeService,
                onOpenChat = { onOpenChat(contact.id) },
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
            StaticQrGenerator.generateBitmap(identity.contactCardPayload, sizePx = 420)
        }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Your contact card", style = MaterialTheme.typography.headlineMedium)
            Text(
                text = "Ask someone to scan this code in Sasayaki to add you.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (qrBitmap != null) {
                Box(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White)
                            .padding(12.dp),
                ) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "Static QR contact card",
                        modifier = Modifier.size(180.dp),
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = identity.fingerprint,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Your Name") },
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                )
                Button(
                    onClick = { onUpdateDisplayName(nameDraft) },
                    shape = RoundedCornerShape(12.dp),
                ) { Text("Save") }
            }
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Sasayaki Contact", identity.contactCardPayload))
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Copy Contact Link")
            }
        }
    }
}

@Composable
private fun ImportContactCardBox(onImportContactCard: (String) -> Unit) {
    val context = LocalContext.current
    var uriInput by rememberSaveable { mutableStateOf("") }
    var showManualPaste by rememberSaveable { mutableStateOf(false) }
    val qrScannerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val scanned = result.data?.getStringExtra(QrScannerActivity.EXTRA_SCANNED_QR)
            if (result.resultCode == Activity.RESULT_OK && !scanned.isNullOrBlank()) {
                onImportContactCard(scanned)
            }
        }
    val launchScanner = { qrScannerLauncher.launch(Intent(context, QrScannerActivity::class.java)) }
    val cameraPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) launchScanner()
        }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    val hasCamera =
                        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                    if (hasCamera) launchScanner() else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Scan Contact QR Code")
            }
            TextButton(
                onClick = { showManualPaste = !showManualPaste },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            ) {
                Text(if (showManualPaste) "Hide manual paste" else "Or paste a contact link")
            }
            if (showManualPaste) {
                OutlinedTextField(
                    value = uriInput,
                    onValueChange = { uriInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("omnimesh://c/v1/...") },
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                )
                OutlinedButton(
                    onClick = {
                        onImportContactCard(uriInput)
                        uriInput = ""
                    },
                    enabled = uriInput.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Add Contact") }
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
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ContactAvatar(displayName = request.displayName, size = 38.dp)
                Column {
                    Text(request.displayName, style = MaterialTheme.typography.titleSmall)
                    Text(
                        request.fingerprint,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAccept, shape = RoundedCornerShape(10.dp)) { Text("Accept") }
                OutlinedButton(onClick = onBlock, shape = RoundedCornerShape(10.dp)) { Text("Block") }
            }
        }
    }
}

@Composable
private fun ContactRowCard(
    contact: ContactRecord,
    isFakeService: Boolean,
    onOpenChat: () -> Unit,
    onVerifyClick: () -> Unit,
    onBlock: () -> Unit,
    onUnblock: () -> Unit,
    onSimulateKeyChange: () -> Unit,
) {
    val isBlocked = contact.relation == ContactRelation.BLOCKED
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ContactAvatar(displayName = contact.displayName, size = 42.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isBlocked) "${contact.displayName} (Blocked)" else contact.displayName,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = contact.fingerprint.take(17) + "...",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                VerificationBadge(contact.verificationStatus)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isBlocked) {
                    Button(onClick = onOpenChat, shape = RoundedCornerShape(10.dp)) { Text("Message") }
                }
                if (!isBlocked && contact.verificationStatus != VerificationStatus.VERIFIED) {
                    OutlinedButton(onClick = onVerifyClick, shape = RoundedCornerShape(10.dp)) {
                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Verify")
                    }
                }
                OutlinedButton(
                    onClick = if (isBlocked) onUnblock else onBlock,
                    shape = RoundedCornerShape(10.dp),
                ) { Text(if (isBlocked) "Unblock" else "Block") }
                if (isFakeService && !isBlocked) {
                    TextButton(onClick = onSimulateKeyChange) { Text("Key Change") }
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
                Text("Compare this 120-bit fingerprint in person or over a trusted call:")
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
        confirmButton = { Button(onClick = { onConfirm(entered) }) { Text("Mark Verified") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
