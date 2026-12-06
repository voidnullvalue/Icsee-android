package com.voidnullvalue.icseelocal.ui.pager

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import com.voidnullvalue.icseelocal.model.CameraDescriptor
import com.voidnullvalue.icseelocal.ui.components.AppScaffold
import com.voidnullvalue.icseelocal.ui.components.CameraStreamPlayer
import com.voidnullvalue.icseelocal.ui.components.PlaybackStatusChip
import com.voidnullvalue.icseelocal.video.RtspPlayerState

/**
 * Full-screen swipe live view over every saved camera: HorizontalPager with
 * one stream decoded at a time (the settled page), like the multi-view grid's
 * focused tile. Double-tap a page to open the full live control screen.
 */
@UnstableApi
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LivePagerScreen(
    startCameraId: String?,
    onOpenLive: (String) -> Unit,
    onBack: () -> Unit,
    viewModel: LivePagerViewModel = viewModel(),
) {
    val cameras by viewModel.cameras.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val muted by viewModel.muted.collectAsState()
    val mainStream by viewModel.mainStream.collectAsState()

    val pagerState = rememberPagerState(initialPage = 0) { cameras.size }
    val settledPage = pagerState.settledPage

    // Start on the requested camera once the (async) camera list arrives.
    LaunchedEffect(startCameraId, cameras.size) {
        if (cameras.isEmpty()) return@LaunchedEffect
        val startIndex = cameras.indexOfFirst { it.id == startCameraId }
        if (startIndex >= 0 && pagerState.currentPage != startIndex) {
            pagerState.scrollToPage(startIndex)
        }
    }

    LaunchedEffect(settledPage, cameras.size) {
        viewModel.showCamera(cameras.getOrNull(settledPage)?.id)
    }

    DisposableEffect(Unit) {
        onDispose { viewModel.showCamera(null) }
    }

    AppScaffold(title = "Swipe view", onBack = onBack) { padding ->
        if (cameras.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("No cameras saved yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize().padding(padding),
                pageSpacing = 8.dp,
            ) { page ->
                val cam = cameras.getOrNull(page) ?: return@HorizontalPager
                LivePagerPage(
                    camera = cam,
                    active = page == settledPage,
                    playbackState = if (page == settledPage) playbackState else RtspPlayerState.Idle,
                    pageIndex = page + 1,
                    pageCount = cameras.size,
                    onOpen = { onOpenLive(cam.id) },
                    playerContent = if (page == settledPage) {
                        {
                            CameraStreamPlayer(
                                exoPlayer = viewModel.streamManager.exoPlayer,
                                playbackState = playbackState,
                                modifier = Modifier.fillMaxSize(),
                                mainStream = mainStream,
                                muted = muted,
                                showOverlay = true,
                                overlayInitiallyVisible = false,
                                onToggleMute = viewModel::toggleMute,
                                onToggleQuality = viewModel::toggleQuality,
                                onReconnect = viewModel::reconnect,
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LivePagerPage(
    camera: CameraDescriptor,
    active: Boolean,
    playbackState: RtspPlayerState,
    pageIndex: Int,
    pageCount: Int,
    onOpen: () -> Unit,
    playerContent: (@Composable () -> Unit)?,
) {
    Box(
        Modifier
            .fillMaxSize()
            .padding(8.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .combinedClickable(onClick = {}, onDoubleClick = onOpen),
    ) {
        if (playerContent != null) {
            playerContent()
        } else {
            Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Default.VideocamOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                )
                Text(
                    "Swipe to live",
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    fontSize = 12.sp,
                )
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .align(Alignment.TopStart)
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                camera.displayName,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (active) {
                PlaybackStatusChip(playbackState)
            }
        }

        Text(
            "$pageIndex / $pageCount",
            color = Color.White.copy(alpha = 0.8f),
            fontSize = 11.sp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 6.dp),
        )
    }
}
