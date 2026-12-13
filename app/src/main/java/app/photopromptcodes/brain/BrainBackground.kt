package app.photopromptcodes.brain

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import app.photopromptcodes.data.CodeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The brain working by itself, app closed. Android wakes this job on a
 * schedule (and once soon after the app is used, if work is waiting):
 * if a week has passed it goes looking for fresh prompts, then it
 * fetches any missing sample pictures one by one. The user just opens
 * the app and finds new things already there — nobody sits waiting
 * for tiles to fill.
 *
 * Plain JobScheduler, no extra libraries. Jobs are persisted, so they
 * survive restarts, and only run with a network connection.
 */
object BrainWork {

    private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** True when there is background work worth waking up for. */
    fun needed(context: Context): Boolean {
        val memory = BrainMemory.load(context)
        val now = System.currentTimeMillis()
        if (now - memory.lastResearchAt > WEEK_MS &&
            now - memory.lastAttemptAt > DAY_MS
        ) return true
        return memory.codes.any { !BrainSamples.has(context, it.code) }
    }

    /**
     * One background pass. Pictures for codes already in memory come
     * first — those are the blank tiles the user can see — then weekly
     * research if due, then pictures for anything it just created.
     * Returns true when everything is done; false when something
     * failed (picture providers cooling down, backend asleep too long)
     * and the job should be retried later with backoff.
     */
    suspend fun runOnce(context: Context): Boolean {
        if (!fetchMissingSamples(context)) return false

        val memory = BrainMemory.load(context)
        val now = System.currentTimeMillis()
        if (now - memory.lastResearchAt > WEEK_MS &&
            now - memory.lastAttemptAt > DAY_MS
        ) {
            val codes = CodeRepository.load(context)
            if (codes.isNotEmpty()) {
                when (val result = BrainClient.researchNewCodes(
                    existing = codes,
                    categories = CodeRepository.categories(codes),
                    alreadyTried = memory.triedIdeas
                )) {
                    is BrainClient.Result.Ok -> {
                        val fresh = result.value.filter { rec ->
                            memory.codes.none { it.code == rec.code }
                        }
                        BrainMemory.save(
                            context, memory.copy(
                                lastResearchAt = now,
                                lastAttemptAt = now,
                                codes = memory.codes + fresh,
                                triedIdeas = (memory.triedIdeas + fresh.map { it.code })
                                    .takeLast(200)
                            )
                        )
                    }
                    is BrainClient.Result.Failed -> {
                        // Same rule as in the gallery: a failed attempt
                        // waits a day before the next automatic try.
                        BrainMemory.save(context, memory.copy(lastAttemptAt = now))
                    }
                }
            }
        }

        // Pictures for anything the research just created.
        return fetchMissingSamples(context)
    }

    /**
     * Every brain code without a picture gets one, oldest first — the
     * blank tiles already on screen are filled before newer codes.
     * A failure stops the round — providers may be cooling down — and
     * the retry picks up where this left off.
     */
    private suspend fun fetchMissingSamples(context: Context): Boolean {
        val missing = BrainMemory.load(context).codes
            .sortedBy { it.createdAt }
            .filter { !BrainSamples.has(context, it.code) }
        for (record in missing) {
            // The gallery may have fetched it while the app was open.
            if (BrainSamples.has(context, record.code)) continue
            when (val result = BrainClient.fetchSample(record.prompt)) {
                is BrainClient.Result.Ok ->
                    if (!BrainSamples.save(context, record.code, result.value)) {
                        return false
                    }
                is BrainClient.Result.Failed -> return false
            }
        }
        return true
    }
}

class BrainJobService : JobService() {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var work: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        work = scope.launch {
            val done = try {
                BrainWork.runOnce(applicationContext)
            } catch (e: Exception) {
                false
            }
            // Not done → ask Android to retry later with backoff.
            jobFinished(params, !done)
        }
        return true // work continues on a background thread
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        work?.cancel()
        return true // reschedule — the work still needs doing
    }
}

object BrainScheduler {
    private const val PERIODIC_ID = 1001
    private const val KICK_ID = 1002
    private const val SIX_HOURS_MS = 6L * 60 * 60 * 1000
    private const val ONE_HOUR_MS = 60L * 60 * 1000

    private fun base(context: Context, id: Int): JobInfo.Builder =
        JobInfo.Builder(id, ComponentName(context, BrainJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)

    /**
     * The standing schedule: Android wakes the brain roughly every
     * 6 hours to check for due research and missing pictures. Set once;
     * re-scheduling on every open would keep pushing it back.
     */
    fun schedulePeriodic(context: Context) {
        // Scheduling must never take the app down with it.
        try {
            val scheduler =
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (scheduler.getPendingJob(PERIODIC_ID) != null) return
            scheduler.schedule(
                base(context, PERIODIC_ID)
                    .setPeriodic(SIX_HOURS_MS, ONE_HOUR_MS)
                    .build()
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Work is waiting right now (new brain codes, missing pictures):
     * ask Android to run a pass soon, even if the app is closed
     * straight away. No-op when nothing is waiting.
     */
    fun kickIfNeeded(context: Context) {
        // Scheduling must never take the app down with it.
        try {
            if (!BrainWork.needed(context)) return
            val scheduler =
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            scheduler.schedule(
                base(context, KICK_ID)
                    .setMinimumLatency(0)
                    .setBackoffCriteria(15 * 60 * 1000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build()
            )
        } catch (_: Exception) {
        }
    }
}
