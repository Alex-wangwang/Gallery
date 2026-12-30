@file:androidx.annotation.OptIn(markerClass = [UnstableApi::class])

package org.fossify.gallery.fragments

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.TextureView
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.mp4.Mp4Extractor
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.gallery.R
import org.fossify.gallery.databinding.PagerPhotoItemBinding
import org.fossify.gallery.extensions.config
import org.fossify.gallery.helpers.MotionPhoto
import java.io.EOFException
import kotlin.math.abs
import kotlin.math.roundToInt

private const val HALF_TURN_DEGREES = 180
private const val TEXTURE_RELEASE_TIMEOUT_MS = 2500L

/** Exists only for a motion photo. The original image and its zoom state stay underneath the clip. */
internal class MotionPhotoPlayer(
    private val binding: PagerPhotoItemBinding,
    private val photo: MotionPhoto,
    private val getRotationDegrees: () -> Int,
) {
    private val context = binding.root.context
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var holding = false
    private var player: ExoPlayer? = null
    private val holdToPlay = Runnable {
        holding = true
        binding.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        play()
    }

    init {
        binding.motionPlay.setOnClickListener { if (player == null) play() else stop() }
    }

    // Observe the photo's existing gestures without consuming taps, zoom or page swipes.
    fun onTouch(event: MotionEvent, zoomedOut: Boolean) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (zoomedOut && player == null) {
                downX = event.x
                downY = event.y
                binding.root.postDelayed(holdToPlay, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) {
                binding.root.removeCallbacks(holdToPlay)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                binding.root.removeCallbacks(holdToPlay)
                if (holding || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) stop()
            }
        }
    }

    private fun play() {
        binding.root.removeCallbacks(holdToPlay)
        if (player != null || !binding.root.isShown) return
        val rotationDegrees = getRotationDegrees()
        val surface = TextureView(context).apply {
            isOpaque = false
            alpha = 0f
            rotation = rotationDegrees.toFloat()
        }
        binding.motionOverlay.apply {
            addView(surface)
            isVisible = true
        }
        binding.motionPlay.setText(R.string.stop_motion_photo)
        binding.motionPlay.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        val muted = context.config.muteVideos
        val current = ExoPlayer.Builder(context).build()
        player = current
        current.apply {
            volume = if (muted) 0f else 1f
            setAudioAttributes(AudioAttributes.DEFAULT, !muted)
            setVideoTextureView(surface)
            addListener(object : Player.Listener {
                private var videoSizeKnown = false
                private var firstFrameRendered = false

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (player !== current || videoSize.width == 0 || videoSize.height == 0) return
                    val width = videoSize.width * videoSize.pixelWidthHeightRatio
                    val quarterTurn = rotationDegrees % HALF_TURN_DEGREES != 0
                    val availableWidth = if (quarterTurn) binding.root.height else binding.root.width
                    val availableHeight = if (quarterTurn) binding.root.width else binding.root.height
                    val scale = minOf(availableWidth / width, availableHeight.toFloat() / videoSize.height)
                    surface.layoutParams = FrameLayout.LayoutParams(
                        (width * scale).roundToInt(), (videoSize.height * scale).roundToInt(), Gravity.CENTER
                    )
                    videoSizeKnown = true
                    showVideo()
                }

                override fun onRenderedFirstFrame() {
                    if (player !== current) return
                    firstFrameRendered = true
                    showVideo()
                }

                private fun showVideo() {
                    if (!videoSizeKnown || !firstFrameRendered) return
                    surface.doOnLayout {
                        if (player !== current) return@doOnLayout
                        surface.alpha = 1f
                        val background = if (context.config.blackBackground) {
                            Color.BLACK
                        } else {
                            context.getProperBackgroundColor()
                        }
                        binding.motionOverlay.setBackgroundColor(background)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player === current && playbackState == Player.STATE_ENDED) this@MotionPhotoPlayer.stop()
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (player !== current) return
                    this@MotionPhotoPlayer.stop()
                    context.toast(R.string.motion_photo_error)
                }
            })
            setMediaSource(videoSource())
            prepare()
            playWhenReady = true
        }
    }

    // Keep Media3 seeks relative to the MP4. No copy to disk or full-file byte array is needed.
    private fun videoSource(): ProgressiveMediaSource {
        val video = photo.video
        val factory = ResolvingDataSource.Factory(DefaultDataSource.Factory(context)) { request ->
            val remaining = video.length - request.position
            if (remaining <= 0) throw EOFException()
            val length = if (request.length == C.LENGTH_UNSET.toLong()) remaining else minOf(request.length, remaining)
            request.subrange(video.offset, length)
        }
        val item = MediaItem.Builder().setUri(photo.uri).setMimeType(MimeTypes.VIDEO_MP4).build()
        return ProgressiveMediaSource.Factory(factory, Mp4Extractor.FACTORY).createMediaSource(item)
    }

    fun stop() {
        binding.root.removeCallbacks(holdToPlay)
        holding = false
        val current = player ?: return
        player = null
        val playbackThread = current.playbackLooper.thread
        current.release()
        binding.motionOverlay.apply {
            // release() can time out while the decoder still writes to this texture.
            val surface = getChildAt(0) as? TextureView
            if (surface != null && surface.isAvailable && playbackThread.isAlive) {
                surface.surfaceTextureListener = DeferredTextureRelease(playbackThread)
            }
            isVisible = false
            removeAllViews()
            background = null
        }
        binding.motionPlay.setText(R.string.play_motion_photo)
        binding.motionPlay.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_play_vector, 0, 0, 0)
    }
}

private class DeferredTextureRelease(private val playbackThread: Thread) : TextureView.SurfaceTextureListener {
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (!playbackThread.isAlive) return true

        // The default ExoPlayer owns its playback thread. Bound the wait in case it never exits.
        ensureBackgroundThread {
            try {
                playbackThread.join(TEXTURE_RELEASE_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                surface.release()
            }
        }
        return false
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
}
