package com.framelite.recorder.ui

import android.content.ContentResolver
import android.content.ContentUris
import android.provider.MediaStore
import com.framelite.recorder.model.SavedRecording
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lightweight MediaStore query helper for saved MP4 recordings in Movies/FrameLite.
 * Intentionally avoids decoding Bitmaps or thumbnails to keep UI memory minimal.
 */
object MediaStoreRecordingsLoader {

    suspend fun loadRecordings(contentResolver: ContentResolver): List<SavedRecording> =
        withContext(Dispatchers.IO) {
            val recordings = mutableListOf<SavedRecording>()
            val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.DATE_ADDED
            )
            val selection =
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 0"
            val selectionArgs = arrayOf("%Movies/FrameLite%")
            val sortOrder =
                "${MediaStore.Video.Media.DATE_ADDED} DESC, ${MediaStore.Video.Media._ID} DESC"

            try {
                contentResolver.query(
                    collection,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                    if (idCol < 0) return@use
                    val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                    val durationCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                    val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                    val widthCol = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
                    val heightCol = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                    val dateAddedCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val contentUri = ContentUris.withAppendedId(collection, id)
                        val displayName = if (nameCol >= 0 && !cursor.isNull(nameCol)) {
                            cursor.getString(nameCol)
                        } else {
                            "FrameLite_$id.mp4"
                        }
                        val durationMs = if (durationCol >= 0 && !cursor.isNull(durationCol)) {
                            cursor.getLong(durationCol)
                        } else {
                            0L
                        }
                        val sizeBytes = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                            cursor.getLong(sizeCol)
                        } else {
                            0L
                        }
                        val width = if (widthCol >= 0 && !cursor.isNull(widthCol)) {
                            cursor.getInt(widthCol)
                        } else {
                            0
                        }
                        val height = if (heightCol >= 0 && !cursor.isNull(heightCol)) {
                            cursor.getInt(heightCol)
                        } else {
                            0
                        }
                        val dateAddedSeconds = if (dateAddedCol >= 0 && !cursor.isNull(dateAddedCol)) {
                            cursor.getLong(dateAddedCol)
                        } else {
                            0L
                        }

                        recordings.add(
                            SavedRecording(
                                id = id,
                                contentUriString = contentUri.toString(),
                                displayName = displayName,
                                durationMs = durationMs,
                                sizeBytes = sizeBytes,
                                width = width,
                                height = height,
                                dateAddedSeconds = dateAddedSeconds
                            )
                        )
                    }
                }
            } catch (_: SecurityException) {
                // Ignore if scoped storage read access is unavailable on this device state.
            } catch (_: IllegalArgumentException) {
                // Defensive guard against provider column quirks on custom ROMs.
            }

            recordings
        }
}
