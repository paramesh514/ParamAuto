package com.parampilot.auto

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Storage target for downloaded recordings and logs.
 *
 * - API 29+ (Q+): inserts a pending entry into [MediaStore.Downloads]
 *   (no storage permission required); [publish] clears `IS_PENDING` and
 *   [discard] deletes the pending entry.
 * - API 28: atomically reserves a non-colliding sibling `.part` file inside
 *   app-private external downloads (`Android/data/<pkg>/files/Download/`)
 *   using [File.createNewFile] so pre-existing files are never overwritten or
 *   deleted on cancel/error and a process kill never leaves a corrupt final
 *   file; [publish] atomically renames `.part` to the final name, [discard]
 *   deletes `.part`, and [savedMessage] reports the real path.
 */
sealed interface DownloadTarget {

    val displayName: String

    fun openOutputStream(): OutputStream?

    /** Finalizes the download. Returns `null` on success, or an error message; on failure the caller must [discard]. */
    fun publish(): String?

    /** Removes the partial or unpublished file created by this target. */
    fun discard()

    /** User-facing confirmation message naming the actual destination. */
    fun savedMessage(): String

    companion object {
        private const val MAX_COLLISION_ATTEMPTS = 100

        fun create(
            context: Context,
            fileName: String,
            mimeType: String
        ): DownloadTarget? {
            val safeName = File(fileName).name
            if (safeName.isBlank() || safeName == "." || safeName == "..") {
                return null
            }
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                createMediaStoreTarget(
                    context.applicationContext.contentResolver,
                    safeName,
                    mimeType
                )
            } else {
                createLegacyFileTarget(context, safeName)
            }
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        private fun createMediaStoreTarget(
            resolver: ContentResolver,
            fileName: String,
            mimeType: String
        ): DownloadTarget? {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = try {
                resolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                )
            } catch (_: Exception) {
                null
            } ?: return null
            return MediaStoreTarget(resolver, uri, fileName)
        }

        private fun createLegacyFileTarget(
            context: Context,
            fileName: String
        ): DownloadTarget? {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: return null
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                return null
            }
            val (base, ext) = splitName(fileName)
            for (attempt in 0 until MAX_COLLISION_ATTEMPTS) {
                val candidateName = if (attempt == 0) {
                    fileName
                } else {
                    "$base ($attempt)$ext"
                }
                val candidate = File(dir, candidateName)
                val partFile = File(dir, "$candidateName.part")
                val created = try {
                    if (candidate.exists() || partFile.exists()) {
                        false
                    } else if (!partFile.createNewFile()) {
                        false
                    } else if (candidate.exists()) {
                        try {
                            partFile.delete()
                        } catch (_: Exception) {
                        }
                        false
                    } else {
                        true
                    }
                } catch (_: IOException) {
                    return null
                } catch (_: SecurityException) {
                    return null
                }
                if (created) {
                    return LegacyFileTarget(candidate, partFile, context.packageName)
                }
            }
            return null
        }

        private fun splitName(fileName: String): Pair<String, String> {
            val dot = fileName.lastIndexOf('.')
            return if (dot in 1 until fileName.lastIndex) {
                fileName.substring(0, dot) to fileName.substring(dot)
            } else {
                fileName to ""
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private class MediaStoreTarget(
        private val resolver: ContentResolver,
        private val uri: Uri,
        override val displayName: String
    ) : DownloadTarget {

        override fun openOutputStream(): OutputStream? =
            resolver.openOutputStream(uri)

        override fun publish(): String? = try {
            val updated = resolver.update(
                uri,
                ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                },
                null,
                null
            )
            if (updated <= 0) {
                "couldn't publish the file in Downloads"
            } else {
                null
            }
        } catch (e: Exception) {
            e.message ?: "couldn't publish the file in Downloads"
        }

        override fun discard() {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
        }

        override fun savedMessage(): String = "Saved to Downloads: $displayName"
    }

    private class LegacyFileTarget(
        private val file: File,
        private val partFile: File,
        private val packageName: String
    ) : DownloadTarget {

        override val displayName: String = file.name

        override fun openOutputStream(): OutputStream = FileOutputStream(partFile)

        override fun publish(): String? = try {
            if (file.exists()) {
                "destination file already exists"
            } else if (!partFile.renameTo(file)) {
                "couldn't finalize the file in storage"
            } else {
                null
            }
        } catch (e: Exception) {
            e.message ?: "couldn't finalize the file in storage"
        }

        override fun discard() {
            try {
                partFile.delete()
            } catch (_: Exception) {
            }
        }

        override fun savedMessage(): String =
            "Saved to app storage: Android/data/$packageName/files/Download/$displayName"
    }
}
