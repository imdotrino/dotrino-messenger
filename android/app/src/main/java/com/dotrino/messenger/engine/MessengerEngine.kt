package com.dotrino.messenger.engine

import com.dotrino.sdk.Compat
import com.dotrino.sdk.Friends
import com.dotrino.sdk.FriendsTransport
import com.dotrino.sdk.Kv
import com.dotrino.sdk.PeerBook
import com.dotrino.sdk.Profile
import com.dotrino.sdk.Reputation
import com.dotrino.sdk.RingFlow
import com.dotrino.sdk.RingLedger
import com.dotrino.sdk.SealedSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * THE MESSENGER, without a screen: the port of the PWA's `threadsStore` (protocol 2,
 * `src/stores/threadsStore.js`). Same wire, same rules:
 *
 *  - EVERYTHING GOES SEALED (the transport requires it both ways);
 *  - FRIENDS — who wrote it, contact requests, the inbox, the code, writing to every device of
 *    an account — are dotrino-native's [Friends] (the port of `@dotrino/profile/friends`);
 *  - what a non-contact sends goes nowhere.
 *
 * Everything runs on ONE thread ([engine]): transport callbacks come from several.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessengerEngine(
    private val transport: FriendsTransport,
    private val profile: Profile,
    private val peers: PeerBook,
    private val threads: Threads,
    private val kv: Kv,
    private val version: String,
    private val reputation: Reputation? = null,
    private val now: () -> Long = System::currentTimeMillis,
    /** The fixed contact: [DOTRINO_ACCOUNT] (another key only in tests). */
    private val pinnedAccount: String = DOTRINO_ACCOUNT,
    /**
     * Where the files that arrive are kept (one per message, named by its id). Not in the thread:
     * the thread goes to the vault backup, and a video does not belong there. null = files are not kept.
     */
    private val mediaDir: java.io.File? = null,
    /** Lo que no avanza en este plazo deja de enseñarse como «recibiendo»: el de dotrino-native. */
    private val arrivingStallMs: Long = com.dotrino.sdk.MessageParts.IDLE_MS,
    /** «Looking for messages…» lasts until this long passes with nothing arriving (the PWA's QUIET_MS). */
    private val quietMs: Long = QUIET_MS,
    /** Lo «procesando» que no termina de aparecer en este plazo se quita (y se dice en el log). */
    private val processingMs: Long = PROCESSING_MS,
    private val resendWaitMs: Long = 120_000L,
    private val failedShowMs: Long = 10 * 60_000L,
) {
    companion object {
        const val PROTOCOL = 2
        /** Asking another device for the file of a message (`{ type, id }`) and its answer (`{ type, id, file }`). */
        const val FILE_ASK = "FILE_ASK"
        const val FILE_GIVE = "FILE_GIVE"
        /** How long the chat says «asking» after a file was asked for. */
        const val FILE_ASK_SHOW_MS = 60_000L
        /** The same file is not asked for again before this. */
        const val FILE_ASK_AGAIN_MS = 5 * 60_000L
        /** The biggest file this device gives when asked (it goes whole in memory, as base64). */
        const val FILE_GIVE_MAX_BYTES = 25L * 1024 * 1024
        const val MAX_THREAD = 1000
        /** Cuántos mensajes en partes ya terminados se recuerdan, para que un aviso tardío no los reviva. */
        const val ARRIVING_DONE_MAX = 256
        const val QUIET_MS = 2_000L
        /** Of what another device of mine read and this one does not have, how many are remembered. */
        const val READ_AHEAD = 20
        const val PROCESSING_MS = 60_000L

        /**
         * THE DOTRINO ACCOUNT: a fixed contact of every messenger, like the PWA's
         * (`DOTRINO_ACCOUNT` in `src/stores/contactsStore.js`). Dotrino answers there what is asked
         * by email, so it cannot be removed or blocked: if it is missing, it comes back. It is the
         * key of the PROFILE: any of its devices writes, recognised by a card signed by this key.
         */
        const val DOTRINO_ACCOUNT = "{\"key_ops\":[\"verify\"],\"ext\":true,\"kty\":\"EC\",\"x\":\"McyhKieRw_Jcl3TY9EvLovL-ALzGoWqMOrfnFjT7XpA\",\"y\":\"V7tfpDWN37tPnhXnIFUlMaTepcTzzxPWTj_72PkpKPw\",\"crv\":\"P-256\"}"
        /** Has [id] landed in [chat], and is it read? Without an engine: a ring asks for an account that may not be running. */
        fun stateOf(threads: Threads, marks: RingLedger, chat: String, id: String): RingFlow.State {
            fun JsonObject.value(k: String) = (this[k] as? JsonPrimitive)?.content
            val e = threads.list(chat).firstOrNull { it.value("id") == id }
            return when {
                // Not in the chat and nothing to wait for: read on another device of mine, or deleted here.
                e == null -> if (marks.hasArrived(chat, id)) RingFlow.State.READ else RingFlow.State.MISSING
                e.value("dir") != "in" || e.value("_read") == "true" -> RingFlow.State.READ
                else -> RingFlow.State.UNREAD
            }
        }
        /** `sanitizeNickname` of the PWA: trimmed, without the characters that make it ambiguous. */
        fun sanitizeNickname(s: String?): String = (s ?: "").trim().replace(Regex("[<>\"'`]"), "")
        /** `sanitizeMessage` of the PWA: trimmed and at most 1000 characters; nothing escaped. */
        fun sanitizeMessage(s: String?): String = (s ?: "").trim().take(1000)
    }

    /** What deserves a notice: a message from a contact, or a request. */
    data class Notice(val kind: String, val id: String, val fromPubkey: String, val fromNickname: String, val text: String, val vouched: Boolean = false)

    class EngineError(message: String, val code: String) : Exception(message)

    val mine: Compat.Declaration = Compat.declare("messenger", version, PROTOCOL, listOf(PROTOCOL))

    private val engine = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + engine)
    private val greeted = HashSet<String>()                  // tokens already greeted back
    private val outbox = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())   // { pubkey, entryId, text, ts }
    private val offs = mutableListOf<() -> Unit>()

    /**
     * THE FRIENDS of the ecosystem: requests, the inbox, the code, who wrote it and writing to every
     * device of a contact. The messenger only adds what is its own through the hooks (below).
     */
    val friends = Friends(transport, profile, peers, kv, { nickname }, mine, listOf(pinnedAccount), now)

    /** pubkey -> `incompatible` | `unknown`: what their greeting said about their version (§14). */
    @Volatile var peerCompat: Map<String, String> = emptyMap(); private set
    val pairingCode: String? get() = friends.code
    /**
     * The contact whose conversation is on screen: what arrives there is born read. Opening it (or
     * coming back to it) asks for the files its messages have and this device does not ([askMissingFiles]).
     */
    @Volatile var active: String? = null
        set(v) { field = v; if (v != null) scope.launch { runCatching { askMissingFiles(v) }.onFailure { onWarn("asking for missing files", it) } } }

    var onChange: () -> Unit = {}
    /**
     * Only HOW FAR a file got changed ([arriving]). Apart from [onChange] because it comes many times
     * a second: redrawing the whole screen with each one made it impossible to write while a file came
     * down (dueño, 2026-12-13).
     */
    var onProgress: () -> Unit = {}
    var onNotice: (Notice) -> Unit = {}
    /** What arrives and how far it got: the ring waits on it ([com.dotrino.sdk.RingWait]). */
    val arrivals = com.dotrino.sdk.Arrivals()
    var onWarn: (String, Throwable?) -> Unit = { _, _ -> }

    /** What the rings said and the chat does not have yet ([com.dotrino.sdk.RingMark]). */
    val marks = RingLedger(kv, now)
    /** Something stopped being pending (read here or on another device, a request answered): its notice may go. */
    var onRead: () -> Unit = {}
    /** Nothing half sent nor coming down: the process can be given to another account. */
    val idle: Boolean get() = synchronized(outbox) { outbox.isEmpty() } && arriving.values.none { !it.failed || it.retrying }

    /** A ring said there is a message for [pubkey] that is not in its thread: the chat says so until it lands, by whatever road. */
    fun waitingFor(pubkey: String): List<String> {
        val ids = marks.waiting(pubkey).ifEmpty { return emptyList() }
        val here = threads.list(pubkey).mapNotNull { str(it, "id") }.toSet()
        return ids.filter { it !in here }
    }

    private fun changed() = runCatching { onChange() }

    init {
        // What the messenger does when the friends say something.
        friends.onChange = { changed() }
        friends.onWarn = { w, t -> onWarn(w, t) }
        friends.onRequest = { r -> arrivals.announce(); onNotice(Notice("request", "request-${r.pubkey}", r.pubkey, r.nickname.ifEmpty { r.pubkey.take(8) }, "", r.vouched)) }
        friends.onFriend = { scope.launch { flushOutbox() } }
        friends.isVouched = { pk -> isVouched(pk) }
        // A contact kept by a device key moved to its account: its thread goes with it.
        friends.onMoved = { old, account ->
            for (e in threads.list(old)) threads.put(account, e)
            if (active == old) active = account
        }
        // Their version (§14): noted, not blocking — talking to a version that does not understand looks like silence.
        friends.onProfile = { pubkey, payload ->
            val v = Compat.check(mine, payload["v"] as? JsonObject)
            val mark = when { v.compatible -> null; v.code == "undeclared" -> "unknown"; else -> "incompatible" }
            peerCompat = if (mark == null) peerCompat - pubkey else peerCompat + (pubkey to mark)
        }
    }

    /**
     * A file on its way in parts, per chat: what it is and how far it got («receiving… N %»).
     * [processing]: every part is here and the message is being opened and kept — which takes
     * seconds for a video. The bubble stays until the message shows in the chat (dueño,
     * 2026-12-10: «después de finalizar con la carga la carga desaparece y demora varios segundos
     * en aparecer el mensaje, es inquietante»).
     */
    data class Arriving(
        val id: String, val got: Int, val of: Int, val processing: Boolean = false, val since: Long = System.currentTimeMillis(),
        /**
         * BY WHERE IT COMES AND WHY IT DOES NOT ARRIVE (dueño, 2026-12-16: «una burbuja que explique qué
         * pasa con el archivo, por qué no llega o cómo va llegando»). [via] is the road the pillar saw;
         * a failure stays in the chat with its [code]; [retrying]: the sender resends it another way.
         */
        val via: String = "proxy", val failed: Boolean = false, val code: String? = null, val status: Int? = null, val retrying: Boolean = false,
        /** Parts stopped coming and the missing ones are being asked for (1 to 3). */
        val asking: Int = 0,
    )

    /** What is arriving in parts, by chat (the contact's account, or my device). */
    @Volatile var arriving: Map<String, Arriving> = emptyMap()
        private set
    private val arrivingThread = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * LO QUE ESTÁ LLEGANDO (dueño, 2026-12-05: «si está sincronizando algo, no debería aparecer en
     * el chat algo como (...)?»). Who it is from, as a message ([Friends.sender]): a stranger shows nothing.
     */
    private suspend fun onArriving(a: SealedSession.Arriving) {
        val key = arrivingThread[a.id] ?: run {
            val who = friends.sender(a) ?: return
            val k = who.own?.pub ?: who.contact?.let { str(it, "publickey") } ?: return
            arrivingThread[a.id] = k; k
        }
        // CADA AVISO SE ATIENDE EN SU CORRUTINA, así que llegan aquí desordenados (dueño, 2026-12-06:
        // «Recibiendo un archivo… 66 %» pegado debajo de un video que ya había llegado). Uno de una
        // parte vieja puede terminar después del de «entero»: lo terminado se recuerda y no vuelve,
        // y el aviso no retrocede. Todo bajo un candado: leer y escribir `arriving` va junto.
        var advanced = false   // the bubble was there already: only its «N %» moved
        synchronized(arrivingDone) {
            if (a.failed) {
                arrivingDone[a.id] = true
                arrivingThread.remove(a.id)
                arriving = arriving + (key to Arriving(a.id, a.got, a.of, via = a.via, failed = true, code = a.code ?: "failed", status = a.status, retrying = a.retrying))
                onWarn("a message did not arrive by ${a.via}: ${a.code}${a.status?.let { " ($it)" } ?: ""}${if (a.retrying) ", the sender resends it another way" else ""}", null)
            } else if (a.done) {
                if (arrivingDone.put(a.id, true) == true) return
                arrivingThread.remove(a.id)
                arriving = arriving + (key to Arriving(a.id, a.of, a.of, processing = true, since = arriving[key]?.since ?: now(), via = a.via))
            } else {
                if (arrivingDone.containsKey(a.id)) return
                val cur = arriving[key]
                if (cur?.id == a.id && cur.got >= a.got && cur.asking == a.asking) return
                arriving = arriving + (key to Arriving(a.id, a.got, a.of, since = if (cur == null || cur.failed) now() else cur.since, via = a.via, asking = a.asking))
                advanced = cur?.id == a.id
            }
        }
        if (advanced) runCatching { onProgress() } else changed()
        if (a.done) forgetIfNeverShows(key, a.id)
        else if (a.failed) forgetFailed(key, a.id, a.retrying)
        else forgetIfStalled(key, a.id, a.got)
    }

    /**
     * ¿YA TENGO ESTE MENSAJE? ([SealedSession.hasMessage]; dueño, 2026-12-13: «se puso a cargar un archivo
     * fantasma que creería era uno que ya descargó»). Quien manda reintenta hasta que se le acusa; lo que ya
     * está aquí con su archivo no se baja otra vez: se acusa y ya.
     */
    suspend fun alreadyHave(a: SealedSession.Arriving): Boolean {
        val who = friends.sender(a) ?: return false
        val entry = threads.threads().firstNotNullOfOrNull { pk -> threads.list(pk).firstOrNull { str(it, "id") == a.id } } ?: return false
        if (mediaFile(a.id) == null) return false
        // One that arrived incomplete is fetched again: the new copy can come whole.
        if ((entry["media"] as? JsonObject)?.get("of") != null) return false
        // The copy of something I wrote on another device of mine is not acknowledged: there, «delivered» is the other person's to say.
        if (str(entry, "dir") == "out") return true
        val pk = who.own?.pub ?: who.contact?.let { str(it, "publickey") } ?: return false
        runCatching { sendToContact(pk, buildJsonObject { put("type", "DM_ACK"); put("id", a.id) }, quiet = true) }.onFailure { onWarn("ack", it) }
        return true
    }

    /** The message that was «processing» in [pk]'s chat is there now: the bubble goes. */
    private fun landed(pk: String) {
        val gone = synchronized(arrivingDone) {
            val cur = arriving[pk]
            if (cur?.processing != true && cur?.failed != true) return@synchronized false
            arriving = arriving - pk
            true
        }
        if (gone) changed()
    }

    /** «Processing» that never becomes a message (a file that did not open, a stranger's) does not stay forever. */
    private fun forgetIfNeverShows(key: String, id: String) {
        scope.launch {
            delay(processingMs)
            val gone = synchronized(arrivingDone) {
                val cur = arriving[key]
                if (cur?.id != id || !cur.processing) return@synchronized false
                arriving = arriving - key
                true
            }
            if (gone) { onWarn("a whole message never showed in its chat", null); changed() }
        }
    }

    /**
     * WHEN THE CHAT LAST MOVED, for the order of the list (dueño, 2026-12-10: «los chats se ordenan
     * de acuerdo a la recepción de mensajes»): when a message ARRIVED here (`rx`), not the time
     * its sender wrote it — something that waited in the queue overnight goes to the top. Something
     * arriving right now counts as now.
     */
    fun lastActivity(pubkey: String): Long {
        val inThread = threads.list(pubkey).maxOfOrNull { long(it, "rx") ?: long(it, "ts") ?: 0 } ?: 0
        return maxOf(inThread, arriving[pubkey]?.since ?: 0)
    }

    /** Los mensajes en partes que ya terminaron (llegaron o fallaron): los últimos [ARRIVING_DONE_MAX]. */
    private val arrivingDone = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > ARRIVING_DONE_MAX
    }

    /**
     * Lo que deja de recibir partes no se queda «recibiendo» para siempre. dotrino-native solo da
     * por caducado un mensaje a medias cuando llega OTRA parte, y si no llega ninguna nadie lo dice.
     * Pasado el mismo plazo sin avanzar, se quita el aviso y se dice en el log.
     */
    private fun forgetIfStalled(key: String, id: String, got: Int) {
        scope.launch {
            delay(arrivingStallMs)
            val gone = synchronized(arrivingDone) {
                val cur = arriving[key]
                if (cur?.id != id || cur.got != got || cur.failed) return@synchronized false
                arrivingDone[id] = true
                // It stays in the chat saying so, instead of vanishing.
                arriving = arriving + (key to cur.copy(failed = true, code = "mailbox-stalled"))
                true
            }
            if (gone) { arrivingThread.remove(id); onWarn("a file stopped arriving at part $got", null); changed(); forgetFailed(key, id, false) }
        }
    }

    /**
     * A failure stays in the chat a while: one being resent waits [resendWaitMs] for the resend and
     * then says the sender did not; one that is over stays [failedShowMs] (or until something else
     * comes in that chat).
     */
    private fun forgetFailed(key: String, id: String, retrying: Boolean) {
        scope.launch {
            if (retrying) {
                delay(resendWaitMs)
                val over = synchronized(arrivingDone) {
                    val cur = arriving[key]
                    if (cur?.id != id || !cur.failed || !cur.retrying) return@synchronized false
                    arriving = arriving + (key to cur.copy(retrying = false, code = "resend-timeout", status = null))
                    true
                }
                if (!over) return@launch
                onWarn("the sender did not resend it", null); changed()
            }
            delay(failedShowMs)
            val gone = synchronized(arrivingDone) {
                val cur = arriving[key]
                if (cur?.id != id || !cur.failed || cur.retrying) return@synchronized false
                arriving = arriving - key
                true
            }
            if (gone) changed()
        }
    }

    /**
     * PONERSE AL DÍA, A LA VISTA (dueño, 2026-12-08: «abro la notificación y no hay nada […] que
     * haya un mensaje que diga que está reconectando, buscando mensajes»). The session is online
     * once the proxy answered `identified`, which it sends AFTER handing over the offline queue; what
     * came in it is still being opened. So: true from online until [quietMs] pass with nothing new.
     * A file starting to arrive ends it (its «Receiving a file… N %» takes over). [onSync] says when it changes.
     */
    @Volatile var fetching: Boolean = false; private set
    /** Online at least once: the next «connecting» is a reconnection. */
    @Volatile var everOnline: Boolean = false; private set
    var onSync: () -> Unit = {}
    /**
     * Online and nothing more is coming, as far as arriving goes. What came may still be on its way
     * to its chat: that is [arrivals].
     */
    val quiet: Boolean get() = everOnline && !fetching && arriving.values.none { !it.failed || it.retrying }
    private var quietJob: kotlinx.coroutines.Job? = null
    @Synchronized private fun settleSoon() {
        quietJob?.cancel()
        quietJob = scope.launch { delay(quietMs); fetching = false; runCatching { onSync() } }
    }
    @Synchronized private fun stopFetching() {
        quietJob?.cancel()
        if (fetching) { fetching = false; runCatching { onSync() } }
    }

    fun start() {
        offs += transport.onMessage { m ->
            // The proxy keeps it until it is in its chat: if Android stops the app halfway, it hands it over again.
            arrivals.track(scope, onError = { onWarn("handling a message", it); str(m.payload, "type") == "DM" }, ack = m.ack) { handle(m) }
            if (fetching) settleSoon()
        }
        offs += transport.onIncoming { a -> stopFetching(); scope.launch { runCatching { onArriving(a) }.onFailure { onWarn("a message on its way", it) } } }
        offs += transport.onOnline { everOnline = true; fetching = true; runCatching { onSync() }; settleSoon(); scope.launch { whenOnline() } }
        offs += transport.onPeerGone { t -> scope.launch { friends.markOffline(t); greeted.remove(t); changed() } }
        if (transport.isOnline) scope.launch { whenOnline() }
    }

    fun close() { offs.forEach { it() }; offs.clear(); scope.cancel(); friends.close() }

    private suspend fun whenOnline() {
        friends.refreshCode()
        for (c in peers.contacts()) sendHelloTo(str(c, "publickey") ?: continue)
        flushOutbox()
        active?.let { runCatching { askMissingFiles(it) }.onFailure { e -> onWarn("asking for missing files", e) } }
        changed()
    }

    // ---------- account values ----------

    var nickname: String
        get() = kv.get("nickname") ?: ""
        set(v) { kv.set("nickname", sanitizeNickname(v).take(40)); changed() }

    val hasNickname get() = nickname.isNotEmpty()

    // ---------- what the screen reads ----------

    suspend fun contacts(): List<JsonObject> { ensurePinned(); return peers.contacts() }

    /** Is it the Dotrino account (the fixed contact)? */
    fun isPinned(pubkey: String?) = friends.isPinned(pubkey)

    /**
     * Dotrino is always among the contacts. If it was removed (here, or in another app that shares
     * the book), it comes back — kept under the key its card brings, if it already arrived, so that
     * contact and card are the same record.
     */
    private suspend fun ensurePinned() {
        if (peers.contacts().any { isPinned(str(it, "publickey")) }) return
        val key = peers.all().values.mapNotNull { it["card"] as? JsonObject }.firstOrNull { isPinned(str(it, "profileId")) }?.let { str(it, "profileId") } ?: pinnedAccount
        peers.addContact(key, nickname = "Dotrino")
    }

    /** Block or unblock someone: private, in the address book (travels to the vault), never published. Not Dotrino. */
    suspend fun setBlocked(pubkey: String, blocked: Boolean) {
        if (isPinned(pubkey)) throw EngineError("the Dotrino account cannot be blocked", "pinned-contact")
        withContext(engine) { friends.setBlocked(pubkey, blocked) }
    }
    suspend fun isBlocked(pubkey: String): Boolean = friends.isBlocked(pubkey)

    /** Whether there is any device to write to (Dotrino has none until it writes first). */
    suspend fun canWrite(pubkey: String): Boolean = ownDevice(pubkey) != null || friends.recipientsOf(pubkey).isNotEmpty()

    fun isOnline(pubkey: String) = friends.isOnline(pubkey)

    fun thread(pubkey: String): List<JsonObject> = threads.list(pubkey).sortedBy { long(it, "ts") ?: 0 }

    /** Is there anything unread (a message of a chat in the list, or a request)? For the account's circle in the bar. */
    suspend fun anythingUnread(): Boolean = withContext(engine) {
        requests().any { it.dir == "in" } ||
            (contacts().mapNotNull { str(it, "publickey") } + ownDevices().map { it.pub } + chats().mapNotNull { str(it, "publickey") }).any { unread(it) > 0 }
    }
    /**
     * THE FIRST UNREAD, as the PWA (`firstUnreadOf`): only what came AFTER the last message read or
     * sent. It was the first one without `_read` in the whole thread, and an old one that arrived
     * unmarked (from the backup, from another device) put «New» and the scroll far back.
     */
    fun firstUnread(pubkey: String): String? {
        val th = thread(pubkey)
        var i = th.size
        while (i > 0 && str(th[i - 1], "dir") == "in" && (th[i - 1]["_read"] as? JsonPrimitive)?.content != "true") i--
        return if (i < th.size) str(th[i], "id")?.ifEmpty { null } else null
    }

    fun unread(pubkey: String) = threads.list(pubkey).count { str(it, "dir") == "in" && (it["_read"] as? JsonPrimitive)?.content != "true" }

    /** The friend requests, both ways (the inbox of [Friends]). */
    fun requests(): List<Friends.Request> = friends.requests()

    /** Asks the proxy for a code; renews it before it expires ([Friends.refreshCode]). */
    suspend fun refreshPairingCode() = friends.refreshCode()

    /** Accept a request: now we are contacts on both sides. No message enters any chat. */
    suspend fun acceptRequest(pubkey: String) { friends.accept(pubkey); runCatching { onRead() } }

    /** Dismiss an incoming request, or cancel one I sent. The other side is not told. */
    suspend fun dismissRequest(pubkey: String, dir: String) { friends.dismiss(pubkey, dir); runCatching { onRead() } }

    // ---------- my other devices (the record's) ----------

    /**
     * MY OTHER DEVICES: the members of the record ([Friends.ownDevices]). Each one is a thread, without
     * any friend request: the record already says they are mine. A console of my PC writes here
     * (`dotrino-terminal send`), and what I answer it reads with `dotrino-terminal inbox`.
     */
    suspend fun ownDevices(): List<Friends.OwnDevice> = friends.ownDevices()
    /** The device of a thread: of its own, or of the person who writes through it ([chats]). */
    suspend fun ownDevice(pubkey: String?): Friends.OwnDevice? = friends.ownDevice(pubkey?.let { deviceOf(it) })

    /**
     * ONE THREAD PER PERSON IN A DEVICE OF MINE (dueño, 2026-12-11: «mejor que se cree un chat»): the
     * WhatsApp agent is a device of the account that speaks for many people, and each message of its
     * says whose it is (`chat: { id, title }`). The thread's key is `<device key>#<chat id>`, the same
     * as in the PWA (src/utils/chat.js): the history travels between them in the backup.
     */
    suspend fun chats(): List<JsonObject> = (threads.threads().filter { threads.list(it).isNotEmpty() } + marks.waitingChats().filter { waitingFor(it).isNotEmpty() }).distinct()
        .filter { chatIdOf(it) != null && ownDevice(it) != null }
        .map { buildJsonObject { put("publickey", it); put("nickname", chatTitle(it)) } }

    /** The title of a chat: the one of the last message that brought it. */
    fun chatTitle(key: String): String = thread(key).lastOrNull { str(it, "chat") != null }?.let { str(it, "chat") } ?: chatIdOf(key) ?: ""

    /** The `chat` that goes on the wire with what is written in the thread [key]; null in an ordinary one. */
    private fun chatOf(key: String): JsonObject? = chatIdOf(key)?.let { id -> buildJsonObject { put("id", id); put("title", chatTitle(key)) } }

    /** The file kept for message [id] (null if none arrived, or files are not kept). */
    fun mediaFile(id: String): java.io.File? = mediaDir?.let { java.io.File(it, safeName(id)) }?.takeIf { it.isFile }

    private fun safeName(id: String) = id.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    // ---------- sending ----------

    /** Seal to a contact, to every device of their account ([Friends.send]); to one of my devices, to its record key. */
    private suspend fun sendToContact(pubkey: String, payload: JsonObject, quiet: Boolean = false) =
        if (ownDevice(pubkey) != null) friends.sendOwn(deviceOf(pubkey), payload, quiet) else friends.send(pubkey, payload, quiet)

    /**
     * [re]: the message this one answers («Responder», dueño 2026-12-06). It travels as `re: <mid>`:
     * the PC's console that sent that message gets the answer typed in (dotrino-terminal).
     */
    suspend fun sendDM(pubkey: String, text: String, re: String? = null): Unit = withContext(engine) {
        val t = sanitizeMessage(text)
        if (t.isEmpty()) return@withContext
        if (ownDevice(pubkey) == null) {
            if (peers.get(pubkey)?.let { (it["isContact"] as? JsonPrimitive)?.content == "true" } != true) throw EngineError("not a contact", "not-contact")
            if (friends.recipientsOf(pubkey).isEmpty()) throw EngineError("no device of this account is known yet", "no-devices")
        }
        val entry = buildJsonObject { put("id", UUID.randomUUID().toString()); put("dir", "out"); put("text", t); put("ts", now()); put("pending", true); re?.let { put("re", it) } }
        threads.put(pubkey, entry)
        changed()
        deliver(buildJsonObject { put("pubkey", pubkey); put("entryId", str(entry, "id")!!); put("text", t); put("ts", long(entry, "ts")!!); re?.let { put("re", it) } })
        copyToOwn(pubkey, buildJsonObject { put("mid", str(entry, "id")!!); put("text", t); put("ts", long(entry, "ts")!!); re?.let { put("re", it) } })
    }

    /**
     * MANDAR UN ARCHIVO (dueño, 2026-12-21: «que al messenger se pueda adjuntar contenido»), like the
     * PWA's `sendFile`: the file goes AS IS, with what is typed as its caption ([caption]). It is kept
     * on this device first (the chat shows it, and [giveFile] can give it later); the outbox keeps only
     * the message id and reads the bytes again on each try. Up to [FILE_GIVE_MAX_BYTES]: the transport
     * carries up to 25 MB live, and a bigger one would not fit in memory as base64 on a phone.
     */
    suspend fun sendFile(pubkey: String, name: String, mime: String, bytes: ByteArray, caption: String = "", re: String? = null): Unit = withContext(engine) {
        if (bytes.isEmpty()) throw EngineError("the file is empty", "file-empty")
        if (bytes.size > FILE_GIVE_MAX_BYTES) throw EngineError("the file is ${bytes.size} bytes: up to $FILE_GIVE_MAX_BYTES go", "file-too-big")
        if (ownDevice(pubkey) == null) {
            if (peers.get(pubkey)?.let { (it["isContact"] as? JsonPrimitive)?.content == "true" } != true) throw EngineError("not a contact", "not-contact")
            if (friends.recipientsOf(pubkey).isEmpty()) throw EngineError("no device of this account is known yet", "no-devices")
        }
        val id = UUID.randomUUID().toString()
        val media = keepFile(id, wireFile(name, mime, bytes)) ?: throw EngineError("this device has no place for files", "no-media-dir")
        val t = sanitizeMessage(caption)
        val ts = now()
        threads.put(pubkey, buildJsonObject { put("id", id); put("dir", "out"); put("text", t); put("ts", ts); put("pending", true); put("media", media); re?.let { put("re", it) } })
        changed()
        deliver(buildJsonObject { put("pubkey", pubkey); put("entryId", id); put("text", t); put("ts", ts); put("file", true); re?.let { put("re", it) } })
        val file = fileOf(pubkey, id) ?: return@withContext
        copyToOwn(pubkey, buildJsonObject { put("mid", id); put("text", t); put("ts", ts); put("file", file); re?.let { put("re", it) } })
    }

    private fun wireFile(name: String, mime: String, bytes: ByteArray) = buildJsonObject {
        put("name", name); put("mime", mime); put("size", bytes.size); put("data", java.util.Base64.getEncoder().encodeToString(bytes))
    }

    /** The file of my message [id] in [pubkey]'s chat as it travels, read again from this device. */
    private fun fileOf(pubkey: String, id: String): JsonObject? {
        val entry = threads.list(pubkey).firstOrNull { str(it, "id") == id } ?: return null
        val media = entry["media"] as? JsonObject ?: return null
        val f = mediaFile(id) ?: return null
        return wireFile(str(media, "name") ?: "archivo", str(media, "mime") ?: "application/octet-stream", f.readBytes())
    }

    /**
     * A COPY TO MY OTHER DEVICES of what I send a friend (dueño, 2026-12-05: «un mensaje mío no me
     * llegó a mí mismo en otro dispositivo»): sealed to each device of the record, without ringing;
     * live if it is connected, else in the 24 h queue. The other one puts it in the chat as mine
     * (`DM_COPY`). Not for my own devices: that conversation is already between them. What I write in a
     * person's chat ([chats]) does go to the others; the device that speaks for them already got it.
     */
    private suspend fun copyToOwn(pubkey: String, msg: JsonObject) {
        val chat = chatOf(pubkey)
        if (chat == null && ownDevice(pubkey) != null) return
        val to = deviceOf(pubkey)
        val payload = JsonObject(msg + mapOf("type" to JsonPrimitive("DM_COPY"), "to" to JsonPrimitive(to)) + (chat?.let { mapOf("chat" to it) } ?: emptyMap()))
        for (d in runCatching { friends.ownDevices() }.getOrElse { onWarn("could not read my devices", it); emptyList() }) {
            if (d.pub == to) continue
            runCatching { friends.sendOwn(d.pub, payload, true) }.onFailure { onWarn("copy to my device ${d.label ?: d.pub.take(8)}", it) }
        }
    }

    private suspend fun deliver(item: JsonObject): Boolean {
        val pubkey = str(item, "pubkey")!!; val id = str(item, "entryId")!!
        // A file is read again from this device on each try: the outbox does not keep the bytes. One
        // that is no longer here cannot go, and retrying would not bring it back: it is said and dropped.
        val file = if ((item["file"] as? JsonPrimitive)?.content == "true") fileOf(pubkey, id) else null
        if ((item["file"] as? JsonPrimitive)?.content == "true" && file == null) { onWarn("the file of $id is no longer on this device: not sent", null); return false }
        return try {
            sendToContact(pubkey, buildJsonObject { put("type", "DM"); put("text", str(item, "text")!!); put("ts", long(item, "ts")!!); put("mid", id); file?.let { put("file", it) }; str(item, "re")?.let { put("re", it) }; chatOf(pubkey)?.let { put("chat", it) } })
            update(pubkey, id) { it + ("pending" to JsonPrimitive(false)) }
            true
        } catch (e: Exception) {
            onWarn("DM could not be sent, will retry", e)
            if (outbox.none { str(it, "entryId") == id }) outbox.add(item)
            false
        }
    }

    private suspend fun flushOutbox() {
        if (outbox.isEmpty()) return
        val pending = outbox.toList(); outbox.clear()
        for (item in pending) deliver(item)
    }

    private fun update(pubkey: String, id: String, f: (JsonObject) -> Map<String, JsonElement>) {
        val e = threads.list(pubkey).firstOrNull { str(it, "id") == id } ?: return
        threads.put(pubkey, JsonObject(f(e)))
        changed()
    }

    /** Marks what I received from [pubkey] as read. */
    suspend fun markRead(pubkey: String): Unit = withContext(engine) {
        val ids = readIn(pubkey) { true }
        changed()
        if (ids.isEmpty()) return@withContext
        runCatching { onRead() }
        tellRead(pubkey, ids)
    }

    /** Marks as read what [which] picks among the received messages of [pubkey]; their ids. */
    private fun readIn(pubkey: String, which: (String) -> Boolean): List<String> = threads.list(pubkey).mapNotNull { e ->
        val id = str(e, "id") ?: return@mapNotNull null
        if (str(e, "dir") != "in" || (e["_read"] as? JsonPrimitive)?.content == "true" || !which(id)) return@mapNotNull null
        threads.put(pubkey, JsonObject(e + ("_read" to JsonPrimitive(true))))
        id
    }

    /**
     * READ HERE, READ ON MY OTHER DEVICES (dueño, 2026-12-24: ghost notices). The vault backup compares
     * id and date, and reading changes neither: a phone kept the notice of what was already read on the
     * PC. Each device of the record is told (`DM_READ`), without ringing.
     */
    private suspend fun tellRead(pubkey: String, ids: List<String>) {
        val msg = buildJsonObject { put("type", "DM_READ"); put("to", pubkey); put("ids", JsonArray(ids.takeLast(200).map { JsonPrimitive(it) })) }
        for (d in runCatching { friends.ownDevices() }.getOrElse { onWarn("could not read my devices", it); emptyList() })
            runCatching { friends.sendOwn(d.pub, msg, true) }.onFailure { onWarn("could not tell ${d.label ?: d.pub.take(8)} what was read", it) }
    }

    /** What I read on another device of mine: read here too. */
    private fun onReadElsewhere(m: SealedSession.Message) {
        val to = str(m.payload, "to") ?: return
        val ids = (m.payload["ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.takeLast(200).toSet()
        val here = threads.list(to).mapNotNull { str(it, "id") }.toSet()
        // Read there before it came down here: nothing is missing, and when it lands it is born read.
        for (id in ids.filter { it !in here }.takeLast(READ_AHEAD)) { marks.expect(to, id); marks.arrived(to, id) }
        readIn(to) { it in ids }
        changed()
        runCatching { onRead() }
    }

    /** Say hello to a contact: presence (token, nickname, card). Queued quietly if offline. */
    suspend fun sendHelloTo(pubkey: String): Unit = withContext(engine) {
        // An account with no known device (Dotrino before it writes) has nobody to greet.
        if (friends.recipientsOf(pubkey).isEmpty()) return@withContext
        runCatching { sendToContact(pubkey, JsonObject(friends.me() + ("type" to JsonPrimitive("HELLO"))), quiet = true) }
            .onFailure { onWarn("hello", it) }
    }

    private fun markOnline(pubkey: String, token: String) = friends.markOnline(pubkey, token)

    // ---------- receiving ----------

    private suspend fun handle(m: SealedSession.Message) {
        val type = str(m.payload, "type") ?: return
        ensurePinned()   // Dotrino has to be a contact BEFORE its first message is judged
        // Sealed, authenticated, nobody blocked, and the friend requests: [Friends].
        val r = friends.receive(m) ?: return
        if (r.handled) return
        // One of MY devices (the record says so): a thread of its own, no friendship involved.
        r.who.own?.let { own ->
            when (type) {
                "DM" -> {
                    val raw = m.payload["chat"]
                    val chat = readChat(raw)
                    when {
                        chat != null -> onDM(m, chatKey(own.pub, chat.id), chat.title, chat.title)
                        raw == null -> onDM(m, own.pub, own.label ?: own.pub.take(8))
                        // Not into the device's thread: it would be read as if the device had said it.
                        else -> onWarn("a chat that could not be read: message dropped", null)
                    }
                }
                "DM_ACK" -> onAck(m)
                "DM_COPY" -> onCopy(m)
                "DM_READ" -> onReadElsewhere(m)
                // My device asks for a file it does not have: from any chat of mine.
                FILE_ASK -> str(m.payload, "id")?.let { id -> giveFile(id, threads.threads()) { friends.sendOwn(own.pub, it, true) } }
                FILE_GIVE -> takeFile(m, threads.threads())
            }
            return
        }
        // From here on, only contacts. A stranger's message goes nowhere.
        val c = r.who.contact ?: return
        when (type) {
            "HELLO" -> onHello(m, r.who)
            "DM" -> onDM(m, str(c, "publickey")!!, str(c, "nickname") ?: str(c, "publickey")!!.take(8))
            "DM_ACK" -> onAck(m)
            // A contact asks only for what is in ITS chat, and what it gives goes only there.
            FILE_ASK -> str(m.payload, "id")?.let { id -> val pk = str(c, "publickey")!!; giveFile(id, listOf(pk)) { sendToContact(pk, it, quiet = true) } }
            FILE_GIVE -> takeFile(m, listOf(str(c, "publickey")!!))
            "RATING_QUERY" -> onRatingQuery(m, c)
            "RATING_REPLY" -> onRatingReply(m)        }
    }

    private suspend fun onHello(m: SealedSession.Message, who: Friends.Who) {
        friends.noteProfile(who.pubkey, m.payload)
        val c = friends.upgradeToAccount(who, m.payload) ?: return
        val pk = str(c, "publickey")!!
        val patch = mutableMapOf<String, String?>()
        m.fromToken?.let { patch["lastToken"] = it }
        if (str(c, "nickname").isNullOrEmpty()) sanitizeNickname(str(m.payload, "nickname")).takeIf { it.isNotEmpty() }?.let { patch["nickname"] = it }
        if (patch.isNotEmpty()) peers.updateContact(pk, patch)
        m.fromToken?.let { t ->
            markOnline(pk, t)
            flushOutbox()
            if (greeted.add(t)) sendHelloTo(pk)   // reply ONCE per token (anti-storm)
        }
        changed()
    }

    private fun onAck(m: SealedSession.Message) {
        str(m.payload, "id")?.let { id -> threads.threads().forEach { pk -> update(pk, id) { e -> e + ("pending" to JsonPrimitive(false)) } } }
    }

    /**
     * A file in a DM: `{ name, mime, data }`, the bytes as base64 (dotrino-native turns the binary
     * package into that). Kept AS IS, in [mediaDir]; the thread only gets its name, type and size.
     */
    private fun keepFile(mid: String, raw: JsonObject?): JsonObject? {
        val dir = mediaDir ?: return null
        val data = str(raw, "data") ?: return null
        val bytes = try { java.util.Base64.getDecoder().decode(data) } catch (e: IllegalArgumentException) { onWarn("a file that is not base64 — dropped", e); return null }
        if (bytes.isEmpty()) return null
        val mime = str(raw, "mime")?.lowercase()?.takeIf { Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(it) } ?: "application/octet-stream"
        val name = (str(raw, "name") ?: "").split('/', '\\').last().replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().take(200).ifEmpty { "archivo" }
        // INCOMPLETE (dueño, 2026-12-18: «llegan archivos que no se abren, si están incompletos debería
        // mostrarlo»): the sender says how many bytes it has (`size`); if others arrived, what came is
        // kept and the chat says so (`of`). Without `size` (an old sender) there is nothing to compare.
        val declared = long(raw, "size")?.takeIf { it > 0 && it != bytes.size.toLong() }
        dir.mkdirs()
        java.io.File(dir, safeName(mid)).writeBytes(bytes)
        return buildJsonObject { put("name", name); put("mime", mime); put("size", bytes.size); declared?.let { put("of", it) } }
    }

    // ---------- a file that is not on this device is asked for ----------

    /**
     * LO QUE NO ESTÁ SE PIDE (dueño, 2026-12-18: «¿por qué no intenta descargar?»). The history of
     * the account travels between its devices by the vault backup, and the backup does not carry the
     * bytes: a video that reached the phone was, on the tablet, a message with «this file is not on
     * this device» and nothing more. And the account's CDN keeps up to 512 KB, so a video is not there
     * either. Now the open chat asks, by the message id, my other devices (the PC's agent among them)
     * and, if it is a contact's chat, that contact: whoever has the bytes gives them ([giveFile]), and
     * they go into the message that was waiting ([takeFile]). Once every [FILE_ASK_AGAIN_MS] per file.
     */
    private val fileAsks = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** A file of message [id] was asked for a moment ago: the chat says «asking» instead of «missing». */
    fun askingFile(id: String): Boolean = fileAsks[id]?.let { now() - it < FILE_ASK_SHOW_MS } == true

    private fun wantsFile(e: JsonObject): Boolean {
        val id = str(e, "id") ?: return false
        val media = e["media"] as? JsonObject ?: return false
        return mediaFile(id) == null || media["of"] != null
    }

    suspend fun askMissingFiles(pk: String): Unit = withContext(engine) {
        if (mediaDir == null) return@withContext
        val t = now()
        val ids = threads.list(pk).filter { wantsFile(it) }.mapNotNull { str(it, "id") }
            .filter { id -> fileAsks[id]?.let { t - it < FILE_ASK_AGAIN_MS } != true }
        if (ids.isEmpty()) return@withContext
        ids.forEach { fileAsks[it] = t }
        changed()
        val own = runCatching { friends.ownDevices() }.getOrElse { onWarn("could not read my devices", it); emptyList() }
        val toContact = ownDevice(pk) == null && chatOf(pk) == null
        for (id in ids) {
            val ask = buildJsonObject { put("type", FILE_ASK); put("id", id) }
            for (d in own) runCatching { friends.sendOwn(d.pub, ask, true) }.onFailure { onWarn("file ask to ${d.label ?: d.pub.take(8)}", it) }
            if (toContact) runCatching { sendToContact(pk, ask, quiet = true) }.onFailure { onWarn("file ask to the contact", it) }
        }
        // When the wait is over the chat stops saying «asking»: it says the file is not here.
        scope.launch { delay(FILE_ASK_SHOW_MS + 500); changed() }
    }

    /**
     * Someone asks for the file of message [id]: if it is in one of [pks]'s chats and whole on this
     * device, it goes back with [reply]. Up to [FILE_GIVE_MAX_BYTES]: a bigger one would not fit in memory
     * as base64 on a phone (a 40 MB one already took Android down).
     */
    private suspend fun giveFile(id: String, pks: List<String>, reply: suspend (JsonObject) -> Unit) {
        if (id.isEmpty() || id.length > 64) return
        val entry = pks.firstNotNullOfOrNull { pk -> threads.list(pk).firstOrNull { str(it, "id") == id } } ?: return
        val media = entry["media"] as? JsonObject ?: return
        if (media["of"] != null) return
        val f = mediaFile(id) ?: return
        if (f.length() > FILE_GIVE_MAX_BYTES) { onWarn("asked for a file of ${f.length()} bytes: too big to give", null); return }
        val bytes = f.readBytes()
        runCatching {
            reply(buildJsonObject {
                put("type", FILE_GIVE); put("id", id)
                put("file", buildJsonObject {
                    put("name", str(media, "name") ?: "archivo"); put("mime", str(media, "mime") ?: "application/octet-stream")
                    put("size", bytes.size); put("data", java.util.Base64.getEncoder().encodeToString(bytes))
                })
            })
        }.onFailure { onWarn("could not give the file $id", it) }
    }

    /** The file of a message that was waiting for it: only into one of [pks]'s chats, only if it is missing here. */
    private fun takeFile(m: SealedSession.Message, pks: List<String>) {
        val id = str(m.payload, "id") ?: return
        val file = m.payload["file"] as? JsonObject ?: return
        val pk = pks.firstOrNull { pk -> threads.list(pk).any { str(it, "id") == id && wantsFile(it) } } ?: return
        keepLateFile(pk, id, file)
        fileAsks.remove(id)
        changed()
    }

    /**
     * EL MENSAJE YA ESTÁ, PERO SU ARCHIVO NO (dueño, 2026-12-06: «si un video llega a un dispositivo
     * ya no llega a otro»). El historial se reconcilia entre los aparatos de la cuenta por el respaldo
     * de la bóveda, y el respaldo no lleva los bytes: si el teléfono recibió el video primero, a la
     * tablet le llegaba la entrada por el respaldo y, cuando llegaba el video, se descartaba como
     * repetido. Ahora, si el archivo no está en este aparato, se guarda y se apunta en la entrada.
     */
    private fun keepLateFile(pk: String, mid: String, file: JsonObject) {
        // One that arrived incomplete is replaced by the new copy (the sender resent it).
        val had = threads.list(pk).firstOrNull { str(it, "id") == mid }?.get("media") as? JsonObject
        if (mediaFile(mid) != null && had?.get("of") == null) return
        val media = keepFile(mid, file) ?: return
        update(pk, mid) { e -> e + ("media" to media) }
    }

    /**
     * What I sent a friend from another device of mine ([copyToOwn]): into their chat as mine and
     * already delivered. Only for a contact of my book; a repeat (queue + live, or the backup) once.
     */
    private suspend fun onCopy(m: SealedSession.Message) {
        val to = str(m.payload, "to") ?: return
        val raw = m.payload["chat"]
        val chat = readChat(raw)
        if (raw != null && chat == null) return
        if (chat != null) { if (friends.ownDevice(to) == null) return }
        else if (peers.get(to)?.let { (it["isContact"] as? JsonPrimitive)?.content == "true" } != true) return
        val pk = chat?.let { chatKey(to, it.id) } ?: to
        val mid = str(m.payload, "mid") ?: return
        val file = m.payload["file"] as? JsonObject
        if (threads.list(pk).any { str(it, "id") == mid }) { if (file != null) { keepLateFile(pk, mid, file); landed(pk) }; return }
        val clean = sanitizeMessage(str(m.payload, "text") ?: if (file != null) "" else return)
        val media = keepFile(mid, file)
        if (clean.isEmpty() && media == null) return
        threads.put(pk, buildJsonObject {
            put("id", mid); put("dir", "out"); put("text", clean); put("ts", long(m.payload, "ts") ?: now())
            media?.let { put("media", it) }
            str(m.payload, "re")?.takeIf { it.length <= 64 }?.let { put("re", it) }
            chat?.let { put("chat", it.title) }
            put("rx", now())
        })
        if (file != null) landed(pk)
        changed()
    }

    private suspend fun onDM(m: SealedSession.Message, pk: String, nickname: String, chat: String? = null) {
        val file = m.payload["file"] as? JsonObject
        val text = str(m.payload, "text") ?: if (file != null) "" else return
        val clean = sanitizeMessage(text)
        val mid = str(m.payload, "mid") ?: UUID.randomUUID().toString()
        val ts = long(m.payload, "ts") ?: now()
        val re = str(m.payload, "re")?.takeIf { it.length <= 64 }
        // Where it comes from (a console of my PC, `ctx.title`): shown above the bubble.
        val from = (m.payload["ctx"] as? JsonObject)?.let { str(it, "title") }?.replace(Regex("[\\u0000-\\u001f\\u007f]"), "")?.trim()?.take(80)?.ifEmpty { null }
        // The same message can arrive twice (offline queue + live): once is enough.
        if (threads.list(pk).none { str(it, "id") == mid }) {
            val read = active == pk || marks.hasArrived(pk, mid)   // on screen, or read already on another device of mine
            val media = keepFile(mid, file)
            if (clean.isEmpty() && media == null) return
            threads.put(pk, buildJsonObject {
                put("id", mid); put("dir", "in"); put("text", clean); put("ts", ts); put("queued", m.queued)
                m.queuedAt?.let { put("queuedAt", it) }
                media?.let { put("media", it) }
                re?.let { put("re", it) }
                from?.let { put("from", it) }
                chat?.let { put("chat", it) }
                if (read) put("_read", true)
                put("rx", now())
            })
            if (file != null) landed(pk)
            arrivals.announce()
            marks.arrived(pk, mid)
            changed()
            if (!read) onNotice(Notice("message", mid, pk, nickname, clean.ifEmpty { str(media, "name") ?: "" }))
        } else if (file != null) { keepLateFile(pk, mid, file); landed(pk) }
        m.fromToken?.let { markOnline(pk, it) }
        runCatching { sendToContact(pk, buildJsonObject { put("type", "DM_ACK"); put("id", mid) }, quiet = true) }.onFailure { onWarn("ack", it) }
    }

    // ---------- ratings ----------

    private suspend fun isVouched(pubkey: String) = runCatching { (reputation?.aggregateTrust(pubkey)?.trustedCount ?: 0) > 0 }.getOrDefault(false)

    /** My rating of a contact: signed and published per axis; `confianza` also in my web of trust. */
    suspend fun rate(pubkey: String, indicators: Map<String, Int>): Unit = withContext(engine) {
        val r = reputation ?: throw EngineError("no reputation registry", "no-reputation")
        r.rate(pubkey, indicators)
        changed()
    }

    /** What I rated [pubkey] before, merged per axis (empty = nothing, or no registry). */
    suspend fun myIndicatorsFor(pubkey: String): Map<String, Double> = reputation?.myIndicatorsFor(pubkey) ?: emptyMap()

    /** Ask my online contacts what they know of [subject] (sealed: it reveals my network). */
    suspend fun askRatingsAbout(subject: String): Unit = withContext(engine) {
        val qid = UUID.randomUUID().toString()
        for (c in peers.contacts()) {
            val pk = str(c, "publickey") ?: continue
            if (pk == subject || !isOnline(pk)) continue
            runCatching { sendToContact(pk, buildJsonObject { put("type", "RATING_QUERY"); put("queryId", qid); put("subject", subject) }) }
        }
    }

    private suspend fun onRatingQuery(m: SealedSession.Message, c: JsonObject) {
        val subject = str(m.payload, "subject") ?: return
        val qid = str(m.payload, "queryId") ?: return
        val pk = str(c, "publickey")!!
        peers.recordQuery(pk, subject)
        val (mine, endorsements) = peers.ratingsFor(subject)
        sendToContact(pk, buildJsonObject {
            put("type", "RATING_REPLY"); put("queryId", qid); put("subject", subject)
            put("mine", mine ?: kotlinx.serialization.json.JsonNull); put("endorsements", JsonArray(endorsements))
        })
    }

    private suspend fun onRatingReply(m: SealedSession.Message) {
        val subject = str(m.payload, "subject") ?: return
        val list = mutableListOf<JsonObject>()
        (m.payload["mine"] as? JsonObject)?.let(list::add)
        (m.payload["endorsements"] as? JsonArray).orEmpty().mapNotNullTo(list) { it as? JsonObject }
        if (list.isNotEmpty()) peers.mergeEndorsements(subject, list)
        changed()
    }

    // ---------- json ----------

    private fun str(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun long(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.longOrNull
}
