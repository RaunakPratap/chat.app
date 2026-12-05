package com.mychat.app.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.compose.SubcomposeAsyncImage
import coil.compose.SubcomposeAsyncImageContent
import coil.request.ImageRequest

/** Avatar with initials fallback, online dot, and optional status ring */
@Composable
fun UserAvatar(
    name: String,
    dp: String? = null,
    isOnline: Boolean = false,
    hasStatus: Boolean = false,
    size: Dp = 48.dp,
    modifier: Modifier = Modifier
) {
    val accent = Color(0xFF0B8C72)
    val ringColor = if (hasStatus) Color(0xFF22C55E) else Color.Transparent

    Box(
        modifier = modifier
            .size(size + 4.dp)
            .then(
                if (hasStatus) Modifier.border(2.5.dp, ringColor, CircleShape)
                else Modifier
            )
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.14f))
                .align(Alignment.Center),
            contentAlignment = Alignment.Center
        ) {
            if (!dp.isNullOrBlank()) {
                AsyncImage(
                    model = dp,
                    contentDescription = name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape)
                )
            } else {
                Text(
                    text = name.take(1).uppercase(),
                    color = accent,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = (size.value * 0.38f).sp
                )
            }
        }

        if (isOnline) {
            Box(
                modifier = Modifier
                    .size(13.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF22C55E))
                    .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape)
                    .align(Alignment.BottomEnd)
            )
        }
    }
}

/** Tick marks for message delivery status */
@Composable
fun TickMarks(
    deliveredAt: String?,
    readAt: String?,
    modifier: Modifier = Modifier,
    readReceiptsEnabled: Boolean = true,
    sendStatus: String = "sent"
) {
    val isRead = readReceiptsEnabled && !readAt.isNullOrBlank()
    val isDelivered = !deliveredAt.isNullOrBlank() || !readAt.isNullOrBlank()
    Text(
        text = when (sendStatus) {
            "failed" -> "⚠"
            "sending" -> "🕒"
            else -> if (isRead || isDelivered) "✓✓" else "✓"
        },
        color = when (sendStatus) {
            "failed" -> MaterialTheme.colorScheme.error
            "sending" -> Color(0xFF8696A0).copy(alpha = 0.7f)
            else -> when {
                isRead -> Color(0xFF34B7F1) // Read: Blue checkmarks
                isDelivered -> Color(0xFF8696A0) // Delivered: Grey double checkmarks
                else -> Color(0xFF8696A0).copy(alpha = 0.7f) // Sent: Single grey checkmark
            }
        },
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-1).sp,
        modifier = modifier
    )
}

/** Full-screen zoomable & pannable image viewer for DPs and chat media */
@Composable
fun FullScreenImageViewer(
    imageUrl: String,
    title: String? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var scale by remember(imageUrl) { mutableFloatStateOf(1f) }
    var offset by remember(imageUrl) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var retryKey by remember(imageUrl) { mutableIntStateOf(0) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BackHandler(onBack = onDismiss)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { containerSize = it }
                .pointerInput(imageUrl) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > 1.1f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.5f
                            }
                        }
                    )
                }
                .pointerInput(imageUrl) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale * zoom).coerceIn(1f, 5f)
                        scale = nextScale
                        if (nextScale <= 1.01f) {
                            offset = Offset.Zero
                        } else {
                            val maxX = (containerSize.width * (nextScale - 1f)) / 2f
                            val maxY = (containerSize.height * (nextScale - 1f)) / 2f
                            offset = Offset(
                                x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                            )
                        }
                    }
                }
        ) {
            SubcomposeAsyncImage(
                model = ImageRequest.Builder(context)
                    .data(imageUrl)
                    .size(2048)
                    .crossfade(true)
                    .setParameter("retry", retryKey)
                    .build(),
                contentDescription = title ?: "Full screen image",
                modifier = Modifier.fillMaxSize(),
                loading = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Color.White)
                    }
                },
                error = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.BrokenImage,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(48.dp)
                            )
                            Text(
                                text = "Could not load image",
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 14.sp
                            )
                            OutlinedButton(
                                onClick = { retryKey++ },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                            ) {
                                Text("Retry")
                            }
                        }
                    }
                },
                success = {
                    SubcomposeAsyncImageContent(
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offset.x,
                                translationY = offset.y
                            )
                    )
                }
            )

            // Top overlay with title and close button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)
                        )
                    )
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title.orEmpty(),
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close viewer",
                        tint = Color.White
                    )
                }
            }
        }
    }
}
