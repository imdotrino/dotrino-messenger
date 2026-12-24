package com.dotrino.messenger

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.dotrino.messenger.engine.MessengerEngine
import com.dotrino.sdk.DotrinoRing
import com.dotrino.sdk.RingLedger

/**
 * The phone's notices for a message or a request. The text of a message stays on the phone:
 * it is shown here because it arrived sealed to this phone and was opened here.
 *
 * EVERY NOTICE SAYS WHOSE IT IS (dueño, 2026-12-24: «no tienen ningún marcador de a qué chat o perfil
 * pertenecen»): one per chat and profile, so the real message takes the place of the one a ring put
 * first, and it goes when that chat has nothing unread.
 */
class Notify(private val ctx: Context) {
    companion object {
        // Mudo: el trino lo toca DotrinoRing (uno al azar). Reemplaza al viejo «messages», que
        // sonaba con el tono del sistema y no se puede cambiar una vez creado.
        const val CHANNEL = "messages_trino"
        const val EXTRA_CONTACT = "contact"
        /** The message the notice is about: the chat opens at it. */
        const val EXTRA_MESSAGE = "message"
        /** Which of the phone's accounts the notice is of (its local id): tapped, the messenger opens with it. */
        const val EXTRA_ACCOUNT = "account"
        private const val EXTRA_KIND = "kind"
    }

    /** Whose notice: the profile's local id, and its name when the phone has more than one. */
    data class Account(val pid: String?, val name: String?)

    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init { DotrinoRing.channel(ctx, CHANNEL, t("native.notifChannel"), replaces = "messages") }

    private fun running() = Account(Messenger.profile?.pid, Messenger.accountName)

    /** One notice. [again]: that message already sounded, so this one only changes the text. */
    private fun post(a: Account, kind: String, key: String, title: String, text: String, message: String?, again: Boolean): Boolean {
        a.pid?.let { com.dotrino.sdk.WaitingAccounts(ctx).set(it, true) }
        val open = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (kind == "message") { putExtra(EXTRA_CONTACT, key); message?.let { putExtra(EXTRA_MESSAGE, it) } }
            a.pid?.let { putExtra(EXTRA_ACCOUNT, it) }
        }
        val id = key.hashCode()
        val pi = PendingIntent.getActivity(ctx, (a.pid.orEmpty() + key).hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return runCatching {
            nm.notify(a.pid, id, Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setSubText(a.name)
                .setOnlyAlertOnce(again)
                .addExtras(Bundle().apply { putString(EXTRA_KIND, kind); putString(EXTRA_CONTACT, key) })
                .setAutoCancel(true).setContentIntent(pi).build())
        }.onSuccess { if (!again) DotrinoRing.play(ctx) }.onFailure { android.util.Log.w("messenger", "could not show a notice", it) }.isSuccess
    }

    fun show(n: MessengerEngine.Notice) {
        if (n.kind == "request") { post(running(), "request", n.fromPubkey, t("native.notifRequest", "name" to n.fromNickname), t("requests.defaultMsg"), null, again = false); nm.cancel(running().pid, REQUEST_ID); return }
        val marks = Messenger.engine?.marks
        val again = marks?.wasAnnounced(n.fromPubkey, n.id) == true
        if (post(running(), "message", n.fromPubkey, n.fromNickname, n.text, n.id, again)) marks?.let { it.announced(n.fromPubkey, n.id); it.arrived(n.fromPubkey, n.id) }
    }

    /** From the mark alone, before the network ([missing] false) or after looking for it in vain. Sounds once per message. */
    fun marked(a: Account, chat: String, name: String, message: String, marks: RingLedger, missing: Boolean) {
        val again = marks.wasAnnounced(chat, message)
        // Put away by the person while it was being looked for: it does not come back by itself.
        if (again && !isUp(a.pid, chat)) return
        if (post(a, "message", chat, name, t(if (missing) "native.pushMissing" else "incoming.newMessage"), message, again)) marks.announced(chat, message)
    }

    /** «<who> is sending you a file»: tapping it opens that chat, where it keeps coming down. */
    fun arriving(chat: String, name: String) {
        post(running(), "message", chat, t("native.pushArriving", "name" to name), t("native.pushArrivingBody"), null, again = isUp(running().pid, chat))
    }

    /** A request for a profile that cannot be looked at now: nobody's name, since nobody has checked it. */
    fun request(a: Account) {
        val up = nm.activeNotifications.any { it.tag == a.pid && it.id == REQUEST_ID }
        post(a, "request", REQUEST_KEY, t("native.pushRequest"), t("requests.defaultMsg"), null, again = up)
    }

    private fun isUp(pid: String?, key: String) = nm.activeNotifications.any { it.tag == pid && it.id == key.hashCode() }

    fun clear(pubkey: String, pid: String? = Messenger.profile?.pid) = nm.cancel(pid, pubkey.hashCode())

    /** Takes down the notices of what is already read or answered, here or on another device of mine. */
    suspend fun sweep(e: MessengerEngine) {
        val pid = Messenger.profile?.pid
        val asking = e.requests().filter { it.dir == "in" }.map { it.pubkey }
        for (n in nm.activeNotifications.filter { it.tag == pid }) {
            val key = n.notification.extras.getString(EXTRA_CONTACT) ?: continue
            val stays = when {
                n.notification.extras.getString(EXTRA_KIND) != "request" -> e.unread(key) > 0 || e.waitingFor(key).isNotEmpty() || e.arriving.containsKey(key)
                key == REQUEST_KEY -> asking.isNotEmpty()
                else -> key in asking
            }
            if (!stays) nm.cancel(pid, n.id)
        }
    }
}

private const val REQUEST_KEY = "request"
private val REQUEST_ID = REQUEST_KEY.hashCode()
