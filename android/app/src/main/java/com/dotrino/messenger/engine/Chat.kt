package com.dotrino.messenger.engine

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * THE THREAD OF A PERSON WHO WRITES THROUGH ONE OF MY DEVICES: `<device key>#<chat id>`. The key has
 * no «#»; the id may, so it is cut at the FIRST. Same rules as the PWA (src/utils/chat.js) and
 * @dotrino/remote-agent (src/own.js).
 */
data class Chat(val id: String, val title: String)

fun chatKey(pub: String, id: String) = "$pub#$id"
fun deviceOf(key: String) = key.substringBefore('#')
fun chatIdOf(key: String): String? = key.substringAfter('#', "").ifEmpty { null }

private val CHAT_ID = Regex("^[\\x21-\\x7e]{1,64}$")

/** The `chat` of a message; null if it is not there or cannot be understood. */
fun readChat(raw: JsonElement?): Chat? {
    val o = raw as? JsonObject ?: return null
    val id = (o["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { CHAT_ID.matches(it) } ?: return null
    val title = ((o["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().take(80)
    return Chat(id, title.ifEmpty { id })
}
