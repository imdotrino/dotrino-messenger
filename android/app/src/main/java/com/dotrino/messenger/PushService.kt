package com.dotrino.messenger

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * THE RING. When a message is queued for this account while the app is closed, the proxy sends
 * an FCM ring WITHOUT content (the message is sealed and stays in the queue). Here only the
 * system notice is shown; opening the app reconnects and the queue arrives. Google sees that
 * this phone was rung, never who wrote nor what.
 */
class PushService : FirebaseMessagingService() {
    companion object {
        private const val PREFS = "push"
        private const val KEY = "fcmToken"

        /** Firebase is only there when the app was built with google-services.json. */
        fun available(ctx: Context) = FirebaseApp.getApps(ctx).isNotEmpty()

        /** Asks for this phone's token and hands it to the session (which signs it under the profile). */
        fun register(ctx: Context) {
            if (!available(ctx)) return
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)?.let { Messenger.session?.setPushToken(it) }
            FirebaseMessaging.getInstance().token.addOnSuccessListener { t -> save(ctx, t); Messenger.session?.setPushToken(t) }
        }

        /** What the ring waits for the queue (FCM gives a high-priority message about 20 s). */
        const val FETCH_MS = 15_000L
        /** Even when already online, it waits this long: the queue can still be on its way. */
        const val MIN_WAIT_MS = 3_000L

        private fun save(ctx: Context, t: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, t).apply()
    }

    /**
     * True when a message (or a request) arrived and announced itself; false when the queue
     * SETTLED and nothing of this app came (the ring was for something it does not show: a vault
     * notice that named no app). It waits for the queue to settle; not settling is the caller's timeout.
     */
    private suspend fun fetch(account: String?): Boolean {
        val e = Messenger.boot(this, account)
        val before = e.received
        val start = System.currentTimeMillis()
        while (true) {
            val settled = Messenger.session?.status?.state == "online" && e.everOnline && !e.fetching && e.arriving.isEmpty()
            if (settled && (e.received > before || System.currentTimeMillis() - start >= MIN_WAIT_MS)) return e.received > before
            kotlinx.coroutines.delay(200)
        }
    }

    override fun onNewToken(token: String) { save(this, token); Messenger.session?.setPushToken(token) }

    override fun onMessageReceived(m: RemoteMessage) {
        I18n.load(this)
        // WHICH ACCOUNT IT IS FOR (dueño, 2026-12-11: «la notificación debería abrir la cuenta que
        // recibe los mensajes»): the local id this phone gave when it registered that account. No
        // `account` = registered before that existed: the active one, as always.
        val account = m.data["account"]
        val target = if (account == null) null else {
            val mine = try { kotlinx.coroutines.runBlocking { Messenger.accounts(this@PushService) } }
                catch (e: Exception) { android.util.Log.w("messenger", "ring: could not read the accounts", e); emptyList() }
            mine.firstOrNull { it.id == account } ?: run { android.util.Log.i("messenger", "ring: for an account this phone does not have — no notice"); return }
        }
        // Already running with ANOTHER account: its queue is not read from here (one account per
        // process). The notice says whose it is, and tapping it opens that one.
        val running = Messenger.profile?.pid
        if (target != null && running != null && running != target.id) return emptyNotice(target)
        // BAJAR ANTES DE AVISAR (dueño, 2026-12-10: «leo una notificación y en el chat ni en la lista
        // se ve ningún movimiento»). The ring wakes the app: it connects, opens the queue and the
        // message announces itself (who and what), so it is already in the chat when tapped. Only
        // if nothing arrived in time does the empty notice of before go out.
        // null = the queue could not be read in time (or failed): only then the empty notice, so
        // that something that may be waiting is not lost. Settled with nothing for this app = no
        // notice at all (dueño, 2026-12-11: «recibí notificación… al abrir no hay nada»).
        val got: Boolean? = try { kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(FETCH_MS) { fetch(target?.takeIf { !it.current }?.id) } } }
            catch (e: Exception) { android.util.Log.w("messenger", "ring: could not fetch the queue", e); null }
        if (got == true) return
        if (got == false) { android.util.Log.i("messenger", "ring: the queue settled with nothing for the messenger — no notice"); return }
        // A FILE STILL COMING DOWN (dueño, 2026-12-15: «no tengo ningún indicio de esa notificación»):
        // the notice says who is sending it. If Android stops the app now, the proxy keeps the message
        // until it is acknowledged (websocket-proxy ≥ 1.16.0) and opening the app brings it again.
        val coming = Messenger.engine?.arriving?.keys?.firstOrNull()
        if (coming != null) return arrivingNotice(target, coming)
        emptyNotice(target)
    }

    /** «<who> is sending you a file»: tapping it opens that chat, where it keeps coming down. */
    private fun arrivingNotice(target: com.dotrino.sdk.PhoneProfiles.Entry?, pk: String) {
        val e = Messenger.engine ?: return emptyNotice(target)
        val name = try { kotlinx.coroutines.runBlocking { e.contacts() } } catch (_: Exception) { emptyList() }
            .firstOrNull { (it["publickey"] as? kotlinx.serialization.json.JsonPrimitive)?.content == pk }
            ?.let { (it["nickname"] as? kotlinx.serialization.json.JsonPrimitive)?.content }
            ?.takeIf { it.isNotBlank() } ?: e.chatTitle(pk).ifBlank { return emptyNotice(target) }
        val id = pk.hashCode()
        Messenger.profile?.pid?.let { com.dotrino.sdk.WaitingAccounts(this).set(it, true) }
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(Notify.EXTRA_CONTACT, pk)
        Messenger.profile?.pid?.let { intent.putExtra(Notify.EXTRA_ACCOUNT, it) }
        val open = PendingIntent.getActivity(this, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        Notify(this)
        runCatching {
            getSystemService(NotificationManager::class.java).notify(id, Notification.Builder(this, Notify.CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(t("native.pushArriving", "name" to name)).setContentText(t("native.pushArrivingBody"))
                .setSubText(Messenger.otherAccount)
                .setAutoCancel(true).setContentIntent(open).build())
        }.onSuccess { com.dotrino.sdk.DotrinoRing.play(this) }
    }

    /** «You have new messages», without who or what: one per account, and tapping it opens that account. */
    private fun emptyNotice(target: com.dotrino.sdk.PhoneProfiles.Entry?) {
        val id = target?.id?.hashCode() ?: 7
        target?.let { com.dotrino.sdk.WaitingAccounts(this).set(it.id, true) }
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        target?.let { intent.putExtra(Notify.EXTRA_ACCOUNT, it.id) }
        val open = PendingIntent.getActivity(this, id, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        Notify(this)   // makes sure the channel exists
        runCatching {
            getSystemService(NotificationManager::class.java).notify(id, Notification.Builder(this, Notify.CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(t("native.pushTitle")).setContentText(t("native.pushBody")).setSubText(target?.name)
                .setAutoCancel(true).setContentIntent(open).build())
        }.onSuccess { com.dotrino.sdk.DotrinoRing.play(this) }
    }
}
