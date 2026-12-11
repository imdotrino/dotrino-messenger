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
    private suspend fun fetch(): Boolean {
        val e = Messenger.boot(this)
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
        // BAJAR ANTES DE AVISAR (dueño, 2026-12-10: «leo una notificación y en el chat ni en la lista
        // se ve ningún movimiento»). The ring wakes the app: it connects, opens the queue and the
        // message announces itself (who and what), so it is already in the chat when tapped. Only
        // if nothing arrived in time does the empty notice of before go out.
        // null = the queue could not be read in time (or failed): only then the empty notice, so
        // that something that may be waiting is not lost. Settled with nothing for this app = no
        // notice at all (dueño, 2026-12-11: «recibí notificación… al abrir no hay nada»).
        val got: Boolean? = try { kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(FETCH_MS) { fetch() } } }
            catch (e: Exception) { android.util.Log.w("messenger", "ring: could not fetch the queue", e); null }
        if (got == true) return
        if (got == false) { android.util.Log.i("messenger", "ring: the queue settled with nothing for the messenger — no notice"); return }
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        Notify(this)   // makes sure the channel exists
        runCatching {
            getSystemService(NotificationManager::class.java).notify(7, Notification.Builder(this, Notify.CHANNEL)
                .setSmallIcon(R.drawable.messenger_brand)
                .setContentTitle(t("native.pushTitle")).setContentText(t("native.pushBody"))
                .setAutoCancel(true).setContentIntent(open).build())
        }.onSuccess { com.dotrino.sdk.DotrinoRing.play(this) }
    }
}
