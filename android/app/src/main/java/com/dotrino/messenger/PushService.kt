package com.dotrino.messenger

import android.content.Context
import com.dotrino.sdk.RingFlow
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking

/**
 * THE RING. When a message is queued for this account while the app is closed, the proxy sends
 * an FCM ring WITHOUT readable content (the message is sealed and stays in the queue). Google sees
 * that this phone was rung, never who wrote nor what. With it can come the sender's MARK, sealed to
 * this phone ([com.dotrino.sdk.RingMark]): the notice says the profile and the chat before the network.
 *
 * NO NOTICE WITHOUT A CHAT OR A PROFILE (dueño, 2026-12-24: «siguen llegando notificaciones fantasma»).
 * What could not be read in time used to leave «you have new messages»; now it is tried again in the
 * background ([RingRetry]) and announced when it is here.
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

        private fun save(ctx: Context, t: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, t).apply()
    }

    override fun onNewToken(token: String) { save(this, token); Messenger.session?.setPushToken(token) }

    override fun onMessageReceived(m: RemoteMessage) {
        I18n.load(this)
        val account = m.data["account"]
        val sealed = m.data["sealed"]
        val rangAt = m.data["ts"]?.toLongOrNull() ?: System.currentTimeMillis()
        if (runBlocking { Rings.handle(this@PushService, account, sealed, rangAt) } == RingFlow.Outcome.RETRY) RingRetry.schedule(this, account, sealed, rangAt)
    }
}
