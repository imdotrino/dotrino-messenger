package com.dotrino.messenger

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.util.Log
import com.dotrino.messenger.engine.MessengerEngine
import com.dotrino.messenger.engine.MessengerThreads
import com.dotrino.messenger.engine.Threads
import com.dotrino.messenger.engine.chatIdOf
import com.dotrino.messenger.engine.chatKey as threadKey
import com.dotrino.sdk.PhoneProfiles
import com.dotrino.sdk.RingFlow
import com.dotrino.sdk.RingLedger
import com.dotrino.sdk.RingMark
import com.dotrino.sdk.RingWait
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A RING, from Google or tried again later ([RingRetry]). What it does is decided by [RingFlow]; here
 * is only what is Android's: opening the mark, the notices, and giving the process to the account
 * that rang when nobody is looking at another one.
 */
object Rings {
    /** FCM gives a high-priority message about 20 s. */
    const val TOTAL_MS = 15_000L
    /** Of those, what the mark may take: past it, the ring goes on as one without a mark. */
    const val MARK_MS = 6_000L
    /** In the background there is no hurry (a job has minutes). */
    const val LATER_MS = 60_000L

    // One at a time: two rings together would give the process to two accounts.
    private val lock = Mutex()

    suspend fun handle(ctx: Context, account: String?, sealed: String?, rangAt: Long, later: Boolean = false): RingFlow.Outcome = lock.withLock {
        val began = System.currentTimeMillis()
        val until = began + if (later) LATER_MS else TOTAL_MS
        // WHICH ACCOUNT IT IS FOR (dueño, 2026-12-11: «la notificación debería abrir la cuenta que recibe los
        // mensajes»): the local id this phone gave when it registered. None = the active one, as always.
        val accounts = try { withTimeoutOrNull(until - System.currentTimeMillis()) { Messenger.accounts(ctx) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Log.w("messenger", "ring: could not read the accounts", e); null }
            ?: return@withLock RingFlow.Outcome.RETRY
        val target = (if (account == null) accounts.firstOrNull { it.current } else accounts.firstOrNull { it.id == account })
            ?: run { Log.i("messenger", "ring: for an account this phone does not have — no notice"); return@withLock RingFlow.Outcome.DONE }
        val port = Port(ctx, target, accounts.size > 1, sealed, rangAt, until, later)
        val out = try { RingFlow(port).run() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Log.w("messenger", "ring: failed, it is tried again later", e); RingFlow.Outcome.RETRY }
        // WHY, so an eaten notice can be explained from the log: no keys, names or text (RingWait.why).
        Log.i("messenger", "ring: $out — ${if (later) "again, " else ""}rang ${began - rangAt}ms before, ${port.why}")
        out
    }

    private class Port(
        private val ctx: Context, private val target: PhoneProfiles.Entry, several: Boolean,
        private val sealed: String?, private val rangAt: Long, private val until: Long, private val later: Boolean,
    ) : RingFlow.Port {
        private val notify = Notify(ctx)
        private val whose = Notify.Account(target.id, if (several) target.name ?: target.id else null)
        private val marks = RingLedger(Messenger.valuesOf(ctx, target.id))
        private val threads: Threads by lazy { MessengerThreads(Messenger.storeOf(ctx, target.id)) }
        private fun running() = Messenger.engine?.takeIf { Messenger.profile?.pid == target.id }
        private fun left() = (until - System.currentTimeMillis()).coerceAtLeast(0)
        private var mark = "unread"
        private var fetched = "not fetched"
        /** For the log: the kind of the mark (never whose) and what [RingWait] saw. */
        val why get() = "mark=$mark, $fetched"

        override suspend fun read(): RingMark.Reading = readMark().also {
            mark = when (it) {
                is RingMark.Reading.Message -> "message"
                is RingMark.Reading.Seen -> "seen"
                RingMark.Reading.Request -> "request"
                RingMark.Reading.Silent -> "silent"
                is RingMark.Reading.Unmarked -> it.why
            }
        }

        private suspend fun readMark(): RingMark.Reading {
            if (sealed == null) return RingMark.Reading.Unmarked("no-mark")
            val r = withTimeoutOrNull(if (later) left() else minOf(MARK_MS, left())) {
                val (profile, peers) = Messenger.bookOf(ctx, target.id)
                RingMark.read(sealed, profile, peers)
            } ?: RingMark.Reading.Unmarked("not-in-time")
            if (r is RingMark.Reading.Unmarked) Log.i("messenger", "ring: no mark to trust (${r.why})")
            return r
        }

        override fun chatKey(m: RingMark.Reading.Message) = m.chat?.let { threadKey(m.from, it) } ?: m.from
        /** A person who writes through a device of mine is named by their thread; the first time, by the device. */
        private fun nameOf(chat: String, m: RingMark.Reading.Message): String =
            (if (m.chat != null) threads.list(chat).lastOrNull { str(it, "chat").isNotEmpty() }?.let { str(it, "chat") } else null) ?: m.name.ifEmpty { m.from.take(8) }

        override suspend fun state(chat: String, id: String) = MessengerEngine.stateOf(threads, marks, chat, id)
        override fun onScreen(chat: String) = running()?.active == chat
        override fun wasTold(chat: String, id: String) = marks.hasArrived(chat, id)

        override suspend fun announce(chat: String, m: RingMark.Reading.Message) {
            marks.expect(chat, m.message)
            notify.marked(whose, chat, nameOf(chat, m), m.message, marks, missing = false)
            running()?.onChange?.invoke()
        }
        override suspend fun announceMissing(chat: String, m: RingMark.Reading.Message) = notify.marked(whose, chat, nameOf(chat, m), m.message, marks, missing = true)
        override suspend fun announceArrived(chat: String, id: String) {
            val e = running() ?: return
            val m = threads.list(chat).firstOrNull { str(it, "id") == id } ?: return
            val name = if (chatIdOf(chat) != null) e.chatTitle(chat) else e.ownDevice(chat)?.let { it.label ?: it.pub.take(8) }
                ?: e.contacts().firstOrNull { str(it, "publickey") == chat }?.let { str(it, "nickname") } ?: chat.take(8)
            notify.show(MessengerEngine.Notice("message", id, chat, name, str(m, "text").ifEmpty { str(m["media"] as? kotlinx.serialization.json.JsonObject, "name") }))
        }
        override suspend fun announceRequest() = notify.request(whose)
        override suspend fun withdraw(chat: String) = notify.clear(chat, target.id)
        override suspend fun seen(id: String) { marks.chatOf(id)?.let { chat -> marks.arrived(chat, id); notify.clear(chat, target.id) } }

        override suspend fun canFetch() = Messenger.giveTo(target.id).also { if (!it) fetched = "another profile is in use" }

        override suspend fun fetch(): RingWait.Result? {
            var wait: RingWait? = null
            val got = try {
                withTimeoutOrNull(left()) {
                    val e = Messenger.boot(ctx, target.id.takeIf { !target.current })
                    val s = Messenger.session ?: return@withTimeoutOrNull null
                    RingWait(RingWait.SessionLink(s, e.arrivals) { e.quiet }).also { wait = it }.await(rangAt, again = later)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Log.w("messenger", "ring: could not fetch the queue", e); null }
            fetched = "${got ?: "OUT OF TIME"}: ${wait?.why() ?: "the app did not start"}"
            return got
        }

        /**
         * A FILE STILL COMING DOWN (dueño, 2026-12-15: «no tengo ningún indicio de esa notificación»): the
         * notice says who sends it. If Android stops the app now, the proxy keeps the message until it is
         * acknowledged (websocket-proxy ≥ 1.16.0).
         */
        override suspend fun announceArriving(): String? {
            val e = running() ?: return null
            val pk = e.arriving.entries.firstOrNull { !it.value.failed || it.value.retrying }?.key ?: return null
            if (onScreen(pk)) return pk
            val name = e.contacts().firstOrNull { str(it, "publickey") == pk }?.let { str(it, "nickname") }?.ifBlank { null }
                ?: e.ownDevice(pk)?.label ?: e.chatTitle(pk).ifBlank { return null }
            notify.arriving(pk, name)
            return pk
        }
    }
}

/**
 * WHAT A RING COULD NOT BRING IS TRIED AGAIN IN THE BACKGROUND, instead of leaving a notice that says
 * neither who nor where. The system's own scheduler, with network, after 30 s and doubling. One per
 * account: reading its queue brings everything it has.
 */
class RingRetry : JobService() {
    companion object {
        private const val TRIES = 6
        private const val FIRST_MS = 30_000L
        private const val PREFS = "ringRetry"
        private fun idOf(account: String?) = ("ring:" + account.orEmpty()).hashCode()
        private fun tries(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun schedule(ctx: Context, account: String?, sealed: String?, rangAt: Long) {
            tries(ctx).edit().remove(account.orEmpty()).apply()
            val extras = PersistableBundle().apply { account?.let { putString("account", it) }; sealed?.let { putString("sealed", it) }; putLong("ts", rangAt) }
            val job = JobInfo.Builder(idOf(account), ComponentName(ctx, RingRetry::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(FIRST_MS)
                .setBackoffCriteria(FIRST_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL).setExtras(extras).build()
            if (ctx.getSystemService(JobScheduler::class.java).schedule(job) != JobScheduler.RESULT_SUCCESS)
                Log.w("messenger", "ring: the retry could not be scheduled; the message waits for the app to be opened")
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(p: JobParameters): Boolean {
        I18n.load(this)
        scope.launch {
            val account = p.extras.getString("account")
            val out = Rings.handle(this@RingRetry, account, p.extras.getString("sealed"), p.extras.getLong("ts"), later = true)
            val n = tries(this@RingRetry).getInt(account.orEmpty(), 0) + 1
            val again = out == RingFlow.Outcome.RETRY && n < TRIES
            tries(this@RingRetry).edit().apply { if (again) putInt(account.orEmpty(), n) else remove(account.orEmpty()) }.apply()
            if (out == RingFlow.Outcome.RETRY && !again) Log.w("messenger", "ring: nothing came after $n tries; it waits for the app to be opened")
            jobFinished(p, again)
        }
        return true
    }

    /** The system stops it (no network, out of time): again later. */
    override fun onStopJob(p: JobParameters): Boolean { scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }; return true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
