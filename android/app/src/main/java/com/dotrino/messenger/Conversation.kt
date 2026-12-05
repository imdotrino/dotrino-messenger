package com.dotrino.messenger

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import com.dotrino.messenger.engine.MessengerEngine
import kotlinx.serialization.json.JsonPrimitive

/** One conversation: header (back, name, online, rate), the messages, and the composer. */
class Conversation(
    private val a: MainActivity,
    private val e: MessengerEngine,
    private val pk: String,
    private val onBack: () -> Unit,
    private val onRate: (String) -> Unit,
    /** The first message that was unread when it opened: the «New» separator goes before it, and the scroll starts there. */
    private val firstUnread: String? = null,
    /** How many messages there were when it opened: once more arrive, the scroll follows the last one. */
    private val openedSize: Int = 0,
) {
    suspend fun build(): View {
        val contact = e.contacts().firstOrNull { str(it, "publickey") == pk }
        // One of MY devices (the record's): its name is the record's label, and there is nothing to rate.
        val own = e.ownDevice(pk)
        val name = (own?.label ?: str(contact, "nickname")).ifEmpty { pk.take(8) }
        val online = e.isOnline(pk)
        // An account with no known device (Dotrino before it writes): nobody to send to. The
        // composer is there, off, with the reason.
        val canWrite = e.canWrite(pk)
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        root.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(a.col(R.color.m_card)); setPadding(a.px(8), a.px(10), a.px(12), a.px(10))
            addView(a.label("←", 22f).apply { setPadding(a.px(10), a.px(4), a.px(12), a.px(4)); contentDescription = t("conv.back"); tag = "conv-back"; setOnClickListener { onBack() } })
            addView(a.avatar(name, pk, 38))
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; setPadding(a.px(10), 0, 0, 0)
                add(a.label(name, 16f, bold = true).apply { isSingleLine = true })
                add(a.label(if (own != null) t("conv.ownDevice") else if (online) t("conv.online") else t("conv.offline"), 12f, a.col(if (online && own == null) R.color.m_online else R.color.m_muted)).apply { isSingleLine = true })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (own == null) addView(a.label("★", 22f, a.col(R.color.m_gold)).apply { setPadding(a.px(10), a.px(4), a.px(6), a.px(4)); contentDescription = t("conv.rate"); tag = "rate"; setOnClickListener { onRate(pk) } })
        })

        // Version notice (§14): shown, never blocking.
        e.peerCompat[pk]?.let { mark ->
            root.addView(a.label(t("conv.compat.$mark"), 13f, a.col(R.color.m_text)).apply {
                setBackgroundColor(a.col(R.color.m_card2)); setPadding(a.px(16), a.px(8), a.px(16), a.px(8))
            })
        }

        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.px(12), a.px(12), a.px(12), a.px(12)) }
        val thread = e.thread(pk)
        if (thread.isEmpty()) {
            list.add(a.label(t("conv.emptyBig"), 18f, bold = true).apply { gravity = Gravity.CENTER }, top = 40)
            list.add(a.label(t("conv.emptySmall"), 15f, a.col(R.color.m_muted)).apply { gravity = Gravity.CENTER }, top = 6)
        }
        var newSep: View? = null
        for (m in thread) {
            if (firstUnread != null && str(m, "id") == firstUnread) newSep = newSeparator().also { list.add(it, top = 14) }
            list.add(bubble(m.toMap().mapValues { it.value }), top = 6)
        }
        val scroll = ScrollView(a).apply { addView(list); isFillViewport = true }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // It opens at the first unread; with everything read, or once something new arrives, at the last.
        val sep = newSep
        if (sep != null && thread.size == openedSize) scroll.post { scroll.scrollTo(0, (sep.top - a.px(8)).coerceAtLeast(0)) }
        else scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

        val input = a.field(t("conv.placeholder"), single = false).apply {
            tag = "composer-input"; maxLines = 5; imeOptions = EditorInfo.IME_ACTION_SEND
            background = rounded(a.col(R.color.m_card), a.px(24), a.px(1), a.col(R.color.m_line2))
        }
        val send = a.label("➤", 18f, a.col(R.color.m_on_accent)).apply {
            gravity = Gravity.CENTER; tag = "send-message"; contentDescription = t("conv.send")
            background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(a.col(R.color.m_accent)) }
            setOnClickListener {
                val text = input.text.toString()
                if (text.isBlank()) return@setOnClickListener
                input.setText("")
                a.launch { runCatching { e.sendDM(pk, text) }.onFailure { a.toast(t("native.sealFailed", "reason" to (it.message ?: ""))) } }
            }
        }
        if (!canWrite) {
            input.isEnabled = false; send.isEnabled = false; send.alpha = 0.4f
            root.addView(a.label(t("conv.noDevices"), 13f, a.col(R.color.m_muted)).apply {
                tag = "no-devices"; setBackgroundColor(a.col(R.color.m_card2)); setPadding(a.px(16), a.px(10), a.px(16), a.px(10))
            })
        }
        root.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(a.col(R.color.m_card)); setPadding(a.px(12), a.px(8), a.px(12), a.px(8))
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(send, LinearLayout.LayoutParams(a.px(46), a.px(46)).apply { leftMargin = a.px(8) })
        })
        return root
    }

    /** «New»: a line with the word, before the first message that was unread. */
    private fun newSeparator(): View = LinearLayout(a).apply {
        gravity = Gravity.CENTER_VERTICAL; tag = "new-sep"
        val line = { View(a).apply { setBackgroundColor(a.col(R.color.m_accent)) } }
        addView(line(), LinearLayout.LayoutParams(0, a.px(1), 1f))
        addView(a.label(t("conv.newMessages").uppercase(), 11f, a.col(R.color.m_accent), bold = true).apply { setPadding(a.px(10), 0, a.px(10), 0) })
        addView(line(), LinearLayout.LayoutParams(0, a.px(1), 1f))
    }

    private fun bubble(m: Map<String, kotlinx.serialization.json.JsonElement>): View {
        val mine = (m["dir"] as? JsonPrimitive)?.content == "out"
        val text = (m["text"] as? JsonPrimitive)?.content ?: ""
        val ts = (m["ts"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
        val pending = (m["pending"] as? JsonPrimitive)?.content == "true"
        val id = (m["id"] as? JsonPrimitive)?.content ?: ""
        val media = m["media"] as? kotlinx.serialization.json.JsonObject
        return LinearLayout(a).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                tag = if (mine) "msg-out" else "msg-in"
                background = rounded(a.col(if (mine) R.color.m_accent else R.color.m_card), a.px(18), if (mine) 0 else a.px(1), a.col(R.color.m_line))
                setPadding(a.px(14), a.px(9), a.px(14), a.px(7))
                // A file that arrived: audio and video play here, anything else is named.
                if (media != null) add(mediaChip(id, media, mine))
                // Text as TEXT, never markup: what the other side wrote arrives letter by letter.
                if (text.isNotEmpty() || media == null) add(a.label(text, 15.5f, a.col(if (mine) R.color.m_on_accent else R.color.m_text)).apply { setTextIsSelectable(true) })
                add(a.label(a.clock(ts) + if (mine) (if (pending) "  ⏱" else "  ✓") else "", 11f, if (mine) 0xCCFFFFFF.toInt() else a.col(R.color.m_muted)).apply { gravity = Gravity.END }, top = 2)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (mine) leftMargin = a.px(48) else rightMargin = a.px(48)
            })
        }
    }

    /**
     * A file that arrived. Audio and video: ▶ and its name (plays in [Player]). An image: its
     * picture in the bubble, full screen on a tap. Anything else: 📎 and its name, opened with
     * another app of the phone on a tap ([Player.openWith]). The bytes are in the engine's media
     * folder, never in the thread.
     */
    private fun mediaChip(id: String, media: kotlinx.serialization.json.JsonObject, mine: Boolean): View {
        val name = (media["name"] as? JsonPrimitive)?.content ?: ""
        val mime = (media["mime"] as? JsonPrimitive)?.content ?: ""
        val playable = mime.startsWith("audio/") || mime.startsWith("video/")
        val file = e.mediaFile(id)
        if (mime.startsWith("image/") && file != null) {
            val bmp = Player.thumb(file, a.px(240))
            if (bmp != null) return android.widget.ImageView(a).apply {
                setImageBitmap(bmp); adjustViewBounds = true; maxWidth = a.px(240); maxHeight = a.px(240)
                tag = "msg-image"; contentDescription = t("conv.open") + " " + name
                setPadding(0, a.px(2), 0, a.px(4))
                setOnClickListener { Player.showImage(a, file) }
            }
        }
        return a.label((if (playable) "▶  " else "📎  ") + name, 15f, a.col(if (mine) R.color.m_on_accent else R.color.m_accent), bold = true).apply {
            tag = if (mime.startsWith("video/")) "msg-video" else if (mime.startsWith("audio/")) "msg-audio" else if (mime.startsWith("image/")) "msg-image" else "msg-file"
            setPadding(0, a.px(2), 0, a.px(4))
            if (file != null) {
                contentDescription = t(if (playable) "conv.play" else "conv.open") + " " + name
                setOnClickListener { if (playable) Player.show(a, file, mime.startsWith("video/")) else Player.openWith(a, file, mime) }
            }
        }
    }
}
