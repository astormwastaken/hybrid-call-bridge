package com.bridge.client.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bridge.shared.protocol.ControlMsg
import com.bridge.shared.transport.TransportType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PairedBluetoothDevice(
    val name: String,
    val address: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    transportType: TransportType?,
    callState: String,
    incomingNumber: String?,
    speakerphoneOn: Boolean,
    smsMessages: List<ControlMsg.SmsReceived>,
    pairedDevices: List<PairedBluetoothDevice>,
    selectedDeviceAddress: String?,
    hasBluetoothPermission: Boolean,
    onSelectDevice: (String) -> Unit,
    onRefreshDevices: () -> Unit,
    onDial: (String) -> Unit,
    onAnswerCall: () -> Unit,
    onEndCall: () -> Unit,
    onToggleSpeakerphone: () -> Unit,
    onSendSms: (String, String) -> Unit,
) {
    var dialNumber by remember { mutableStateOf("") }
    var smsRecipient by remember { mutableStateOf("") }
    var smsBody by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Hybrid Call Bridge") },
                actions = {
                    TransportBadge(transportType = transportType)
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PairedDeviceSelectorCard(
                pairedDevices = pairedDevices,
                selectedDeviceAddress = selectedDeviceAddress,
                hasBluetoothPermission = hasBluetoothPermission,
                onSelectDevice = onSelectDevice,
                onRefreshDevices = onRefreshDevices,
            )

            CallControlCard(
                callState = callState,
                incomingNumber = incomingNumber,
                speakerphoneOn = speakerphoneOn,
                dialNumber = dialNumber,
                onDialNumberChange = { dialNumber = it },
                onDial = { onDial(dialNumber) },
                onAnswerCall = onAnswerCall,
                onEndCall = onEndCall,
                onToggleSpeakerphone = onToggleSpeakerphone,
            )

            SmsSectionCard(
                smsMessages = smsMessages,
                recipient = smsRecipient,
                body = smsBody,
                onRecipientChange = { smsRecipient = it },
                onBodyChange = { smsBody = it },
                onReplyFromMessage = { sender -> smsRecipient = sender },
                onSendSms = {
                    onSendSms(smsRecipient, smsBody)
                    smsBody = ""
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun TransportBadge(transportType: TransportType?) {
    val (label, containerColor) = when (transportType) {
        TransportType.WIFI_TCP -> "Wi-Fi TCP" to Color(0xFF2E7D32)
        TransportType.BLUETOOTH_RFCOMM -> "Bluetooth RFCOMM" to Color(0xFF1565C0)
        null -> "Disconnected" to Color(0xFFC62828)
    }
    AssistChip(
        onClick = {},
        label = {
            Text(
                text = label,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
        },
        colors = AssistChipDefaults.assistChipColors(containerColor = containerColor),
        modifier = Modifier.padding(end = 8.dp),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PairedDeviceSelectorCard(
    pairedDevices: List<PairedBluetoothDevice>,
    selectedDeviceAddress: String?,
    hasBluetoothPermission: Boolean,
    onSelectDevice: (String) -> Unit,
    onRefreshDevices: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = pairedDevices
        .firstOrNull { it.address == selectedDeviceAddress }
        ?.let { "${it.name} (${it.address})" }
        ?: selectedDeviceAddress
        ?: "Select paired S8+ Host"

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Paired S8+ Bluetooth Host",
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedButton(onClick = onRefreshDevices) {
                    Text("Refresh")
                }
            }

            if (!hasBluetoothPermission) {
                Text(
                    text = "Grant BLUETOOTH_CONNECT permission to list paired devices.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = !expanded },
                ) {
                    OutlinedTextField(
                        value = selectedLabel,
                        onValueChange = {},
                        readOnly = true,
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                    )
                    ExposedDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                    ) {
                        if (pairedDevices.isEmpty()) {
                            DropdownMenuItem(
                                text = { Text("No paired Bluetooth devices") },
                                onClick = { expanded = false },
                            )
                        } else {
                            pairedDevices.forEach { device ->
                                DropdownMenuItem(
                                    text = { Text("${device.name} (${device.address})") },
                                    onClick = {
                                        onSelectDevice(device.address)
                                        expanded = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallControlCard(
    callState: String,
    incomingNumber: String?,
    speakerphoneOn: Boolean,
    dialNumber: String,
    onDialNumberChange: (String) -> Unit,
    onDial: () -> Unit,
    onAnswerCall: () -> Unit,
    onEndCall: () -> Unit,
    onToggleSpeakerphone: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Call Control",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = buildString {
                        append("State: $callState")
                        if (!incomingNumber.isNullOrBlank()) {
                            append(" ($incomingNumber)")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
            }

            OutlinedTextField(
                value = dialNumber,
                onValueChange = onDialNumberChange,
                label = { Text("Phone number") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onDial,
                    enabled = dialNumber.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Dial")
                }
                Button(
                    onClick = onEndCall,
                    enabled = callState != "IDLE",
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("End Call")
                }
            }

            if (callState != "IDLE") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (callState == "RINGING") {
                        Button(
                            onClick = onAnswerCall,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2E7D32),
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Answer")
                        }
                    }
                    OutlinedButton(
                        onClick = onToggleSpeakerphone,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (speakerphoneOn) "Speaker: On" else "Speaker: Off")
                    }
                }
            }
        }
    }
}

@Composable
private fun SmsSectionCard(
    smsMessages: List<ControlMsg.SmsReceived>,
    recipient: String,
    body: String,
    onRecipientChange: (String) -> Unit,
    onBodyChange: (String) -> Unit,
    onReplyFromMessage: (String) -> Unit,
    onSendSms: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "SMS Feed & Quick Reply",
                style = MaterialTheme.typography.titleSmall,
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (smsMessages.isEmpty()) {
                    item {
                        Text(
                            text = "No SMS messages received yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    items(smsMessages) { sms ->
                        Surface(
                            tonalElevation = 2.dp,
                            shape = MaterialTheme.shapes.small,
                            onClick = { onReplyFromMessage(sms.sender) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = sms.sender,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Text(
                                        text = timeFormatter.format(Date(sms.timestamp)),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = sms.body,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            OutlinedTextField(
                value = recipient,
                onValueChange = onRecipientChange,
                label = { Text("Recipient") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = body,
                    onValueChange = onBodyChange,
                    label = { Text("Message") },
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onSendSms,
                    enabled = recipient.isNotBlank() && body.isNotBlank(),
                ) {
                    Text("Send")
                }
            }
        }
    }
}
