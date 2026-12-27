package io.github.guytonde.redlib

import android.app.job.JobParameters
import android.app.job.JobService

/** Periodic update check scheduled by [Updates.schedule]. Does not start redlib. */
class UpdateJobService : JobService() {
    @Volatile
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker = Thread({
            Updates.checkNow(applicationContext)
            jobFinished(params, false)
        }, "update-job").apply { start() }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return true // try again later
    }
}
