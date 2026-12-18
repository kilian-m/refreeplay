package io.github.kilian_m.refreeplay

import android.content.ContentValues
import android.content.Context
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Writes clips into video files, on a thread of its own: into the gallery (quick save) or to a
 * place the user chooses ("Save as"). The compressed frames are copied; nothing is encoded again.
 * All callbacks come on the main thread.
 */
class ClipSaver(
    private val context: Context,
    private val ui: Handler,
    private val toast: (String) -> Unit,
) {
    /** A pinned clip on its way into a file called [name]. */
    class GalleryClip(val snap: ReplaySnapshot, val rotation: Int, val name: String)

    private val io = Executors.newSingleThreadExecutor()
    private val resolver = context.contentResolver

    /** "ReFreePlay_2026-01-31_18-05-09.mp4", with [suffix] (e.g. a camera's name) before the ending. */
    fun fileName(time: Date = Date(), suffix: String = ""): String =
        "ReFreePlay_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(time) +
            (if (suffix.isEmpty()) "" else "_" + suffix.lowercase(Locale.US).replace(' ', '-')) + ".mp4"

    /**
     * Writes each of [clips] into a new video in Movies/ReFreePlay and releases it, then calls
     * [onDone]. Every video gets the part of [sound] that was recorded at the same time.
     */
    fun saveToGallery(clips: List<GalleryClip>, sound: AudioClip?, onDone: () -> Unit) {
        val seconds = clips.maxOf { (it.snap.endPtsUs - it.snap.startPtsUs) / 1e6 }
        toast(
            if (clips.size == 1) context.getString(R.string.saving, seconds)
            else context.getString(R.string.saving_cameras, seconds, clips.size)
        )
        io.execute {
            var saved = 0
            var problem: String? = null
            for (clip in clips) {
                runCatching { writeToGallery(clip, sound) }.onSuccess { saved++ }.onFailure { problem = it.message }
                clip.snap.release()
            }
            ui.post {
                toast(
                    when {
                        saved == 0 -> context.getString(R.string.saving_failed, problem)
                        saved < clips.size -> context.getString(R.string.saved_partly, saved, clips.size, problem)
                        saved == 1 -> context.getString(R.string.saved_one, seconds, SAVE_FOLDER)
                        else -> context.getString(R.string.saved_many, saved, seconds, SAVE_FOLDER)
                    }
                )
                onDone()
            }
        }
    }

    private fun writeToGallery(clip: GalleryClip, sound: AudioClip?) {
        val uri = newGalleryEntry(clip.name)
        try {
            resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                Mp4Writer.write(clip.snap, muxer, clip.rotation, sound)
            }
            // The entry was pending until now: only a complete video shows up in the gallery.
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    /** Creates a pending video entry in Movies/ReFreePlay. */
    private fun newGalleryEntry(name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + SAVE_FOLDER)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error(context.getString(R.string.could_not_create_file))
    }

    /**
     * Writes the pinned [clip] to a temporary file and releases it. [onDone] gets the file, for
     * the user to choose where it goes, or what went wrong.
     */
    fun writeTempFile(clip: ReplaySnapshot, rotation: Int, sound: AudioClip?, onDone: (Result<File>) -> Unit) {
        val out = File(context.cacheDir, "clip.mp4")
        io.execute {
            val result = runCatching {
                Mp4Writer.write(clip, out, rotation, sound)
                out
            }
            clip.release()
            ui.post { onDone(result) }
        }
    }

    /** Copies [file] to the place the user chose. */
    fun copyTo(file: File, uri: Uri, onSaved: () -> Unit) {
        io.execute {
            val result = runCatching {
                resolver.openOutputStream(uri, "wt")!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            }
            ui.post {
                result.onSuccess {
                    toast(context.getString(R.string.video_saved))
                    onSaved()
                }.onFailure { toast(context.getString(R.string.saving_failed, it.message)) }
            }
        }
    }

    fun shutdown() {
        io.shutdown()
    }

    companion object {
        /** Folder under Movies/ used by quick save. */
        const val SAVE_FOLDER = "ReFreePlay"
    }
}
