package dev.aura.assistant

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.provider.MediaStore
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class VideoFile(
    val uri: Uri,
    val name: String,
    val path: String,
    val size: Long
)

data class DuplicateGroup(
    val files: List<VideoFile>
) {
    val potential: Long
        get() = files.first().size * (files.size - 1)
}

data class ScanReport(
    val count: Int,
    val groups: List<DuplicateGroup>,
    val skipped: Int
) {
    val potential: Long
        get() = groups.sumOf { it.potential }
}

/** One bucket of the storage breakdown, e.g. "WhatsApp media — 4.2 GB". */
data class StorageCategory(
    val label: String,
    val bytes: Long,
    val count: Int
)

class ThermalPause : Exception()

object StorageEngine {

    private val lock = Mutex()
    private const val THERMAL_CHECK_INTERVAL_BYTES = 8L * 1024 * 1024

    private fun checkThermal(context: Context) {
        val power = context.getSystemService(
            PowerManager::class.java
        ) ?: return

        if (
            power.currentThermalStatus >=
            PowerManager.THERMAL_STATUS_MODERATE
        ) {
            throw ThermalPause()
        }
    }

    private fun eligible(path: String): Boolean {
        val p = path.lowercase(Locale.ROOT)

        val blocked = listOf(
            "documents/",
            "office/",
            "payment/",
            "receipts/",
            "bills/",
            "backup/",
            "private/",
            "dcim/camera/"
        )

        if (blocked.any { p.contains(it) }) {
            return false
        }

        return p.startsWith("download/") ||
            p.startsWith("movies/") ||
            p.startsWith(
                "android/media/com.whatsapp/whatsapp/media/whatsapp video/"
            ) ||
            p.startsWith("whatsapp/media/whatsapp video/")
    }

    private suspend fun inventory(
        context: Context
    ): List<VideoFile> {
        val result = mutableListOf<VideoFile>()

        val collection =
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI

        val columns = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.RELATIVE_PATH
        )

        val selection =
            "${MediaStore.Video.Media.IS_TRASHED}=0 AND " +
            "${MediaStore.Video.Media.IS_PENDING}=0 AND " +
            "${MediaStore.Video.Media.SIZE}>0"

        val cursor = context.contentResolver.query(
            collection,
            columns,
            selection,
            null,
            null
        ) ?: error("Media inventory unavailable")

        cursor.use {
            while (it.moveToNext()) {
                currentCoroutineContext().ensureActive()

                val id = it.getLong(0)
                val name = it.getString(1) ?: continue
                val size = it.getLong(2)
                val path = it.getString(3) ?: continue

                if (!eligible(path)) continue

                result.add(
                    VideoFile(
                        ContentUris.withAppendedId(collection, id),
                        name,
                        path,
                        size
                    )
                )
            }
        }

        return result
    }

    private suspend fun hash(
        context: Context,
        video: VideoFile
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        var nextThermalCheck = 0L

        val stream = context.contentResolver.openInputStream(
            video.uri
        ) ?: error("Cannot read media")

        stream.use {
            while (true) {
                currentCoroutineContext().ensureActive()

                if (total >= nextThermalCheck) {
                    checkThermal(context)
                    nextThermalCheck = total + THERMAL_CHECK_INTERVAL_BYTES
                }

                val n = it.read(buffer)
                if (n < 0) break
                if (n == 0) continue

                digest.update(buffer, 0, n)
                total += n
            }
        }

        check(total == video.size) {
            "File changed while scanning"
        }

        return digest.digest().joinToString("") {
            String.format(Locale.US, "%02x", it.toInt() and 255)
        }
    }

        /**
         * Fast pre-filter: hash only the first / middle / last 256 KB.
         * Files with different content almost always differ there, so
         * the expensive full-file SHA-256 only runs on the rare files
         * that pass this quick check — scans finish in seconds
         * instead of minutes on large WhatsApp videos.
         */
        private suspend fun partialHash(
            context: Context,
            video: VideoFile
        ): String {
            try {
                val afd = context.contentResolver.openAssetFileDescriptor(
                    video.uri,
                    "r"
                ) ?: return hash(context, video)

                val digest = MessageDigest.getInstance("SHA-256")
                afd.use {
                    val size = it.length
                    if (size <= 0L) return hash(context, video)

                    val fis = java.io.FileInputStream(it.fileDescriptor)
                    val channel = fis.channel
                    val chunk = 256 * 1024
                    val positions = listOf(
                        0L,
                        maxOf(0L, size - chunk),
                        maxOf(0L, size / 2 - chunk / 2)
                    )
                    for (pos in positions) {
                        channel.position(pos)
                        val buffer = ByteArray(chunk)
                        var readTotal = 0
                        while (readTotal < chunk) {
                            val n = fis.read(buffer, readTotal, chunk - readTotal)
                            if (n < 0) break
                            readTotal += n
                        }
                        if (readTotal > 0) {
                            digest.update(buffer, 0, readTotal)
                        }
                    }
                }
                return digest.digest().joinToString("") {
                    String.format(Locale.US, "%02x", it.toInt() and 255)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ThermalPause) {
                throw e
            } catch (e: Exception) {
                // Seeking failed for this file — fall back to the
                // proven full-content hash instead of skipping it.
                return hash(context, video)
            }
        }

        private fun bucketLabel(relativePath: String): String {
            val p = relativePath.lowercase(Locale.ROOT)
            return when {
                p.contains("whatsapp") -> "WhatsApp media"
                p.startsWith("download/") -> "Downloads"
                p.startsWith("movies/") -> "Movies"
                p.startsWith("dcim/") -> "Camera (DCIM)"
                p.startsWith("pictures/") -> "Pictures"
                p.startsWith("music/") || p.startsWith("audio/") -> "Music"
                p.startsWith("documents/") -> "Documents"
                else -> {
                    val first = p.substringBefore('/').trim()
                    if (first.isEmpty()) "Other" else first
                }
            }
        }

        /**
         * Where is the space going? Sums MediaStore sizes per folder
         * bucket (Videos always; Photos/Audio when permission exists).
         * Blocking — call from an IO/background thread.
         */
        fun breakdown(context: Context): List<StorageCategory> {
            val sums = mutableMapOf<String, Long>()
            val counts = mutableMapOf<String, Int>()

            fun accumulate(collection: Uri) {
                val columns = arrayOf(
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.RELATIVE_PATH
                )
                val selection = "${MediaStore.MediaColumns.SIZE}>0"
                val cursor = try {
                    context.contentResolver.query(
                        collection,
                        columns,
                        selection,
                        null,
                        null
                    )
                } catch (e: Exception) {
                    null
                } ?: return

                cursor.use {
                    while (it.moveToNext()) {
                        val size = it.getLong(0)
                        val path = it.getString(1) ?: continue
                        if (size <= 0L) continue
                        val label = bucketLabel(path)
                        sums[label] = (sums[label] ?: 0L) + size
                        counts[label] = (counts[label] ?: 0) + 1
                    }
                }
            }

            accumulate(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            runCatching {
                accumulate(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            }
            runCatching {
                accumulate(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
            }

            return sums.entries
                .map { (label, bytes) ->
                    StorageCategory(label, bytes, counts[label] ?: 0)
                }
                .sortedByDescending { it.bytes }
                .take(8)
        }

        suspend fun scan(
            context: Context,
            progress: (String) -> Unit = {}
    ): ScanReport = withContext(Dispatchers.IO) {
        lock.withLock {
            check(videoAccess(context)) {
                "Video permission required"
            }

            checkThermal(context)

            progress("Reading eligible videos…")
            val videos = inventory(context)

            val candidates = videos.groupBy { it.size }
                .values.filter { it.size > 1 }

            val total = candidates.sumOf { it.size }
            val groups = mutableListOf<DuplicateGroup>()

            var done = 0
            var skipped = 0

                      for (sameSize in candidates) {
                          // Stage 1 (fast): quick partial hash. Almost
                          // every non-duplicate is eliminated here
                          // after reading only ~768 KB per file.
                          val partials = mutableMapOf<
                              String,
                              MutableList<VideoFile>
                          >()

                          for (video in sameSize) {
                              currentCoroutineContext().ensureActive()
                              checkThermal(context)

                              done++
                              progress("Quick check $done of $total")

                              try {
                                  val quick = partialHash(context, video)
                                  partials.getOrPut(quick) {
                                      mutableListOf()
                                  }.add(video)
                              } catch (e: CancellationException) {
                                  throw e
                              } catch (e: ThermalPause) {
                                  throw e
                              } catch (e: Exception) {
                                  skipped++
                              }
                          }

                          // Stage 2 (exact): full SHA-256, but only
                          // for the small set that passed stage 1.
                          val hashes = mutableMapOf<
                              String,
                              MutableList<VideoFile>
                          >()

                          for ((_, likelyDupes) in partials) {
                              if (likelyDupes.size < 2) continue

                              for (video in likelyDupes) {
                                  currentCoroutineContext().ensureActive()
                                  checkThermal(context)

                                  progress("Verifying identical videos…")

                                  try {
                                      val digest = hash(context, video)
                                      hashes.getOrPut(digest) {
                                          mutableListOf()
                                      }.add(video)
                                  } catch (e: CancellationException) {
                                      throw e
                                  } catch (e: ThermalPause) {
                                      throw e
                                  } catch (e: Exception) {
                                      skipped++
                                  }
                              }
                          }

                          hashes.values.filter { it.size > 1 }.forEach {
                              groups.add(DuplicateGroup(it))
                          }
                      }

            val report = ScanReport(
                videos.size,
                groups.sortedByDescending { it.potential },
                skipped
            )

            context.getSharedPreferences(
                "maintenance",
                Context.MODE_PRIVATE
            ).edit()
                .putLong("last_scan", System.currentTimeMillis())
                .putLong("potential", report.potential)
                .putInt("groups", report.groups.size)
                .putInt("skipped", report.skipped)
                .apply()

            report
        }
    }
}

class MaintenanceWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!videoAccess(applicationContext)) {
            return Result.success()
        }

        return try {
            StorageEngine.scan(applicationContext)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ThermalPause) {
            Result.retry()
        } catch (e: Exception) {
            if (runAttemptCount < 2) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }
}

fun setMaintenance(context: Context, enabled: Boolean) {
    val manager = WorkManager.getInstance(context)
    val name = "aura-maintenance"

    if (!enabled) {
        manager.cancelUniqueWork(name)
        return
    }

    val constraints = Constraints.Builder()
        .setRequiresCharging(true)
        .setRequiresBatteryNotLow(true)
        .build()

    val request =
        PeriodicWorkRequestBuilder<MaintenanceWorker>(
            24,
            TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .build()

    manager.enqueueUniquePeriodicWork(
        name,
        ExistingPeriodicWorkPolicy.KEEP,
        request
    )
}
