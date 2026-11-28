package com.jadzumi.video

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Direct Stream URL input and local history dialog.
 *
 * Supports:
 * - HTTP and HTTPS video streams
 * - MP4, MKV, WebM progressive streams
 * - HLS (.m3u8) adaptive streams
 * - MPEG-DASH (.mpd) adaptive streams
 * - Clipboard auto-paste
 * - Instant protocol detection
 * - Offline recent streams list with zero cloud tracking
 */
@Composable
fun DirectStreamDialog(
    theme: String,
    onPlayStream: (url: String, title: String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var streamUrl by remember { mutableStateOf("") }
    var streamTitle by remember { mutableStateOf("") }
    var recentStreams by remember { mutableStateOf(RexPlaybackEngine.getRecentStreams(context)) }

    val detectedProtocol = remember(streamUrl) {
        if (streamUrl.isNotBlank()) RexPlaybackEngine.detectProtocol(streamUrl) else null
    }

    val isUrlValid = remember(streamUrl) {
        val trimmed = streamUrl.trim().lowercase(Locale.US)
        trimmed.startsWith("http://") || trimmed.startsWith("https://") ||
                trimmed.startsWith("content://") || trimmed.startsWith("file://")
    }

    fun submitPlayback(urlToPlay: String, titleToUse: String) {
        val finalUrl = urlToPlay.trim()
        if (finalUrl.isBlank()) return
        val finalTitle = titleToUse.trim().ifBlank {
            finalUrl.substringAfterLast('/').substringBefore('?').ifBlank { "Direct Stream" }
        }
        RexPlaybackEngine.saveRecentStream(context, finalUrl, finalTitle)
        keyboardController?.hide()
        onPlayStream(finalUrl, finalTitle)
        onDismiss()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 540.dp)
                .padding(vertical = 24.dp),
            shape = RoundedCornerShape(28.dp),
            color = MaterialExpressive.cardBg(theme),
            border = MaterialExpressive.cardBorder(theme),
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp)
            ) {
                // Header Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                            modifier = Modifier.size(38.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Rounded.Link,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        Column {
                            Text(
                                text = "Direct Stream",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "HLS, DASH, MP4, MKV, WebM",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Surface(
                        onClick = onDismiss,
                        shape = CircleShape,
                        color = Color.Transparent,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Close",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                // Stream URL Input with Paste & Clear actions
                OutlinedTextField(
                    value = streamUrl,
                    onValueChange = { streamUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(
                            "https://example.com/live/stream.m3u8",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        )
                    },
                    label = { Text("Stream URL", fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = if (isUrlValid) ImeAction.Go else ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onGo = { if (isUrlValid) submitPlayback(streamUrl, streamTitle) }
                    ),
                    trailingIcon = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(end = 4.dp)
                        ) {
                            if (streamUrl.isNotEmpty()) {
                                IconButton(
                                    onClick = { streamUrl = "" },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Clear,
                                        contentDescription = "Clear",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    val clip = clipboardManager.getText()?.text
                                    if (!clip.isNullOrBlank()) {
                                        streamUrl = clip.trim()
                                    }
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.ContentPaste,
                                    contentDescription = "Paste from clipboard",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = dialogBorderColor(theme)
                    )
                )

                Spacer(Modifier.height(8.dp))

                // Optional Custom Title Input
                OutlinedTextField(
                    value = streamTitle,
                    onValueChange = { streamTitle = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(
                            "Optional stream label",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        )
                    },
                    label = { Text("Title (Optional)", fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = if (isUrlValid) ImeAction.Go else ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onGo = { if (isUrlValid) submitPlayback(streamUrl, streamTitle) }
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = dialogBorderColor(theme)
                    )
                )

                // Protocol Detection Pill
                AnimatedVisibility(
                    visible = detectedProtocol != null && streamUrl.isNotBlank(),
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    val protocol = detectedProtocol ?: StreamProtocol.UNKNOWN
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (isUrlValid) Color(0xFF16A34A).copy(alpha = 0.18f) else Color(0xFFDC2626).copy(alpha = 0.18f),
                            modifier = Modifier.size(8.dp)
                        ) {}
                        Text(
                            text = if (isUrlValid) protocol.displayName else "Invalid stream protocol URL",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isUrlValid) MaterialTheme.colorScheme.primary else Color(0xFFEF4444),
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // Action Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, dialogBorderColor(theme))
                    ) {
                        Text("Cancel", color = MaterialTheme.colorScheme.onSurface)
                    }

                    Button(
                        onClick = { submitPlayback(streamUrl, streamTitle) },
                        enabled = isUrlValid,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Play Stream")
                    }
                }

                // Recent Streams (Local Offline)
                if (recentStreams.isNotEmpty()) {
                    Spacer(Modifier.height(18.dp))
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = dialogBorderColor(theme).copy(alpha = 0.4f)
                    )
                    Spacer(Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Recent Streams (Local)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Clear History",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    RexPlaybackEngine.clearRecentStreams(context)
                                    recentStreams = emptyList()
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(recentStreams, key = { it.url }) { item ->
                            RecentStreamRow(
                                item = item,
                                theme = theme,
                                onSelect = {
                                    submitPlayback(item.url, item.title)
                                },
                                onDelete = {
                                    RexPlaybackEngine.removeRecentStream(context, item.url)
                                    recentStreams = RexPlaybackEngine.getRecentStreams(context)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentStreamRow(
    item: RecentStreamItem,
    theme: String,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onSelect),
        color = MaterialExpressive.subCardBg(theme),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                when (item.protocol) {
                    StreamProtocol.HLS, StreamProtocol.DASH -> Icons.Rounded.LiveTv
                    else -> Icons.Rounded.Movie
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = item.url,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    fontSize = 11.sp
                )
            }

            Surface(
                onClick = onDelete,
                shape = CircleShape,
                color = Color.Transparent,
                modifier = Modifier.size(24.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Remove stream",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    }
}

private fun dialogBorderColor(theme: String): Color {
    return when (theme) {
        "Light" -> Color(0x286750A4)
        "AMOLED" -> Color(0x14FFFFFF)
        else -> Color(0x14FFFFFF)
    }
}

