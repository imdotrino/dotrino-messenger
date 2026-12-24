package com.dotrino.messenger

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dotrino.messenger.engine.MessengerEngine
import com.dotrino.sdk.ui.DotrinoQr
import com.dotrino.sdk.ui.AddFriendSheet
import com.dotrino.sdk.Friends
import com.dotrino.sdk.Nearby
import com.dotrino.sdk.ui.DotrinoTopbar
import com.dotrino.sdk.ui.DotrinoLocale
import com.dotrino.sdk.ui.IdentityRequired
import com.dotrino.sdk.ui.QrScanView
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app: the contacts (with the requests on top) and, from there, a conversation. «Back» from
 * a conversation returns to the list; from the list, leaves. Plain native views.
 */
class MainActivity : Activity() {
    companion object {
        private const val REQ_CAMERA = 11
        private const val REQ_NOTIF = 12
        private const val REQ_PHOTO = 13
        private const val REQ_BLUETOOTH = 14
        private const val REQ_FILE = 15
        private val BLUETOOTH = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        /**
         * `#to=<key>&nick=…&card=…`: the feedback email's link so Dotrino can answer. The key and the
         * card go in base64url; the card is checked by the engine (its profile signed it).
         */
        fun peerFrom(fragment: String?): AddFriendSheet.Peer? {
            val f = fragment ?: return null
            fun param(k: String) = Regex("(?:^|&)$k=([^&]+)").find(f)?.groupValues?.get(1)
            fun b64(s: String) = String(android.util.Base64.decode(s, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP))
            val pubkey = param("to")?.let { runCatching { b64(it) }.getOrNull() } ?: return null
            if (runCatching { kotlinx.serialization.json.Json.parseToJsonElement(pubkey) }.isFailure) return null
            val nick = param("nick")?.let { java.net.URLDecoder.decode(it, "UTF-8") }?.take(40) ?: ""
            val card = param("card")?.let { c -> runCatching { kotlinx.serialization.json.Json.parseToJsonElement(b64(c)) as? kotlinx.serialization.json.JsonObject }.getOrNull() }
            return AddFriendSheet.Peer(pubkey, nick, card)
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var engine: MessengerEngine? = null
    private var open: String? = null                 // the contact whose conversation is on screen
    private var content: FrameLayout? = null
    private var status: TextView? = null
    private var rerenderQueued = false
    private var resumed = false
    private var addSheet: AddFriendSheet? = null
    private var scanDialog: Dialog? = null
    private var pendingCode: String? = null
    private var pendingPeer: AddFriendSheet.Peer? = null
    private lateinit var notify: Notify
    private var onBluetoothAsked: ((String?) -> Unit)? = null

    override fun attachBaseContext(base: Context) = super.attachBaseContext(DotrinoLocale.wrap(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        I18n.load(this)
        notify = Notify(this)
        open = savedInstanceState?.getString("open")
        pendingCode = codeIn(intent)
        pendingPeer = peerFrom(intent?.data?.fragment)
        setContentView(shell())
        offWaiting = com.dotrino.sdk.WaitingAccounts.onChange { ui.post { bar?.waiting = waitingAccounts.all() } }
        boot()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // The app already open also receives the QR link (launchMode singleTask).
        codeIn(intent)?.let { pendingCode = it; if (engine?.hasNickname == true) openAdd(it) }
        peerFrom(intent.data?.fragment)?.let { pendingPeer = it; if (engine?.hasNickname == true) openAdd(null, peer = it) }
        if (otherAccount(intent)) return
        if (engine != null && engine === Messenger.engine) fromNotice(intent) else boot()
    }

    /** The notice's chat, at its message. */
    private fun fromNotice(i: Intent) { i.getStringExtra(Notify.EXTRA_CONTACT)?.let { openConversation(it, i.getStringExtra(Notify.EXTRA_MESSAGE)) } }

    /**
     * The notice tapped is of another account than the one running: the messenger starts again with
     * it (one account per process). Only the messenger: the phone's active account stays as it was.
     */
    private fun otherAccount(i: Intent): Boolean {
        val account = i.getStringExtra(Notify.EXTRA_ACCOUNT) ?: return false
        val running = Messenger.profile?.pid ?: return false
        if (account == running) return false
        com.dotrino.sdk.ui.DotrinoApps.restart(this, i.extras)
        return true
    }

    private fun codeIn(i: Intent?): String? = i?.data?.fragment?.let { f -> Regex("add=([^&]+)").find(f)?.groupValues?.get(1)?.let(Friends::codeFromText) }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putString("open", open) }
    override fun onResume() { super.onResume(); resumed = true; engine?.active = open; if (engine == null || engine !== Messenger.engine) boot() else { startBluetooth(); readOpenChat() } }
    // While away, a ring may have given the process to another account ([Messenger.giveTo]): [boot] then starts it again with this one.
    override fun onStart() { super.onStart(); Messenger.onScreen = true }
    override fun onStop() { Messenger.onScreen = false; super.onStop() }

    /**
     * BACK TO THE APP WITH A CHAT OPEN (dueño, 2026-12-18: «¿qué pasa con el indicador de mensajes
     * nuevos?»). What arrived while away stayed unread with the chat in front, and «New» did not
     * show. Now «New» goes before it, the scroll goes there, and it is read.
     */
    private fun readOpenChat() {
        val e = engine ?: return
        val pk = open ?: return
        val first = e.firstUnread(pk) ?: return
        firstUnread = first
        conversation?.takeIf { it.pk == pk }?.newSince(first)
        notify.clear(pk)
        scope.launch { e.markRead(pk) }
    }
    override fun onPause() { resumed = false; engine?.active = null; Messenger.bluetooth?.stop(); super.onPause() }

    // ---------- Bluetooth ----------

    private fun bluetoothGranted() = BLUETOOTH.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** On screen and allowed: the Bluetooth step of the transport is on. Off in the background (the phone stops saying it is there). */
    private fun startBluetooth() { if (resumed && engine != null && bluetoothGranted()) Messenger.bluetooth?.start() }

    /**
     * Bluetooth ready for «Nearby»: asks for the permission the first time. [done] gets null when it
     * is serving, or the reason it is not: `nearbyNoPermission` or `nearbyUnavailable` (off, or none).
     */
    fun withBluetooth(done: (String?) -> Unit) {
        if (!bluetoothGranted()) { onBluetoothAsked = done; requestPermissions(BLUETOOTH, REQ_BLUETOOTH); return }
        val bt = Messenger.bluetooth ?: return done("nearbyUnavailable")
        bt.start()
        scope.launch {
            var waited = 0
            while (!bt.available && waited < 3000) { kotlinx.coroutines.delay(100); waited += 100 }
            done(if (bt.available) null else "nearbyUnavailable")
        }
    }
    override fun onDestroy() { offWaiting?.invoke(); scope.cancel(); super.onDestroy() }

    @Deprecated("Activity without AndroidX: the back button still comes here")
    override fun onBackPressed() {
        if (open != null) { closeConversation(); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------- start ----------

    private fun boot() {
        if (!IdentityRequired.check(this)) { showProblem(t("native.noIdentityApp")); return }
        scope.launch {
            try {
                // A notice opens ITS account; from the icon, the phone's active one. The ring may have
                // left this process running with another: then it starts again with the right one.
                val wanted = intent.getStringExtra(Notify.EXTRA_ACCOUNT)
                val running = Messenger.profile?.pid
                if (running != null && running != (wanted ?: Messenger.accounts(this@MainActivity).firstOrNull { it.current }?.id)) {
                    com.dotrino.sdk.ui.DotrinoApps.restart(this@MainActivity, intent.extras)
                    return@launch
                }
                val e = Messenger.boot(this@MainActivity, wanted)
                if (engine !== e) conversation = null
                engine = e
                e.active = if (resumed) open else null
                e.onChange = { rerenderSoon() }
                // How far a file got: in an open chat only its line moves; the composer is not touched.
                e.onProgress = { ui.post { if (open != null) conversation?.showProgress() else rerenderSoon() } }
                e.onSync = { ui.post { renderStatus() } }
                // The bar again, now with the profile (its button shows the account in use).
                setContentView(shell())
                PushService.register(this@MainActivity)
                waitingAccounts.keepOnly(Messenger.accounts(this@MainActivity).map { it.id })
                e.onNotice = { n -> ui.post { onNotice(n) } }
                Messenger.session?.onStatus { ui.post { renderStatus() } }
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                }
                render()
                startBluetooth()
                fromNotice(intent)
                pendingCode?.let { if (e.hasNickname) openAdd(it) }
                pendingPeer?.let { if (e.hasNickname) openAdd(null, peer = it) }
            } catch (e: Messenger.BootError) {
                when (e.code) {
                    "no-identity-app" -> { IdentityRequired.show(this@MainActivity); showProblem(t("native.noIdentityApp")) }
                    // Without a profile, it is made or adopted HERE (the app restarts with it on return).
                    "no-profile", "no-profile-keys" -> showProblem(t("native.noProfile"), profileActions = true)
                    else -> showProblem(e.message ?: e.code)
                }
            } catch (e: Exception) { showProblem(e.message ?: e.toString()) }
        }
    }

    private fun showProblem(msg: String, profileActions: Boolean = false) {
        status?.visibility = View.GONE
        val c = content ?: return
        c.removeAllViews()
        c.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(px(32), px(32), px(32), px(32))
            add(label(msg, 16f, col(R.color.m_muted)).apply { gravity = Gravity.CENTER })
            if (profileActions) {
                add(pill(t("native.createProfile"), filled = true) { com.dotrino.sdk.ui.DotrinoWebActivity.open(this@MainActivity, com.dotrino.sdk.ui.DotrinoTopbar.CREATE_URL) }
                    .apply { tag = "create-profile" }, top = 20, width = ViewGroup.LayoutParams.WRAP_CONTENT)
                add(pill(t("native.adoptProfile")) { com.dotrino.sdk.ui.DotrinoWebActivity.open(this@MainActivity, com.dotrino.sdk.ui.DotrinoTopbar.ADOPT_URL) }
                    .apply { tag = "adopt-profile" }, top = 12, width = ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            add(pill(t("store.retry"), filled = !profileActions) { boot() }.apply { tag = "retry" }, top = 20, width = ViewGroup.LayoutParams.WRAP_CONTENT)
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ---------- the frame ----------

    private fun shell(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(col(R.color.m_bg))
        fitsSystemWindows = true
        addView(topbar())
        status = label("", 13f, col(R.color.m_muted)).apply { setPadding(px(16), px(6), px(16), px(6)); visibility = View.GONE; setBackgroundColor(col(R.color.m_card2)) }
        addView(status)
        renderStatus()
        content = FrameLayout(this@MainActivity)
        addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun topbar(): View {
        val code = label("…", 13f, col(R.color.m_text), bold = true).apply {
            tag = "my-code"; contentDescription = t("topbar.copyCode")
            typeface = android.graphics.Typeface.MONOSPACE
            background = rounded(col(R.color.m_card2), px(14)); setPadding(px(10), px(6), px(10), px(6))
            setOnClickListener { openAdd(null, mine = true) }
        }
        codeChip = code
        val p = Messenger.profile
        val b = DotrinoTopbar(this, repo = "imdotrino/dotrino-messenger",
            brand = DotrinoTopbar.Brand("Messenger", R.drawable.messenger_brand), actions = listOf(code),
            // The PROFILE, as the web topbar shows it: its name and its avatar (photo or identicon).
            profile = p?.topbar()?.let { if (it.name == null) it.copy(name = engine?.nickname) else it },
        ) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://dotrino.com/"))) }
        b.waiting = waitingAccounts.all()
        bar = b
        return b.view
    }

    /** The accounts of the phone with something unread: the bar puts a circle on each ([DotrinoTopbar.waiting]). */
    private val waitingAccounts by lazy { com.dotrino.sdk.WaitingAccounts(this) }
    private var bar: DotrinoTopbar? = null
    private var offWaiting: (() -> Unit)? = null

    private var codeChip: TextView? = null

    private fun renderStatus() {
        val e = engine
        codeChip?.text = e?.pairingCode ?: "…"
        val s = Messenger.session?.status
        // What it is doing while it catches up (the PWA's `syncState`): connecting (or reconnecting),
        // then looking for messages until the queue has been opened. A normal state: not in red.
        // Offline is the error state, and it says so; a file arriving shows its own «N %» in the chat.
        val text = when (s?.state) {
            null -> t("sync.connecting")      // still starting (the profile, the session)
            "connecting" -> t(if (e?.everOnline == true) "sync.reconnecting" else "sync.connecting")
            "online" -> if (e?.fetching == true && e.arriving.isEmpty()) t("sync.fetching") else null
            else -> t("native.offline")
        }
        status?.apply {
            visibility = if (text == null) View.GONE else View.VISIBLE
            if (text != null) this.text = text
            tag = "sync-status"
        }
    }

    private fun rerenderSoon() = ui.post {
        if (rerenderQueued) return@post
        rerenderQueued = true
        ui.postDelayed({ rerenderQueued = false; render() }, 60)
    }

    /** The conversation on the screen, or null: while it is the same chat it is updated, not rebuilt. */
    private var conversation: Conversation? = null
    private val renderLock = kotlinx.coroutines.sync.Mutex()

    private fun render() {
        val e = engine ?: return
        renderStatus()
        val c = content ?: return
        scope.launch {
            // One at a time: building suspends, and two at once would put two conversations, the second
            // one over the composer already in use.
            renderLock.withLock {
                val pk = open
                val cur = conversation?.takeIf { e.hasNickname && it.pk == pk && it.isIn(c) }
                // THE OPEN CHAT STAYS (dueño, 2026-12-13: «al descargar era imposible escribir»): its
                // messages are rebuilt, the composer is not. A new one loses the focus and the keyboard.
                if (cur != null) { cur.update(); return@withLock }
                val conv = if (e.hasNickname && pk != null) Conversation(this@MainActivity, e, pk, ::closeConversation, ::openRate, firstUnread, convPlace, ::rerenderSoon) else null
                val view = when {
                    !e.hasNickname -> nicknameScreen(e)
                    conv != null -> conv.build()
                    else -> listScreen(e)
                }
                conversation = conv
                c.removeAllViews()
                c.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            addSheet?.refresh()
            Messenger.profile?.pid?.let { waitingAccounts.set(it, e.anythingUnread()) }
        }
    }

    // ---------- nickname ----------

    private fun nicknameScreen(e: MessengerEngine): View = ScrollView(this).apply {
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(24), px(40), px(24), px(24)); gravity = Gravity.CENTER_HORIZONTAL
            add(ImageView(this@MainActivity).apply { setImageResource(R.drawable.messenger_brand) }, width = px(72))
            add(label("Messenger", 26f, bold = true).apply { gravity = Gravity.CENTER }, top = 12)
            add(label(t("welcome.tagline"), 16f, col(R.color.m_muted)).apply { gravity = Gravity.CENTER }, top = 4)
            val card = card()
            card.add(label(t("welcome.intro"), 15f))
            card.add(label(t("welcome.label"), 13f, col(R.color.m_muted), bold = true), top = 14)
            val input = field(t("welcome.placeholder")).apply { tag = "nickname-input"; imeOptions = EditorInfo.IME_ACTION_DONE }
            card.add(input, top = 6)
            card.add(label(t("welcome.helper"), 13f, col(R.color.m_muted)), top = 8)
            card.add(pill(t("welcome.submit"), filled = true) {
                val n = MessengerEngine.sanitizeNickname(input.text.toString())
                if (n.isNotEmpty()) { e.nickname = n; render(); pendingCode?.let { openAdd(it) }; pendingPeer?.let { openAdd(null, peer = it) } }
            }.apply { tag = "nickname-submit" }, top = 16)
            card.add(label(t("native.welcomeInfo"), 13f, col(R.color.m_muted)), top = 14)
            add(card, top = 24)
        })
    }

    // ---------- the list ----------

    private suspend fun listScreen(e: MessengerEngine): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(12), px(12), px(12), px(96)) }
        val reqs = e.requests()
        val incoming = reqs.filter { it.dir == "in" }
        val sent = reqs.filter { it.dir == "out" }
        if (reqs.isNotEmpty()) {
            val box = card()
            box.add(label(t("requests.title") + if (incoming.isNotEmpty()) " · ${incoming.size}" else "", 13f, col(R.color.m_muted), bold = true))
            for (r in incoming) box.add(requestRow(e, r, incoming = true), top = 10)
            for (r in sent) box.add(requestRow(e, r, incoming = false), top = 10)
            col.add(box)
        }
        // PEOPLE WHO WRITE THROUGH A DEVICE OF MINE (the WhatsApp agent): a chat each, on top.
        val chats = e.chats().sortedByDescending { e.lastActivity(str(it, "publickey")) }
        if (chats.isNotEmpty()) {
            col.add(label(t("list.chats"), 18f, bold = true).apply { setPadding(px(4), 0, 0, 0); tag = "chats-title" }, top = if (reqs.isEmpty()) 4 else 20)
            for (c in chats) col.add(contactRow(e, c, id = "chat-item"), top = 8)
        }
        // MY OTHER DEVICES (the record's): a thread each, above the contacts, no request involved.
        val devices = e.ownDevices().sortedByDescending { e.lastActivity(it.pub) }
        if (devices.isNotEmpty()) {
            col.add(label(t("list.ownDevices"), 18f, bold = true).apply { setPadding(px(4), 0, 0, 0); tag = "own-devices-title" }, top = if (reqs.isEmpty() && chats.isEmpty()) 4 else 20)
            for (d in devices) col.add(contactRow(e, buildJsonObject { put("publickey", d.pub); put("nickname", d.label ?: d.pub.take(8)) }, own = true), top = 8)
        }
        // By when the chat last moved HERE (a message received, or arriving now), not by when it was written.
        val contacts = e.contacts().sortedByDescending { c -> e.lastActivity(str(c, "publickey")).takeIf { it > 0 } ?: long(c, "lastSeen") ?: 0 }
        col.add(label(t("sidebar.title"), 18f, bold = true).apply { setPadding(px(4), 0, 0, 0) }, top = if (reqs.isEmpty() && chats.isEmpty() && devices.isEmpty()) 4 else 20)
        if (contacts.isEmpty()) {
            col.add(label(t("list.emptyBefore") + " " + t("list.emptyPress") + " + " + t("list.emptyAfter"), 15f, col(R.color.m_muted)).apply { gravity = Gravity.CENTER; setPadding(px(16), px(32), px(16), px(16)) })
        }
        for (c in contacts) col.add(contactRow(e, c), top = 8)
        val fab = label("+", 30f, col(R.color.m_on_accent), bold = true).apply {
            gravity = Gravity.CENTER; tag = "add-contact"; contentDescription = t("sidebar.add")
            background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(col(R.color.m_accent)) }
            elevation = px(6).toFloat()
            setOnClickListener { openAdd(null) }
        }
        return FrameLayout(this).apply {
            addView(ScrollView(this@MainActivity).apply { addView(col) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(fab, FrameLayout.LayoutParams(px(60), px(60), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, px(20), px(24)) })
        }
    }

    private fun requestRow(e: MessengerEngine, r: Friends.Request, incoming: Boolean) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        tag = if (incoming) "request-in" else "sent-request"
        val name = r.nickname.ifEmpty { r.pubkey.take(8) + "…" }
        addView(avatar(name, r.pubkey, 36))
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(10), 0, px(8), 0)
            add(label(name + if (incoming && !r.vouched) "  · " + t("requests.stranger") else if (incoming) "  · " + t("requests.vouched") else "", 15f, bold = true))
            add(label(if (incoming) t("requests.defaultMsg") else t("requests.waiting"), 13f, col(R.color.m_muted)))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (incoming) addView(roundAction("✓", col(R.color.m_online), t("requests.accept"), "accept-request") { scope.launch { e.acceptRequest(r.pubkey) } })
        addView(roundAction("✕", col(R.color.m_danger), if (incoming) t("requests.dismiss") else t("requests.cancel"), if (incoming) "dismiss-request" else "cancel-request") {
            scope.launch { e.dismissRequest(r.pubkey, r.dir) }
        })
    }

    private fun roundAction(sym: String, color: Int, desc: String, id: String, run: () -> Unit) = label(sym, 18f, color, bold = true).apply {
        gravity = Gravity.CENTER; contentDescription = desc; tag = id
        background = rounded(col(R.color.m_card), px(20), px(1), col(R.color.m_line2))
        layoutParams = LinearLayout.LayoutParams(px(40), px(40)).apply { leftMargin = px(6) }
        setOnClickListener { run() }
    }

    private fun contactRow(e: MessengerEngine, c: JsonObject, own: Boolean = false, id: String = if (own) "own-device-item" else "contact-item"): View {
        val pk = str(c, "publickey")
        val name = str(c, "nickname")?.ifEmpty { null } ?: pk.take(8)
        val last = e.thread(pk).lastOrNull()
        val unread = e.unread(pk)
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; tag = id
            background = rounded(col(R.color.m_card), px(16)); setPadding(px(12), px(12), px(12), px(12))
            addView(FrameLayout(this@MainActivity).apply {
                addView(avatar(name, pk))
                if (e.isOnline(pk)) addView(View(this@MainActivity).apply {
                    background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(col(R.color.m_online)); setStroke(px(2), col(R.color.m_card)) }
                }, FrameLayout.LayoutParams(px(14), px(14), Gravity.BOTTOM or Gravity.END))
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(px(12), 0, px(8), 0)
                add(label(name, 16f, bold = true).apply { isSingleLine = true })
                if ((c["blocked"] as? JsonPrimitive)?.content == "true") add(label(t("list.blocked"), 12f, col(R.color.m_danger), bold = true).apply { tag = "contact-blocked" })
                // Something on its way says so in the list, not just a time that moved.
                val coming = e.arriving[pk]
                if (coming != null) add(LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL; tag = "contact-arriving"
                    addView(android.widget.ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleSmall).apply { isIndeterminate = true }, LinearLayout.LayoutParams(px(14), px(14)).apply { rightMargin = px(6) })
                    addView(label(arrivingText(coming, long = false), 14f, col(R.color.m_accent), bold = true).apply { isSingleLine = true })
                })
                // A ring said there is one and it is not here yet.
                else if (e.waitingFor(pk).isNotEmpty()) add(label(t("native.waitingShort"), 14f, col(R.color.m_accent), bold = true).apply { isSingleLine = true; tag = "contact-waiting" })
                else add(label(last?.let { l -> str(l, "text").ifEmpty { (l["media"] as? JsonObject)?.let { "📎 " + str(it, "name") } ?: "" } } ?: if (own) t("list.ownDevice") else t("list.noMessages"), 14f, col(R.color.m_muted)).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.END
                e.lastActivity(pk).takeIf { it > 0 }?.let { add(label(clock(it), 12f, col(R.color.m_muted))) }
                if (unread > 0) add(label("$unread", 12f, col(R.color.m_on_accent), bold = true).apply {
                    gravity = Gravity.CENTER; background = rounded(col(R.color.m_accent), px(10)); setPadding(px(7), px(1), px(7), px(1))
                }, top = 4, width = ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            setOnClickListener { openConversation(pk) }
        }
    }

    // ---------- navigation ----------

    /** The first message unread when the conversation opened (the «New» separator), and where its scroll is. */
    private var firstUnread: String? = null
    private val convPlace = Conversation.Place()

    fun openConversation(pk: String, message: String? = null) {
        // Noted BEFORE marking it read: the conversation starts there (owner, 2026-12-04).
        val th = engine?.thread(pk).orEmpty()
        // With everything read, the notice's message is still the one pointed at.
        firstUnread = engine?.firstUnread(pk) ?: message?.takeIf { id -> th.any { str(it, "id") == id } }
        convPlace.pk = null; conversation = null
        open = pk
        engine?.active = if (resumed) pk else null
        notify.clear(pk)
        scope.launch { engine?.markRead(pk); engine?.sendHelloTo(pk) }
        render()
    }

    private fun closeConversation() { open = null; engine?.active = null; render() }

    /**
     * «Add contact», the ecosystem's sheet (dotrino-native `AddFriendSheet`); [mine] = straight to
     * «My code» (the chip of the bar: to show mine, not type theirs). «Nearby» goes over Bluetooth
     * when it is allowed and on, and over the local network always.
     */
    private fun openAdd(code: String?, mine: Boolean = false, peer: AddFriendSheet.Peer? = null) {
        val e = engine ?: return
        pendingCode = null
        pendingPeer = null
        addSheet?.dialog?.dismiss()
        val s = AddFriendSheet(this, e.friends, scope, "https://messenger.dotrino.com/", code,
            if (mine) AddFriendSheet.TAB_MINE else AddFriendSheet.TAB_CODE, peer, ::openScanner,
            nearby = { on -> Nearby(this, if (on) Messenger.bluetooth else null) },
            prepareBluetooth = { done -> withBluetooth { why -> done(why == null) } },
            palette = AddFriendSheet.Palette(col(R.color.m_card), col(R.color.m_card2), col(R.color.m_text), col(R.color.m_muted),
                col(R.color.m_line2), col(R.color.m_accent), col(R.color.m_on_accent), col(R.color.m_danger)))
        addSheet = s
        s.onClosed = { if (addSheet === s) addSheet = null }
        s.show()
    }

    private fun openRate(pk: String) {
        val e = engine ?: return
        RateSheet(this, e, pk).show()
    }

    private fun onNotice(n: MessengerEngine.Notice) {
        // On screen and in that conversation: nothing to announce.
        if (resumed && n.kind == "message" && open == n.fromPubkey) return
        notify.show(n)
    }

    // ---------- scanning ----------

    private fun openScanner() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA); return
        }
        val view = QrScanView(this)
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.setContentView(FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(label(t("native.scanTitle"), 18f, 0xFFFFFFFF.toInt(), bold = true).apply { setPadding(px(20), px(20), px(20), px(20)) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            addView(pill(t("add.close")) { d.dismiss() }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = px(40) })
        })
        d.setOnDismissListener { view.stop(); scanDialog = null }
        scanDialog = d
        d.show()
        view.start(onResult = { text -> d.dismiss(); onScanned(text) }, onError = { code ->
            d.dismiss()
            if (code == "no-camera-permission" || code == "no-camera") pickPhoto() else toast(code)
        })
    }

    private fun pickPhoto() {
        toast(t("native.cameraDenied"))
        startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }, REQ_PHOTO)
    }

    private fun onScanned(text: String) { addSheet?.scanned(text) }

    /** A file chosen to send: name, mime and where to read it. */
    class Picked(val uri: android.net.Uri, val name: String, val mime: String, val size: Long?)

    private var onFile: ((Picked) -> Unit)? = null

    /**
     * ADJUNTAR (dueño, 2026-12-21: «que al messenger se pueda adjuntar contenido»): the system's file
     * picker, any kind of file (photos, videos, documents), like the PWA's 📎.
     */
    fun pickFile(done: (Picked) -> Unit) {
        onFile = done
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, REQ_FILE)
    }

    private fun picked(uri: android.net.Uri): Picked {
        var name: String? = null; var size: Long? = null
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0)
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        return Picked(uri, name ?: uri.lastPathSegment ?: "archivo", contentResolver.getType(uri) ?: "application/octet-stream", size)
    }

    @Deprecated("Activity without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            val done = onFile; onFile = null
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null && done != null) done(picked(uri))
            return
        }
        if (requestCode != REQ_PHOTO || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return
        val text = DotrinoQr.decode(bmp)
        addSheet?.scanned(text)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) openScanner() else pickPhoto()
        }
        if (requestCode == REQ_BLUETOOTH) {
            val done = onBluetoothAsked ?: return
            onBluetoothAsked = null
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) withBluetooth(done) else done("nearbyNoPermission")
        }
    }

    // ---------- small ----------

    fun clock(ts: Long): String {
        val d = Date(ts)
        val sameDay = SimpleDateFormat("yyyyMMdd", Locale.ROOT).let { it.format(d) == it.format(Date()) }
        return SimpleDateFormat(if (sameDay) "HH:mm" else "dd/MM HH:mm", Locale.getDefault()).format(d)
    }

    fun launch(block: suspend () -> Unit) = scope.launch { block() }
}

fun str(o: JsonObject?, k: String): String = (o?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
fun long(o: JsonObject?, k: String): Long? = (o?.get(k) as? JsonPrimitive)?.content?.toLongOrNull()
