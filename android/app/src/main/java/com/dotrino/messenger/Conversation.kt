package com.dotrino.messenger

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import com.dotrino.messenger.engine.MessengerEngine
import com.dotrino.messenger.engine.chatIdOf
import kotlinx.serialization.json.JsonPrimitive

/** One conversation: header (back, name, online, rate), the messages, and the composer. */
class Conversation(
    private val a: MainActivity,
    private val e: MessengerEngine,
    val pk: String,
    private val onBack: () -> Unit,
    private val onRate: (String) -> Unit,
    /** The first message that was unread when it opened: the «New» separator goes before it, and the scroll starts there. */
    private var firstUnread: String? = null,
    /** Where the scroll was in the last build of this screen: the screen is rebuilt on every change, and must not jump. */
    private val place: Place = Place(),
    /** Rebuild this screen («Show more» widens the window). */
    private val refresh: () -> Unit = {},
) {
    /**
     * Where the conversation's scroll is, across rebuilds. [pending] is a placement asked for and
     * not yet drawn: on opening, several rebuilds can come before the first frame, and a rebuild
     * that is never drawn must not lose «go to the last» (it opened at the oldest, 2026-12-05).
     */
    class Place {
        var pk: String? = null; var size = -1; var y = 0; var pending = NONE; var arriving = false
        /** How many of the last messages are drawn (the window), and the last one's id. */
        var shown = WINDOW; var lastId: String? = null
        /** «Show more»: the message that was on top, and how far below the scroll's top it was. */
        var anchorId: String? = null; var anchorOffset = 0
        /** The message being answered («Responder»), and what is typed: a rebuild must not lose them. */
        var replyTo: String? = null; var draft = ""
    }

    /** The drawn rows by message id, to keep «Show more» from jumping. */
    private val rows = HashMap<String, View>()

    /** The thread by id, for the quote of an answer. */
    private var byId: Map<String, kotlinx.serialization.json.JsonObject> = emptyMap()
    /** Shows (or hides, with null) «Replying to …» over the composer, without rebuilding the screen. */
    private var showReply: (String?) -> Unit = {}

    companion object {
        private const val NONE = 0
        private const val AT_LAST = 1
        private const val AT_NEW = 2
        private const val AT_ANCHOR = 3
        /**
         * THE WINDOW (dueño, 2026-12-08: «solo debe mostrar unos 30 mensajes y los otros aparecen si
         * presiono un botón "Mostrar más" en el tope»), like the PWA's `WINDOW` in Conversation.vue.
         */
        const val WINDOW = 30
    }

    /** Header and messages: what [update] rebuilds. The composer lives below, outside of it. */
    private var top: LinearLayout? = null
    /** «Receiving a file… N %», if it is on the screen ([showProgress]). */
    private var arrivingText: android.widget.TextView? = null
    private var root: LinearLayout? = null
    private var showCanWrite: (Boolean) -> Unit = {}

    /** Is this conversation the one on the screen, inside [parent]? */
    fun isIn(parent: ViewGroup) = root != null && root?.parent === parent

    /** The whole screen, once per opening; after that, [update]. */
    suspend fun build(): View {
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        this.top = top
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (place.pk != pk) { place.replyTo = null; place.draft = "" }
        composer(root)
        this.root = root
        update()
        return root
    }

    /**
     * Something changed (a message, a receipt, presence): header and messages again. THE COMPOSER IS NOT
     * TOUCHED (dueño, 2026-12-13: «al descargar era imposible escribir»): a new text field loses the
     * focus, the keyboard and the word being written.
     */
    /**
     * Back to the app with this chat open and [id] arrived meanwhile: «New» goes before it and the
     * next build scrolls there (the rebuild comes with marking it read).
     */
    fun newSince(id: String) {
        firstUnread = id
        val th = e.thread(pk)
        val at = th.indexOfFirst { str(it, "id") == id }
        if (at >= 0) place.shown = maxOf(place.shown, th.size - at + 5)
        place.size = th.size; place.lastId = th.lastOrNull()?.let { str(it, "id") }
        place.pending = AT_NEW
    }

    suspend fun update() {
        val fresh = messages()
        val top = top ?: return
        top.removeAllViews()
        fresh.forEach { (v, lp) -> top.addView(v, lp) }
        showCanWrite(e.canWrite(pk))
        if (place.replyTo != null && place.replyTo !in byId) showReply(null)
    }

    /** Only how far a file got: its line, in place. */
    fun showProgress() { e.arriving[pk]?.let { arrivingText?.text = arrivingLabel(it) } }

    private fun arrivingLabel(x: MessengerEngine.Arriving) = arrivingText(x, long = true)

    /** Header, version notice and messages, not attached yet. */
    private suspend fun messages(): List<Pair<View, LinearLayout.LayoutParams>> {
        val out = mutableListOf<Pair<View, LinearLayout.LayoutParams>>()
        fun put(v: View) { out += v to LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        val contact = e.contacts().firstOrNull { str(it, "publickey") == pk }
        // One of MY devices (the record's): its name is the record's label, and there is nothing to rate.
        val own = e.ownDevice(pk)
        val chat = chatIdOf(pk) != null
        val name = (if (chat) e.chatTitle(pk) else own?.label ?: str(contact, "nickname")).ifEmpty { pk.take(8) }
        val online = e.isOnline(pk)

        put(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(a.col(R.color.m_card)); setPadding(a.px(8), a.px(10), a.px(12), a.px(10))
            addView(a.label("←", 22f).apply { setPadding(a.px(10), a.px(4), a.px(12), a.px(4)); contentDescription = t("conv.back"); tag = "conv-back"; setOnClickListener { onBack() } })
            addView(a.avatar(name, pk, 38))
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; setPadding(a.px(10), 0, 0, 0)
                add(a.label(name, 16f, bold = true).apply { isSingleLine = true })
                add(a.label(if (chat) t("conv.chat") else if (own != null) t("conv.ownDevice") else if (online) t("conv.online") else t("conv.offline"), 12f, a.col(if (online && own == null) R.color.m_online else R.color.m_muted)).apply { isSingleLine = true })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (own == null) addView(a.label("★", 22f, a.col(R.color.m_gold)).apply { setPadding(a.px(10), a.px(4), a.px(6), a.px(4)); contentDescription = t("conv.rate"); tag = "rate"; setOnClickListener { onRate(pk) } })
        })

        // Version notice (§14): shown, never blocking.
        e.peerCompat[pk]?.let { mark ->
            put(a.label(t("conv.compat.$mark"), 13f, a.col(R.color.m_text)).apply {
                setBackgroundColor(a.col(R.color.m_card2)); setPadding(a.px(16), a.px(8), a.px(16), a.px(8))
            })
        }

        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.px(12), a.px(12), a.px(12), a.px(12)) }
        val thread = e.thread(pk)
        byId = thread.associateBy { str(it, "id") }
        val waiting = e.waitingFor(pk).isNotEmpty()
        if (thread.isEmpty() && !waiting) {
            list.add(a.label(t("conv.emptyBig"), 18f, bold = true).apply { gravity = Gravity.CENTER }, top = 40)
            list.add(a.label(t("conv.emptySmall"), 15f, a.col(R.color.m_muted)).apply { gravity = Gravity.CENTER }, top = 6)
        }
        val opening = place.pk != pk
        val lastId = thread.lastOrNull()?.let { str(it, "id") }
        if (opening) {
            // It opens at the last WINDOW, or from the first unread if that is further back.
            val unread = firstUnread?.let { u -> thread.indexOfFirst { str(it, "id") == u } } ?: -1
            place.shown = maxOf(WINDOW, if (unread >= 0) thread.size - unread + 5 else 0)
        } else if (thread.size > place.size && place.size >= 0 && lastId != place.lastId) {
            // What arrives new widens the window: otherwise the top one would leave and push what you read.
            place.shown += thread.size - place.size
        }
        place.lastId = lastId
        val visible = if (thread.size > place.shown) thread.subList(thread.size - place.shown, thread.size) else thread
        if (thread.size > visible.size) {
            list.addView(a.pill(t("conv.showMore")) {
                place.anchorId = visible.firstOrNull()?.let { str(it, "id") }
                place.anchorOffset = (rows[place.anchorId]?.top ?: 0) - place.y
                place.pending = AT_ANCHOR
                place.shown += WINDOW
                refresh()
            }.apply { tag = "show-more" }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = a.px(6) })
        }
        rows.clear()
        var newSep: View? = null
        for (m in visible) {
            if (firstUnread != null && str(m, "id") == firstUnread) newSep = newSeparator().also { list.add(it, top = 14) }
            val row = bubble(m.toMap().mapValues { it.value })
            rows[str(m, "id")] = row
            list.add(row, top = 6)
        }
        // A file on its way in parts: «Receiving a file… N %» at the end, then «Opening the
        // message…» once it is whole, until the message itself shows (with a spinner: it moves).
        val arriving = e.arriving[pk]
        arrivingText = null
        if (arriving != null) list.add(LinearLayout(a).apply {
            gravity = Gravity.START; tag = if (arriving.processing) "msg-processing" else if (arriving.failed) (if (arriving.retrying) "msg-arriving-retry" else "msg-arriving-failed") else "msg-arriving"
            addView(LinearLayout(a).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(a.col(R.color.m_card), a.px(18), 0, 0)
                setPadding(a.px(14), a.px(10), a.px(14), a.px(10))
                // A failure that is over says why without the spinner: nothing is coming any more.
                val over = arriving.failed && !arriving.retrying
                if (!over) addView(android.widget.ProgressBar(a, null, android.R.attr.progressBarStyleSmall).apply { isIndeterminate = true }, LinearLayout.LayoutParams(a.px(16), a.px(16)).apply { rightMargin = a.px(8) })
                addView(a.label(arrivingLabel(arriving), 14f, a.col(if (over) R.color.m_text else R.color.m_muted)).apply { if (!over) setTypeface(typeface, android.graphics.Typeface.ITALIC); arrivingText = this })
            })
        }, top = 6)
        // The ring said there is a message here and it has not come down: said, until it lands.
        if (waiting && arriving == null) list.add(LinearLayout(a).apply {
            gravity = Gravity.START; tag = "msg-waiting"
            addView(a.label(t("native.waiting"), 14f, a.col(R.color.m_muted)).apply {
                background = rounded(a.col(R.color.m_card), a.px(18), 0, 0)
                setPadding(a.px(14), a.px(10), a.px(14), a.px(10))
                setTypeface(typeface, android.graphics.Typeface.ITALIC)
            })
        }, top = 6)
        val scroll = ScrollView(a).apply { addView(list); isFillViewport = true }
        out += scroll to LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        // It opens at the first unread (with everything read, at the last); when something new
        // arrives, it follows the last; any other rebuild (a receipt, presence, marking it read)
        // stays where it was: one scroll on opening, not one per change.
        //
        // The place is set BEFORE the first frame (pre-draw) and without animation: every rebuild
        // makes a new ScrollView, and placing it with post/fullScroll drew one frame at the top and
        // then slid down, once per rebuild — the flicker on opening (dueño, 2026-12-05).
        val sep = newSep
        if (opening) { place.pending = if (sep != null) AT_NEW else AT_LAST; place.y = 0 }
        // Something new follows the last: a message, or the «receiving» bubble appearing at the end.
        if (!opening && place.pending != AT_ANCHOR && (thread.size > place.size || (arriving != null && !place.arriving))) place.pending = AT_LAST
        place.pk = pk; place.size = thread.size; place.arriving = arriving != null
        // Registered on the WINDOW's observer only while this ScrollView is in it (dueño, 2026-12-05,
        // tablet: «siempre se abre en el tope»). Added before attaching, the listener moved to the
        // window's observer, and if this build was replaced before its first frame its own
        // `removeOnPreDrawListener` no longer reached it (a detached view hands out a new observer):
        // it stayed for good, firing every frame, placing a list never laid out and overwriting
        // [place] with its 0. From then on every opening went to the top.
        val placeIt = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                scroll.viewTreeObserver.removeOnPreDrawListener(this)
                if (place.pk != pk || !scroll.isAttachedToWindow) return true
                val y = when (place.pending) {
                    AT_NEW -> if (sep != null) (sep.top - a.px(8)).coerceAtLeast(0) else list.height
                    AT_LAST -> list.height // scrollTo clamps it to the bottom
                    // «Show more»: the message that was on top stays where it was.
                    AT_ANCHOR -> rows[place.anchorId]?.let { it.top - place.anchorOffset } ?: place.y
                    else -> place.y
                }
                scroll.scrollTo(0, y)
                place.pending = NONE
                place.y = scroll.scrollY
                return true
            }
        }
        scroll.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { v.viewTreeObserver.addOnPreDrawListener(placeIt) }
            override fun onViewDetachedFromWindow(v: View) { v.viewTreeObserver.removeOnPreDrawListener(placeIt) }
        })
        scroll.setOnScrollChangeListener { _, _, y, _, _ -> if (place.pk == pk) place.y = y }

        return out
    }

    /** What is written with: «Replying to …», the field and the button. Built once, at the bottom of [root]. */
    private fun composer(root: LinearLayout) {
        val input = a.field(t("conv.placeholder"), single = false).apply {
            tag = "composer-input"; maxLines = 5; imeOptions = EditorInfo.IME_ACTION_SEND
            background = rounded(a.col(R.color.m_card), a.px(24), a.px(1), a.col(R.color.m_line2))
            setText(place.draft); setSelection(place.draft.length)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { place.draft = s?.toString() ?: "" }
            })
        }
        // «Replying to …» over the composer: what will be answered, and ✕ to drop it.
        val replyText = a.label("", 13f, a.col(R.color.m_muted)).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }
        val replyBar = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL; tag = "reply-bar"
            setBackgroundColor(a.col(R.color.m_card2)); setPadding(a.px(16), a.px(6), a.px(8), a.px(6))
            addView(replyText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(a.label("✕", 18f, a.col(R.color.m_muted)).apply {
                contentDescription = t("conv.cancelReply"); tag = "reply-cancel"; setPadding(a.px(12), a.px(4), a.px(8), a.px(4))
                setOnClickListener { showReply(null) }
            })
        }
        showReply = { id ->
            place.replyTo = id
            val m = id?.let { byId[it] }
            replyBar.visibility = if (m != null) View.VISIBLE else View.GONE
            if (m != null) { replyText.text = "↩ " + t("conv.replyingTo") + ": " + snippet(m); input.requestFocus() }
        }
        showReply(place.replyTo)
        val send = a.label("➤", 18f, a.col(R.color.m_on_accent)).apply {
            gravity = Gravity.CENTER; tag = "send-message"; contentDescription = t("conv.send")
            background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(a.col(R.color.m_accent)) }
            setOnClickListener {
                val text = input.text.toString()
                if (text.isBlank()) return@setOnClickListener
                input.setText("")
                val re = place.replyTo
                showReply(null)
                a.launch { runCatching { e.sendDM(pk, text, re) }.onFailure { a.toast(t("native.sealFailed", "reason" to (it.message ?: ""))) } }
            }
        }
        // 📎 (dueño, 2026-12-21: «que al messenger se pueda adjuntar contenido»), like the PWA: the file
        // goes as is, with what is typed as its caption.
        val attach = a.label("📎", 20f, a.col(R.color.m_text)).apply {
            gravity = Gravity.CENTER; tag = "attach-file"; contentDescription = t("conv.attach")
            setOnClickListener {
                a.pickFile { f ->
                    val max = MessengerEngine.FILE_GIVE_MAX_BYTES
                    if (f.size != null && f.size > max) {
                        a.toast(t("native.fileTooBig", "size" to humanSize(f.size), "limit" to humanSize(max))); return@pickFile
                    }
                    val caption = input.text.toString()
                    val re = place.replyTo
                    isEnabled = false; alpha = 0.4f
                    a.launch {
                        val bytes = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { a.contentResolver.openInputStream(f.uri)?.use { it.readBytes() } } }.getOrNull()
                        if (bytes == null) a.toast(t("native.fileUnreadable"))
                        else if (bytes.size > max) a.toast(t("native.fileTooBig", "size" to humanSize(bytes.size.toLong()), "limit" to humanSize(max)))
                        else runCatching { e.sendFile(pk, f.name, f.mime, bytes, caption, re) }
                            .onSuccess { input.setText(""); showReply(null) }
                            .onFailure { a.toast(t("native.fileFailed", "reason" to (it.message ?: ""))) }
                        isEnabled = true; alpha = 1f
                    }
                }
            }
        }
        // An account with no known device (Dotrino before it writes): nobody to send to. The
        // composer is there, off, with the reason.
        val noDevices = a.label(t("conv.noDevices"), 13f, a.col(R.color.m_muted)).apply {
            tag = "no-devices"; setBackgroundColor(a.col(R.color.m_card2)); setPadding(a.px(16), a.px(10), a.px(16), a.px(10))
        }
        showCanWrite = { can ->
            if (input.isEnabled != can) input.isEnabled = can
            send.isEnabled = can; send.alpha = if (can) 1f else 0.4f
            attach.isEnabled = can; attach.alpha = if (can) 1f else 0.4f
            noDevices.visibility = if (can) View.GONE else View.VISIBLE
        }
        root.addView(noDevices)
        root.addView(replyBar)
        root.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(a.col(R.color.m_card)); setPadding(a.px(12), a.px(8), a.px(12), a.px(8))
            addView(attach, LinearLayout.LayoutParams(a.px(40), a.px(46)).apply { rightMargin = a.px(4) })
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(send, LinearLayout.LayoutParams(a.px(46), a.px(46)).apply { leftMargin = a.px(8) })
        })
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
        val from = (m["from"] as? JsonPrimitive)?.content
        val quoted = (m["re"] as? JsonPrimitive)?.content?.let { byId[it] }
        return LinearLayout(a).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                tag = if (mine) "msg-out" else "msg-in"
                background = rounded(a.col(if (mine) R.color.m_accent else R.color.m_card), a.px(18), if (mine) 0 else a.px(1), a.col(R.color.m_line))
                setPadding(a.px(14), a.px(9), a.px(14), a.px(7))
                // Where it comes from (a console of my PC) and, in an answer, what it answers.
                if (from != null) add(a.label(from, 12f, a.col(R.color.m_accent), bold = true).apply { tag = "msg-from"; isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END })
                if (quoted != null) add(a.label("↩ " + snippet(quoted), 12.5f, if (mine) 0xCCFFFFFF.toInt() else a.col(R.color.m_muted)).apply { tag = "msg-quote"; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                // A file that arrived: audio and video play here, anything else is named.
                if (media != null) add(mediaChip(id, media, mine))
                // Text as TEXT, never markup: what the other side wrote arrives letter by letter.
                if (text.isNotEmpty() || media == null) add(a.label(text, 15.5f, a.col(if (mine) R.color.m_on_accent else R.color.m_text)).apply { setTextIsSelectable(true) })
                add(a.label(a.clock(ts) + if (mine) (if (pending) "  ⏱" else "  ✓") else "", 11f, if (mine) 0xCCFFFFFF.toInt() else a.col(R.color.m_muted)).apply { gravity = Gravity.END }, top = 2)
                // What arrived can be answered: the answer says which message it answers (`re`).
                if (!mine && id.isNotEmpty()) add(action("↩  " + t("conv.reply"), a.col(R.color.m_accent), "msg-reply") { showReply(id) })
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
        val of = (media["of"] as? JsonPrimitive)?.content?.toLongOrNull()
        val file = e.mediaFile(id)
        // INCOMPLETE, or not on this device (its entry came from the backup): said, not a name that does nothing on a tap.
        if (file == null || of != null) return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(content(null, name, mime, mine))
            val size = (media["size"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
            // Asked for a moment ago to my other devices and to whoever sent it ([MessengerEngine.askMissingFiles]).
            val asking = e.askingFile(id)
            val why = when {
                asking -> t("conv.fileAsking")
                of != null -> t("conv.fileIncomplete", "got" to humanSize(size), "of" to humanSize(of))
                else -> t("conv.fileMissing")
            }
            addView(a.label(why, 12.5f, if (mine) 0xE6FFFFFF.toInt() else a.col(R.color.m_text), bold = true).apply { tag = if (asking) "msg-file-asking" else if (of != null) "msg-file-incomplete" else "msg-file-missing" })
        }
        // Every file has its actions under it: share it with another app, or keep a copy in Downloads.
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(content(file, name, mime, mine))
            addView(LinearLayout(a).apply {
                gravity = Gravity.END
                val ink = a.col(if (mine) R.color.m_on_accent else R.color.m_accent)
                addView(action("⇪  " + t("conv.share"), ink, "msg-file-share") { Player.share(a, file, name, mime) })
                addView(action("⬇  " + t("conv.download"), ink, "msg-file-download") { Player.save(a, file, name, mime) })
            })
        }
    }

    private fun humanSize(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "${b / 1024} KB"
        b < 10L * 1048576 -> String.format(java.util.Locale.ROOT, "%.1f MB", b / 1048576.0)
        else -> "${b / 1048576} MB"
    }

    /** A message in one line: its text, or the name of its file. */
    private fun snippet(m: kotlinx.serialization.json.JsonObject): String =
        str(m, "text").ifEmpty { (m["media"] as? kotlinx.serialization.json.JsonObject)?.let { "📎 " + str(it, "name") } ?: "" }

    private fun action(text: String, ink: Int, id: String, run: () -> Unit) = a.label(text, 13f, ink).apply {
        tag = id; setPadding(a.px(10), a.px(6), a.px(4), a.px(2)); setOnClickListener { run() }
    }

    private fun content(file: java.io.File?, name: String, mime: String, mine: Boolean): View {
        val playable = mime.startsWith("audio/") || mime.startsWith("video/")
        if (mime.startsWith("image/") && file != null) {
            val bmp = Player.thumb(file, a.px(240))
            if (bmp != null) return android.widget.ImageView(a).apply {
                setImageBitmap(bmp); adjustViewBounds = true; maxWidth = a.px(240); maxHeight = a.px(240)
                tag = "msg-image"; contentDescription = t("conv.open") + " " + name
                setPadding(0, a.px(2), 0, a.px(4))
                setOnClickListener { Player.showImage(a, file, name, mime) }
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
