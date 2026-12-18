package com.dotrino.messenger

import com.dotrino.messenger.engine.MessengerEngine

/**
 * El texto de lo que está llegando a un chat: por dónde viene, cómo va y, si no llega, por qué
 * (dueño, 2026-12-16). El mismo que la web (src/arriving.js), con las mismas claves `transfer.*`.
 */
fun arrivingText(x: MessengerEngine.Arriving, long: Boolean): String {
    if (x.processing) return t(if (long) "conv.processing" else "list.processing")
    val via = runCatching { t("transfer.via.${x.via}") }.getOrDefault("")
    val pct = (x.got * 100 / maxOf(1, x.of)).toString()
    val why = when {
        x.code == "mailbox-fetch-failed" && (x.status == 404 || x.status == 410) -> t("transfer.why.gone")
        x.code == "mailbox-fetch-failed" && x.status != null -> t("transfer.why.status", "status" to x.status)
        x.code == "mailbox-fetch-failed" -> t("transfer.why.mailbox-failed")
        else -> runCatching { t("transfer.why.${x.code}") }.getOrElse { t("transfer.why.other", "code" to (x.code ?: "?")) }
    }
    val key = when {
        x.failed && x.retrying -> if (long) "transfer.retrying" else "transfer.retryingShort"
        x.failed -> if (long) "transfer.failed" else "transfer.failedShort"
        x.asking > 0 -> if (long) "transfer.asking" else "transfer.askingShort"
        else -> if (long) "transfer.coming" else "transfer.comingShort"
    }
    return t(key, "via" to via, "pct" to pct, "why" to why, "n" to x.asking)
}
