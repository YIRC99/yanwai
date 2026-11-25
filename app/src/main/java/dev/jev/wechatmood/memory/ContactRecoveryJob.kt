package dev.jev.wechatmood.memory

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keeps a network-constrained recovery opportunity while consented model work is outstanding. */
class ContactRecoveryJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) { ContactLearning.recover(applicationContext) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MoodLog.w("CONTACT_LEARNING_RECOVERY_FAILED " + e.javaClass.simpleName)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return MemoryStorage.enabled(this)
    }

    companion object {
        private const val ID = 0x594c01
        private const val INTERVAL = 15 * 60_000L
        private var armed = false

        // All callers hold the module-process MemoryStorage lock. No message data enters the job.
        internal fun arm(ctx: Context) {
            if (armed) return
            val scheduler = ctx.getSystemService(JobScheduler::class.java)
            armed = runCatching {
                scheduler.getPendingJob(ID) != null || scheduler.schedule(
                    JobInfo.Builder(ID, ComponentName(ctx, ContactRecoveryJob::class.java))
                        .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPeriodic(INTERVAL).build()
                ) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            if (!armed) MoodLog.w("CONTACT_LEARNING_WAKEUP_UNAVAILABLE")
        }

        internal fun disarm(ctx: Context) {
            ctx.getSystemService(JobScheduler::class.java).cancel(ID)
            armed = false
        }
    }
}
