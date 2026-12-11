package app.gamenative.ui.screen.library.components

import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.gamenative.R
import app.gamenative.library.metadata.SteamMediaRedirectInterceptor
import app.gamenative.utils.Net

private enum class SteamVideoPlaybackState {
    PREVIEW,
    PLAYING,
    FAILED,
}

@Composable
internal fun SteamVideoHero(
    videoUrl: String,
    fallbackImageUrl: String?,
    contentDescription: String,
    modifier: Modifier = Modifier,
    active: Boolean = true,
) {
    if (!active) {
        SteamMediaImage(
            imageUrl = fallbackImageUrl,
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = ContentScale.Fit,
        )
        return
    }

    var playbackState by remember(videoUrl) { mutableStateOf(SteamVideoPlaybackState.PREVIEW) }
    Box(
        modifier = modifier
            .background(Color.Black)
            .testTag("steam-media-video-container"),
        contentAlignment = Alignment.Center,
    ) {
        SteamMediaImage(
            imageUrl = fallbackImageUrl,
            contentDescription = contentDescription,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )
        if (playbackState == SteamVideoPlaybackState.PLAYING) {
            SteamVideoPlayer(
                videoUrl = videoUrl,
                modifier = Modifier.fillMaxSize(),
                onPlaybackError = { playbackState = SteamVideoPlaybackState.FAILED },
            )
        } else if (playbackState == SteamVideoPlaybackState.FAILED) {
            SteamVideoPlaybackFailure(
                onRetry = { playbackState = SteamVideoPlaybackState.PLAYING },
            )
        } else {
            IconButton(
                onClick = { playbackState = SteamVideoPlaybackState.PLAYING },
                modifier = Modifier
                    .size(80.dp)
                    .background(Color.Black.copy(alpha = 0.68f), RoundedCornerShape(40.dp))
                    .testTag("steam-media-play-overlay"),
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = stringResource(R.string.steam_media_play_trailer),
                    tint = Color.White,
                    modifier = Modifier.size(52.dp),
                )
            }
        }
    }
}

@Composable
private fun SteamVideoPlaybackFailure(onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .background(Color.Black.copy(alpha = 0.74f), RoundedCornerShape(12.dp))
            .padding(16.dp)
            .testTag("steam-media-playback-failed"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.steam_media_playback_failed),
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = onRetry,
            modifier = Modifier.testTag("steam-media-retry"),
        ) {
            Text(stringResource(R.string.steam_media_retry_playback))
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun SteamVideoPlayer(
    videoUrl: String,
    modifier: Modifier,
    onPlaybackError: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mediaClient = remember {
        Net.http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(SteamMediaRedirectInterceptor())
            .build()
    }
    val mediaSourceFactory = remember(mediaClient) {
        DefaultMediaSourceFactory(OkHttpDataSource.Factory(mediaClient))
    }
    val exoPlayer = remember(videoUrl, mediaSourceFactory) {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(videoUrl))
                repeatMode = Player.REPEAT_MODE_ALL
                playWhenReady = true
                prepare()
            }
    }

    DisposableEffect(exoPlayer, lifecycleOwner) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                onPlaybackError()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> exoPlayer.pause()
                Lifecycle.Event.ON_RESUME -> exoPlayer.play()
                else -> Unit
            }
        }
        exoPlayer.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            exoPlayer.removeListener(listener)
            lifecycleOwner.lifecycle.removeObserver(observer)
            exoPlayer.release()
        }
    }

    AndroidView(
        factory = { playerContext ->
            PlayerView(playerContext).apply {
                player = exoPlayer
                useController = true
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
        },
        modifier = modifier.testTag("steam-media-video"),
    )
}
