package com.dotrino.messenger

import android.content.Context
import com.dotrino.sdk.Kv
import com.dotrino.messenger.engine.MessengerEngine
import com.dotrino.sdk.SessionTransport
import com.dotrino.messenger.engine.MessengerThreads
import com.dotrino.sdk.VaultBackup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import com.dotrino.sdk.DotrinoStore
import com.dotrino.sdk.PhoneIdentity
import com.dotrino.sdk.Profile
import com.dotrino.sdk.Reputation
import com.dotrino.sdk.SealedSession
import com.dotrino.sdk.webrtc.WebRtcDirect
import com.dotrino.sdk.BluetoothDirect
import com.dotrino.sdk.DirectLadder

/**
 * The messenger of this process: ONE per app, not per screen (turning the phone must not
 * reconnect). Built from the phone's profile (the identity app), the same address book as every
 * Dotrino app, and the history of THIS account (`messenger.<pid>`: another account on the same
 * phone has its own).
 */
object Messenger {
    /** Federated proxies: the home one first; the session moves to the next after failures. */
    val PROXIES = listOf("wss://proxy.dotrino.com", "wss://proxy2.dotrino.com")

    @Volatile var engine: MessengerEngine? = null; private set
    @Volatile var session: SealedSession? = null; private set
    @Volatile var profile: Profile? = null; private set
    /**
     * The name of the account running here when it is NOT the phone's active one (opened by a notice
     * of it): the notices say which account they are from. Null with the active one.
     */
    @Volatile var otherAccount: String? = null; private set
    /**
     * THE BLUETOOTH of the transport (step 3, after direct WebRTC) and of «Nearby». It is on only
     * while the app is on screen and has the permission ([MainActivity] starts and stops it): on,
     * the phone tells whoever is near that a Dotrino device is there.
     */
    @Volatile var bluetooth: BluetoothDirect? = null; private set
    private var identity: PhoneIdentity? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var backupJob: Job? = null

    /** The backup's state, for the screen: null = not paired (nothing to say), else the last error. */
    @Volatile var backupError: String? = null; private set

    /** Why it could not start: `no-identity-app`, `no-profile`, `no-profile-keys`, or a message. */
    class BootError(message: String, val code: String) : Exception(message)

    // ONE boot at a time. `onCreate` and `onResume` both ask for it, and the first had not
    // finished when the second arrived: two sessions came up, each with its own token, and
    // what reached the one nobody listened to was lost.
    private val bootLock = kotlinx.coroutines.sync.Mutex()

    private fun identity(ctx: Context) = identity ?: PhoneIdentity(ctx.applicationContext).also { identity = it }

    /** The accounts of this phone. */
    suspend fun accounts(ctx: Context) = identity(ctx).profiles()

    /**
     * Starts (once). Throws [BootError] with a code the screen turns into words.
     *
     * [account]: which of the phone's accounts; null = the active one. It opens ONLY HERE (dueño,
     * 2026-12-11: «ojo con la separación de perfiles por servicios»): the phone's active account, the
     * one Terminal, Passwords and the rest use, is not touched. Once running, it stays with the one
     * it started with: another one is another process ([DotrinoApps.restart]).
     */
    suspend fun boot(context: Context, account: String? = null): MessengerEngine = bootLock.withLock { bootOnce(context, account) }

    private suspend fun bootOnce(context: Context, account: String?): MessengerEngine {
        engine?.let { return it }
        val ctx = context.applicationContext
        val id = identity(ctx)
        val p = try { id.profile(account) } catch (e: Profile.ProfileError) { throw BootError(e.message ?: e.code, e.code) }
        val s = SealedSession(PROXIES, p, "messenger")
        // THE ACCOUNT'S CDN ON DISK (dueño, 2026-12-15): what arrives here also for my other devices
        // stays 7 days after closing the app, per profile, and they get it when they ask.
        s.keepCdnIn(java.io.File(ctx.filesDir, "cdn/" + (p.pid ?: "default").lowercase().replace(Regex("[^a-z0-9-]"), "-")))
        val bt = bluetooth ?: BluetoothDirect(ctx).also { bluetooth = it }
        s.useDirect(DirectLadder(WebRtcDirect(ctx).apply { onWarn = { w, e -> android.util.Log.w("messenger", "webrtc: $w", e) } }, bt))
        s.onWarn = { w, e -> android.util.Log.w("messenger", w, e) }
        // THE PROFILE'S TRANSPORT (dotrino-native 0.61.0): its TURN for the direct road, and its
        // mailbox for what passes 768 KB with no direct channel (the proxy no longer carries it).
        s.useProfileTransport()
        // THE SIGNALS OVER THE LOCAL NETWORK (dotrino-native 0.66.0): with another device of the
        // acta on this network, WebRTC is negotiated by UDP and not through the proxy.
        s.useLanSignals {
            val wifi = ctx.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val lock = wifi.createMulticastLock("dotrino-lan").apply { setReferenceCounted(false); acquire() }
            ({ lock.release() })
        }
        val peers = id.peerBook(p)
        val prefs = ctx.getSharedPreferences("messenger." + (p.pid ?: "default"), Context.MODE_PRIVATE)
        val kv = object : Kv {
            override fun get(key: String) = prefs.getString(key, null)
            override fun set(key: String, value: String?) { prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply() }
        }
        val store = DotrinoStore(ctx, "messenger-" + (p.pid ?: "default").lowercase().replace(Regex("[^a-z0-9-]"), "-"))
        // THE BACKUP IN THE VAULT (when this phone is paired): the history reaches the PWA of the
        // same account and back. Only the messenger's threads: the contacts' keys.
        val backup = p.vault?.let { VaultBackup(p, store) { k -> k.startsWith("{") } }
        // THE CONTACT BOOK too: the same contacts on every device of the profile (`identity.peers`).
        val peersBackup = p.vault?.let { com.dotrino.sdk.PeerBookBackup(p, peers) }
        var engineRef: MessengerEngine? = null
        fun syncSoon(wait: Long) {
            if (backup == null) return
            backupJob?.cancel()
            backupJob = scope.launch {
                delay(wait)
                try {
                    val r = backup.sync()
                    val contacts = peersBackup?.sync() ?: 0
                    backupError = null
                    if (r.changed.isNotEmpty() || contacts > 0) engineRef?.onChange?.invoke()
                } catch (e: Exception) { backupError = (e as? VaultBackup.BackupError)?.code ?: e.message; android.util.Log.w("messenger", "vault backup", e) }
            }
        }
        // A contact added, removed or renamed here goes to the vault right away, not at the next round.
        if (peersBackup != null) peers.onChange = { syncSoon(1_500) }
        otherAccount = if (account == null) null else id.profiles().firstOrNull { it.id == account && !it.current }?.let { it.name ?: it.id }
        val e = MessengerEngine(
            SessionTransport(s), p, peers,
            MessengerThreads(store) { syncSoon(1_500) },
            kv, BuildConfig.VERSION_NAME, Reputation(p, peers),
            // Per profile, like the store: the files another device of mine (or a friend) sent.
            mediaDir = java.io.File(ctx.filesDir, "media/" + (p.pid ?: "default").lowercase().replace(Regex("[^a-z0-9-]"), "-")),
        )
        engineRef = e
        // YOUR NAME IS THE PROFILE'S: without a nickname of its own yet, the messenger takes the
        // profile's name instead of asking for one (the person already said what to be called).
        if (!e.hasNickname) p.name?.let { e.nickname = it }
        if (backup != null) scope.launch { while (true) { syncSoon(0); delay(5 * 60_000) } }
        e.onWarn = { w, t -> android.util.Log.w("messenger", w, t) }
        // Started by the ring with no screen: its notices go to the system (the screen replaces this when it opens).
        val notify = Notify(ctx)
        e.onNotice = { n -> notify.show(n) }
        e.start()
        // THE ACCOUNT'S CDN (dotrino-native 0.70.0): on connecting, ask my other devices (the
        // terminal, the vault, another messenger open) what they keep for me — what never arrived
        // comes now; and keep, while this app lives, what arrives also for them.
        // What is already here is not downloaded again when its sender resends it (dotrino-native 0.74.0).
        s.hasMessage = { a -> e.alreadyHave(a) }
        s.accountMembers = { e.ownDevices().map { com.dotrino.sdk.LanSignals.Member(it.pub, it.encPub) } }
        // A DEVICE PAIRED LATER is not in the record this phone holds: the vault says it (on
        // connecting, and when someone unknown writes), and then my devices are asked again.
        e.friends.catchUp = { s.recordFromVault { p0, c -> id.catchUp(p0, c) } }
        s.onOnline { scope.launch { if (e.friends.refreshOwnActa()) { runCatching { s.cdnAsk() }.onFailure { android.util.Log.w("messenger", "cdn ask", it) }; e.onChange() } } }
        s.start()
        profile = p; session = s; engine = e
        return e
    }
}
