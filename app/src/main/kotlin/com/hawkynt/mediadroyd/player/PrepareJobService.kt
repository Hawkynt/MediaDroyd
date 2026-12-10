package com.hawkynt.mediadroyd.player

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.hawkynt.mediadroyd.data.SourceAccess
import com.hawkynt.mediadroyd.ui.Preparations
import java.io.File

/**
 * The films rendered ahead on Android (#456): the one [Preparations] of the app, its folder beside the app (the
 * app's own external files, else its internal ones), and the job that renders them — scheduled with Android's
 * JobScheduler to run only while the device charges and lies idle, with storage not low. Android stops the job the
 * moment the device is used or unplugged (onStopJob); the runner asks again every couple of seconds as it renders, and
 * stops on its own when the device grows hot (the thermal status from moderate on, the battery above 40 °C before
 * Android 10). A part stopped is rendered again next time; the job is asked for again while films still wait.
 */
object AndroidPreparing {
    private const val JOB_ID = 0x456

    @Volatile
    private var preparations: Preparations? = null

    /** Whether a film plays in the app now: never rendered while one does. */
    @Volatile
    var playing = false

    /** The app's one [Preparations]. */
    fun of(context: Context): Preparations = preparations ?: synchronized(this) {
        preparations ?: run {
            val app = context.applicationContext
            val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "prepared").apply { mkdirs() }
            Preparations(
                cache = com.hawkynt.mediadroyd.player.PreparedCache(dir),
                facts = { location -> facts(app, location) },
                wake = { schedule(app) },
                extension = "mp4",
                whenRun = "While the device charges and is not in use",
            ).also { preparations = it }
        }
    }

    private fun facts(context: Context, location: String): Pair<Long, Long>? = if (location.startsWith("/")) {
        File(location).takeIf { it.isFile }?.let { it.length() to it.lastModified() }
    } else {
        SourceAccess.resolve(context, location)?.let { it.length() to it.lastModified() }
    }

    /** Asks Android to run the job once the device charges and lies idle. */
    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, PrepareJobService::class.java))
            .setRequiresCharging(true)
            .setRequiresDeviceIdle(true)
            .setRequiresStorageNotLow(true)
            .build()
        scheduler.schedule(job)
    }

    /** How the device stands for the runner (PrepareConditions). */
    fun device(context: Context, folder: File): PrepareConditions.Device {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val power = context.getSystemService(PowerManager::class.java)
        val hot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_MODERATE
        } else {
            (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) > HOT_TENTHS_CELSIUS
        }
        val inUse = playing || power?.isInteractive == true
        return PrepareConditions.Device(plugged, inUse, hot, folder.usableSpace)
    }

    private const val HOT_TENTHS_CELSIUS = 400
}

/** The job that renders the films waiting (see [AndroidPreparing]), on a thread of its own. */
class PrepareJobService : JobService() {
    @Volatile
    private var runner: PrepareRunner? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val preparations = AndroidPreparing.of(this)
        val cache = preparations.cache
        val runner = PrepareRunner(
            cache,
            AndroidPrepareMedia(applicationContext),
            { AndroidPreparing.device(applicationContext, cache.dir) },
            progress = preparations::progress,
        )
        this.runner = runner
        Thread({
            val outcome = runCatching { runner.run() }.getOrDefault(PrepareRunner.Outcome.Done)
            preparations.waiting((outcome as? PrepareRunner.Outcome.Paused)?.reason)
            jobFinished(params, false)
            // Films still waiting are asked for again: the next time the device charges and lies idle.
            if (outcome != PrepareRunner.Outcome.Done) AndroidPreparing.schedule(applicationContext)
        }, "prepare-ahead").apply {
            priority = Thread.MIN_PRIORITY
            start()
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runner?.stop()
        return true
    }
}
