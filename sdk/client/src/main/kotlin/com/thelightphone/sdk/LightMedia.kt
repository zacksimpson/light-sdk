package com.thelightphone.sdk

import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.widget.VideoView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.InputStream

class LightMedia internal constructor(private val androidContext: Context) {
    sealed interface Item {
        val id: Long
        val name: String
        val sizeBytes: Long
        val dateAddedEpochSeconds: Long

        data class Image(
            override val id: Long,
            override val name: String,
            override val sizeBytes: Long,
            override val dateAddedEpochSeconds: Long = 0,
        ) : Item

        data class Video(
            override val id: Long,
            override val name: String,
            override val sizeBytes: Long,
            override val dateAddedEpochSeconds: Long = 0,
        ) : Item
    }

    data class Library<out T : Item>(
        val items: List<T>,
        val truncated: Boolean,
    )

    data class VideoThumbnail(
        val bitmap: ImageBitmap?,
        val durationSeconds: Int?,
    )

    fun loadImages(limit: Int = MAX_LISTED): Library<Item.Image> =
        load(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image", limit, Item::Image)

    fun loadVideos(limit: Int = MAX_LISTED): Library<Item.Video> =
        load(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video", limit, Item::Video)

    /**
     * [targetPx] bounds the longest edge of the decoded bitmap - pass the actual
     * on-screen size (e.g. a grid tile) rather than the default full size, since
     * decoding and holding a full-size bitmap for a small thumbnail wastes both
     * time and memory.
     */
    suspend fun decodeImage(item: Item.Image, targetPx: Int = MAX_IMAGE_EDGE): ImageBitmap? =
        withContext(Dispatchers.IO) { decodeImageBytes(item, targetPx) }

    /** [VideoThumbnail.durationSeconds] rides along since it's already reading the same
     *  retriever session as the frame itself - a second call just to get the duration
     *  would reopen and reparse the whole container for free data this one already has. */
    suspend fun decodeVideoThumbnail(item: Item.Video, targetPx: Int = MAX_IMAGE_EDGE): VideoThumbnail =
        withContext(Dispatchers.IO) { decodeVideoThumbnailBytes(item, targetPx) }

    /**
     * opens video or image [item] and passes the raw bytes to [block]
     */
    suspend fun <R> readItem(item: Item, block: suspend (InputStream) -> R): R? =
        withContext(Dispatchers.IO) {
            val stream = try {
                androidContext.contentResolver.openInputStream(contentUri(item))
            } catch (_: FileNotFoundException) {
                null
            } ?: return@withContext null
            stream.use { block(it) }
        }

    /**
     * plays video [item] inside [modifier]. [scale] controls how the picture fills that
     * frame, the same way [ContentScale] does for an [androidx.compose.foundation.Image].
     */
    @Composable
    fun Video(
        item: Item.Video,
        modifier: Modifier = Modifier,
        scale: ContentScale = ContentScale.Fit,
    ) {
        val uri = contentUri(item)
        var videoSize by remember(item) { mutableStateOf<IntSize?>(null) }
        BoxWithConstraints(modifier.clipToBounds()) {
            AndroidView(
                modifier = videoFrame(videoSize, scale),
                factory = { context ->
                    VideoView(context).apply {
                        setVideoURI(uri)
                        setOnPreparedListener { player ->
                            if (player.videoWidth > 0 && player.videoHeight > 0) {
                                videoSize = IntSize(player.videoWidth, player.videoHeight)
                            }
                            start()
                        }
                    }
                },
                onRelease = { it.stopPlayback() },
            )
        }
    }

    @Composable
    private fun androidx.compose.foundation.layout.BoxWithConstraintsScope.videoFrame(
        videoSize: IntSize?,
        scale: ContentScale,
    ): Modifier {
        val size = videoSize
        if (size == null || !constraints.hasBoundedWidth || !constraints.hasBoundedHeight) {
            return Modifier.fillMaxSize()
        }
        val factor = scale.computeScaleFactor(
            srcSize = Size(size.width.toFloat(), size.height.toFloat()),
            dstSize = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()),
        )
        val width = with(LocalDensity.current) { (size.width * factor.scaleX).toDp() }
        val height = with(LocalDensity.current) { (size.height * factor.scaleY).toDp() }
        return Modifier
            .size(width, height)
            .align(Alignment.Center)
    }

    private fun <T : Item> load(
        collection: Uri,
        singular: String,
        limit: Int,
        itemFactory: (id: Long, name: String, sizeBytes: Long, dateAddedEpochSeconds: Long) -> T,
    ): Library<T> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
        )
        val items = mutableListOf<T>()
        var truncated = false

        androidContext.contentResolver.query(
            collection,
            projection,
            null,
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            while (cursor.moveToNext()) {
                if (items.size == limit) {
                    truncated = true
                    break
                }
                val id = cursor.getLong(idColumn)
                // MediaStore's own SIZE column can still read 0 for a file whose row hasn't
                // been rescanned yet (seen right after capture); the file on disk is already
                // complete, so fall back to its real length instead of showing 0.
                val reportedSize = cursor.getLong(sizeColumn)
                val sizeBytes = if (reportedSize > 0) {
                    reportedSize
                } else {
                    actualSizeBytes(ContentUris.withAppendedId(collection, id))
                }
                items += itemFactory(
                    id,
                    cursor.getString(nameColumn) ?: "$singular $id",
                    sizeBytes,
                    cursor.getLong(dateColumn),
                )
            }
        } ?: return Library(emptyList(), truncated = false)

        return Library(items, truncated)
    }

    private fun actualSizeBytes(uri: Uri): Long = try {
        androidContext.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
    } catch (_: FileNotFoundException) {
        0L
    }

    private fun contentUri(item: Item): Uri {
        val collection = when (item) {
            is Item.Image -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            is Item.Video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        return ContentUris.withAppendedId(collection, item.id)
    }

    private fun decodeImageBytes(item: Item.Image, targetPx: Int): ImageBitmap? {
        val uri = contentUri(item)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        androidContext.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        }
        val bitmap = androidContext.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, options)
        } ?: return null
        return bitmap.asImageBitmap()
    }

    private fun decodeVideoThumbnailBytes(item: Item.Video, targetPx: Int): VideoThumbnail {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(androidContext, contentUri(item))
            val bitmap = retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                targetPx,
                targetPx,
            )?.asImageBitmap()
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
            VideoThumbnail(bitmap, durationMs?.let { (it / 1000).toInt() })
        } catch (_: Exception) {
            VideoThumbnail(bitmap = null, durationSeconds = null)
        } finally {
            retriever.release()
        }
    }

    private companion object {
        const val MAX_LISTED = 100
        const val MAX_IMAGE_EDGE = 1080

        fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
            var sample = 1
            while (width / sample > maxEdge || height / sample > maxEdge) {
                sample *= 2
            }
            return sample
        }
    }
}
