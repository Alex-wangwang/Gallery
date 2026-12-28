package org.fossify.gallery.helpers

import android.content.Context
import android.net.Uri
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import java.io.File
import java.io.IOException

internal data class MotionPhoto(val uri: Uri, val video: MotionPhotoVideo) {
    companion object {
        @WorkerThread
        fun read(context: Context, path: String, allowScan: Boolean = false): MotionPhoto? {
            val uri = when {
                path.startsWith("/") -> Uri.fromFile(File(path))
                path.startsWith("file://") || path.startsWith("content://") -> path.toUri()
                else -> return null
            }
            return try {
                val video = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
                    asset.createInputStream().use { input ->
                        val size = asset.length.takeIf { it >= 0 } ?: (input.channel.size() - asset.startOffset)
                        val reader = MotionPhotoReader(input.channel, asset.startOffset, size)
                        reader.findVideo(allowScan)
                    }
                }
                video?.let { MotionPhoto(uri, it) }
            } catch (_: IOException) {
                // Includes non-seekable providers. Leave the regular photo viewer in control.
                null
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
