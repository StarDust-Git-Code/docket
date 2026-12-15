package app.taskdeck.agenda

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object Sync {
    const val PERIODIC = 1906
    private const val PENDING = 1907
    private val worker = Executors.newSingleThreadExecutor()
    private val manualRefreshQueued = AtomicBoolean()
    val chatWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    @Volatile var running = false
        private set

    fun subscribe(listener: () -> Unit) { listeners.add(listener) }
    fun unsubscribe(listener: () -> Unit) { listeners.remove(listener) }

    fun changed(context: Context) {
        main.post {
            AgendaWidget.redraw(context.applicationContext)
            listeners.toList().forEach { it() }
        }
    }

    fun schedule(context: Context, pending: Boolean = false) {
        if (Connection(context).origin == null) return
        val jobs = context.getSystemService(JobScheduler::class.java)
        val service = ComponentName(context, SyncJob::class.java)
        if (jobs.getPendingJob(PERIODIC) == null) {
            jobs.schedule(JobInfo.Builder(PERIODIC, service)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                .setPeriodic(2 * 60 * 60 * 1000L, 30 * 60 * 1000L).build())
        }
        if (pending && jobs.getPendingJob(PENDING) == null) {
            jobs.schedule(JobInfo.Builder(PENDING, service)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build())
        }
    }

    fun refresh(context: Context, force: Boolean = false, completion: ((Boolean) -> Unit)? = null) {
        if (force && !manualRefreshQueued.compareAndSet(false, true)) return
        val app = context.applicationContext
        worker.execute {
            val store = LocalStore.get(app)
            val state = store.state()
            val connection = Connection(app)
            if (connection.origin == null ||
                (!force && state.pending == 0 && System.currentTimeMillis() - state.lastSynced in 0..30_000)) {
                if (force) manualRefreshQueued.set(false)
                completion?.let { main.post { it(false) } }
                return@execute
            }
            running = true
            changed(app)
            var retry = false
            var blocked = state.status == "conflict"
            try {
                val api = connection.credentials()?.let(::TaskApi) ?: throw ApiFailure(401, "")
                while (!blocked) {
                    val next = store.next() ?: break
                    try {
                        store.acknowledge(next.key, api.mutate(next).getJSONArray("tasks"))
                    } catch (error: ApiFailure) {
                        if (error.status !in listOf(400, 409)) throw error
                        blocked = true
                        store.status("conflict")
                    }
                }
                store.replace(api.get().getJSONArray("tasks"), if (blocked) "conflict" else "")
            } catch (error: Exception) {
                val apiError = error as? ApiFailure
                val status = apiError?.status ?: 0
                retry = !blocked && (status == 0 || status == 408 || status == 429 || status >= 500)
                store.status(when {
                    blocked -> "conflict"
                    status == 401 || status == 403 || error is java.security.GeneralSecurityException -> "credentials"
                    else -> "offline"
                })
            } finally {
                running = false
                if (force) manualRefreshQueued.set(false)
                changed(app)
                completion?.let { main.post { it(retry) } }
            }
        }
    }

    fun edited(context: Context) {
        changed(context)
        schedule(context, pending = true)
        refresh(context)
    }
}

class SyncJob : JobService() {
    private val active = mutableSetOf<JobParameters>()

    override fun onStartJob(params: JobParameters): Boolean {
        active.add(params)
        Sync.refresh(this) { retry ->
            if (active.remove(params)) jobFinished(params, retry && params.jobId != Sync.PERIODIC)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params)
        return params.jobId != Sync.PERIODIC
    }
}
