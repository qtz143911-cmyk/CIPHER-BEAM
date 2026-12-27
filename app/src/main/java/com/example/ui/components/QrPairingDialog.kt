package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.example.core.model.PeerDevice
import com.example.ui.theme.TabularMonoStyle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

object QrPairingCodec {
    private const val SCHEME = "cipherbeam"
    private const val HOST_ACTION = "pair"

    fun encode(deviceName: String, host: String, port: Int): String {
        return Uri.Builder()
            .scheme(SCHEME)
            .authority(HOST_ACTION)
            .appendQueryParameter("host", host)
            .appendQueryParameter("port", port.toString())
            .appendQueryParameter("name", deviceName)
            .build()
            .toString()
    }

    fun decode(raw: String): PeerDevice? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val uri = Uri.parse(trimmed)
            if (uri.scheme == SCHEME && uri.authority == HOST_ACTION) {
                val host = uri.getQueryParameter("host")?.takeIf { it.isNotBlank() } ?: return null
                val port = uri.getQueryParameter("port")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 42880
                val name = uri.getQueryParameter("name")?.takeIf { it.isNotBlank() } ?: host
                PeerDevice(
                    id = "$host:$port",
                    name = name,
                    host = host,
                    port = port,
                    isManual = true
                )
            } else {
                // Also accept plain "ip:port" or "ip"
                val parts = trimmed.split(":")
                val host = parts[0].trim().takeIf { it.isNotBlank() } ?: return null
                val port = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 42880
                PeerDevice(
                    id = "$host:$port",
                    name = host,
                    host = host,
                    port = port,
                    isManual = true
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
        return try {
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            for (x in 0 until sizePx) {
                for (y in 0 until sizePx) {
                    bitmap.setPixel(x, y, if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE)
                }
            }
            bitmap
        } catch (_: Exception) {
            null
        }
    }
}

@Composable
fun QrPairingDialog(
    deviceName: String,
    localIp: String,
    port: Int,
    onDismiss: () -> Unit,
    onPairPeer: (PeerDevice) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var selectedTab by remember { mutableIntStateOf(0) }
    var pasteText by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }

    val pairingUri = remember(deviceName, localIp, port) {
        QrPairingCodec.encode(deviceName, localIp, port)
    }
    val qrBitmap = remember(pairingUri) {
        QrPairingCodec.generateQrBitmap(pairingUri, 512)
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.QrCode2,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "QR Instant Pairing",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("My QR") }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("Enter Code") }
                    )
                }

                if (selectedTab == 0) {
                    if (qrBitmap != null) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color.White,
                            modifier = Modifier.padding(4.dp)
                        ) {
                            Image(
                                bitmap = qrBitmap.asImageBitmap(),
                                contentDescription = "CipherBeam pairing QR code",
                                modifier = Modifier
                                    .size(210.dp)
                                    .padding(10.dp)
                                    .clip(RoundedCornerShape(8.dp))
                            )
                        }
                    }
                    Text(
                        text = "$deviceName\n$localIp:$port",
                        style = TabularMonoStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "Scan with another device's camera or copy the pairing URI to connect directly even when Wi-Fi blocks discovery.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    OutlinedButton(
                        onClick = { clipboard.setText(AnnotatedString(pairingUri)) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("Copy Pairing Link")
                    }
                } else {
                    Text(
                        text = "Paste a cipherbeam://pair?... link from the other device or enter IP:port:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = {
                            pasteText = it
                            errorText = null
                        },
                        label = { Text("Pairing link or IP:Port") },
                        placeholder = { Text("cipherbeam://pair?host=192.168.1.6&port=42880") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (errorText != null) {
                        Text(
                            text = errorText!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val text = clipboard.getText()?.text.orEmpty()
                                if (text.isNotBlank()) pasteText = text
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Paste")
                        }
                        Button(
                            onClick = {
                                val peer = QrPairingCodec.decode(pasteText)
                                if (peer != null) {
                                    onPairPeer(peer)
                                    onDismiss()
                                } else {
                                    errorText = "Invalid pairing link or IP address."
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Connect")
                        }
                    }
                }

                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        }
    }
}
