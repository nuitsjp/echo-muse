package jp.nuits.echomuse.ui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.os.Environment
import java.io.File
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/**
 * Pictures for the standby background, read from the shared Pictures folder.
 * A choice is a path relative to that folder: "" is the built-in scenery, and a trailing "/" means every picture in a folder.
 */
internal object BackgroundPictures {
    class Folder(val folders: List<File>, val pictures: List<File>)

    private val extensions = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif")
    private val byName = compareBy<File>({ it.name.lowercase(Locale.ROOT) }, { it.name })

    @Suppress("DEPRECATION")
    fun root(): File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)

    fun list(folder: File): Folder {
        val files = folder.listFiles().orEmpty().filter { !it.name.startsWith(".") }.sortedWith(byName)
        val (folders, others) = files.partition { it.isDirectory }
        return Folder(folders, others.filter { it.extension.lowercase(Locale.ROOT) in extensions })
    }

    /** The pictures to try, in order, when [current] is on screen. Pictures added or removed meanwhile keep their place by name. */
    fun candidates(pictures: List<File>, current: File?): List<File> {
        if (current == null) return pictures
        val (after, before) = pictures.partition { byName.compare(it, current) > 0 }
        return after + before
    }

    /** Decodes a picture scaled and center-cropped to exactly [width] x [height], or returns null if it cannot be read. */
    fun decode(file: File, width: Int, height: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val scale = max(width.toDouble() / info.size.width, height.toDouble() / info.size.height)
            val w = ceil(info.size.width * scale).toInt().coerceAtLeast(width)
            val h = ceil(info.size.height * scale).toInt().coerceAtLeast(height)
            decoder.setTargetSize(w, h)
            val left = (w - width) / 2
            val top = (h - height) / 2
            decoder.crop = Rect(left, top, left + width, top + height)
        }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}
