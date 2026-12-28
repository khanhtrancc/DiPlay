package com.shilapi.relay

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Tells the head unit what the source plays: [SessionMessage.NowPlaying] and the small picture that belongs to it. Only
 * what changed goes out, and pictures are made on a thread of their own. Any thread. Exists only while the head unit wants
 * it ([SessionMessage.NowPlayingWanted]).
 */
class NowPlayingSender(private val send: (SessionMessage) -> Unit) : Closeable {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "relay-now-playing").apply { isDaemon = true } }
    private var told = SessionMessage.NowPlaying("")
    /** What the last picture was made of. */
    private var art: Any? = null

    /**
     * The song now; a blank [title] for none. [art] is its picture, a [Bitmap] or the bytes of a picture file, or null
     * while there is none. The same object is the same picture.
     */
    @Synchronized
    fun show(title: String?, artist: String?, playing: Boolean, art: Any?) {
        val name = title.orEmpty().trim().take(MAX_CHARS)
        val next = if (name.isEmpty()) SessionMessage.NowPlaying("") else SessionMessage.NowPlaying(name, artist.orEmpty().trim().take(MAX_CHARS), playing)
        if (next != told) {
            told = next
            send(next)
        }
        val picture = art.takeIf { name.isNotEmpty() }
        if (picture === this.art) return
        this.art = picture
        if (picture == null) {
            send(SessionMessage.NowPlayingArt(ByteArray(0)))
            return
        }
        try {
            worker.execute {
                val bytes = encode(picture)
                synchronized(this) { if (this.art === picture) send(SessionMessage.NowPlayingArt(bytes)) }
            }
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    fun clear() = show(null, null, false, null)

    override fun close() = worker.shutdown()

    companion object {
        private const val MAX_CHARS = 300
        /** The short side of the picture: as large as a card on the head unit shows it. */
        private const val ART_PX = 256
        private const val QUALITY = 85

        /** [picture] as a small JPEG; empty when it cannot be read. */
        private fun encode(picture: Any): ByteArray = try {
            when (picture) {
                is Bitmap -> jpeg(picture)
                is ByteArray -> decode(picture)?.let { bitmap -> jpeg(bitmap).also { bitmap.recycle() } }
                else -> null
            } ?: ByteArray(0)
        } catch (_: RuntimeException) {
            // Its owner recycled it meanwhile.
            ByteArray(0)
        } catch (_: OutOfMemoryError) {
            ByteArray(0)
        }

        private fun decode(bytes: ByteArray): Bitmap? {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            options.inSampleSize = sample(options.outWidth, options.outHeight)
            options.inJustDecodeBounds = false
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }

        /** The largest power of two that keeps the short side at least [ART_PX]. */
        internal fun sample(width: Int, height: Int): Int {
            var sample = 1
            while (minOf(width, height) / (sample * 2) >= ART_PX) sample *= 2
            return sample
        }

        private fun jpeg(picture: Bitmap): ByteArray {
            val scale = ART_PX / minOf(picture.width, picture.height).toFloat()
            val small = if (scale >= 1) picture else Bitmap.createScaledBitmap(
                picture, (picture.width * scale).toInt().coerceAtLeast(1), (picture.height * scale).toInt().coerceAtLeast(1), true,
            )
            val out = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
            if (small !== picture) small.recycle()
            return out.toByteArray()
        }
    }
}
