package com.dotrino.messenger

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.dotrino.messenger.engine.MessengerEngine
import com.dotrino.sdk.DotrinoRing

/**
 * The phone's notices for a message or a request. The text of a message stays on the phone:
 * it is shown here because it arrived sealed to this phone and was opened here.
 */
class Notify(private val ctx: Context) {
    companion object {
        // Mudo: el trino lo toca DotrinoRing (uno al azar). Reemplaza al viejo «messages», que
        // sonaba con el tono del sistema y no se puede cambiar una vez creado.
        const val CHANNEL = "messages_trino"
        const val EXTRA_CONTACT = "contact"
        /** Which of the phone's accounts the notice is of (its local id): tapped, the messenger opens with it. */
        const val EXTRA_ACCOUNT = "account"
    }

    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init { DotrinoRing.channel(ctx, CHANNEL, t("native.notifChannel"), replaces = "messages") }

    fun show(n: MessengerEngine.Notice) {
        // Its account has something unread: the circle in the bar, also from another account later.
        Messenger.profile?.pid?.let { com.dotrino.sdk.WaitingAccounts(ctx).set(it, true) }
        val open = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (n.kind == "message") putExtra(EXTRA_CONTACT, n.fromPubkey)
            Messenger.profile?.pid?.let { putExtra(EXTRA_ACCOUNT, it) }
        }
        val pi = PendingIntent.getActivity(ctx, n.fromPubkey.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = if (n.kind == "request") t("native.notifRequest", "name" to n.fromNickname) else n.fromNickname
        val text = if (n.kind == "request") t("requests.defaultMsg") else n.text
        runCatching {
            nm.notify(n.fromPubkey.hashCode(), Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setSubText(Messenger.otherAccount)
                .setAutoCancel(true).setContentIntent(pi).build())
        }.onSuccess { DotrinoRing.play(ctx) }.onFailure { android.util.Log.w("messenger", "could not show a notice", it) }
    }

    fun clear(pubkey: String) = nm.cancel(pubkey.hashCode())
}
