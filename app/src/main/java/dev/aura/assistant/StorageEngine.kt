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
                val hashes = mutableMapOf<
                    String,
                    MutableList<VideoFile>
                >()

                for (video in sameSize) {
                    currentCoroutineContext().ensureActive()
                    checkThermal(context)

                    done++
                    progress("Verifying video $done of $total")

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
