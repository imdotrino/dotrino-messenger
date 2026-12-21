import DotrinoNative
import Foundation

/// The transport is `FriendsTransport` (dotrino-native): the sealed session, or two engines wired
/// to each other in the tests.
typealias Transport = FriendsTransport
/// Small per-account values (nickname, requests): `KeyValueStore` of dotrino-native.
typealias Kv = KeyValueStore
typealias MemoryKv = MemoryKeyValueStore

/// THE HISTORY: one thread per contact, entries `{ id, dir, text, ts, pending?, _read? }` — the
/// PWA's shape. Same as `Threads` in Kotlin.
protocol Threads: AnyObject {
    func list(_ pubkey: String) -> [JSON]
    func threads() -> [String]
    func put(_ pubkey: String, _ entry: JSON)
}

/// The history in the app's store; thread keys are the contacts' keys, like the PWA's, so the
/// vault backup reconciles them. [onWrite]: something was written (the backup uploads it soon).
final class MessengerThreads: Threads {
    private let store: DotrinoStore
    private let onWrite: () -> Void
    init(_ store: DotrinoStore, onWrite: @escaping () -> Void = {}) { self.store = store; self.onWrite = onWrite }
    func list(_ pubkey: String) -> [JSON] { (try? store.listThread(pubkey)) ?? [] }
    func threads() -> [String] { (try? store.threadKeys()) ?? [] }
    func put(_ pubkey: String, _ entry: JSON) { try? store.appendMessage(pubkey, entry); onWrite() }
}

final class MemoryThreads: Threads {
    private var m: [String: [JSON]] = [:]
    private var order: [String] = []
    func list(_ pubkey: String) -> [JSON] { m[pubkey] ?? [] }
    func threads() -> [String] { order }
    func put(_ pubkey: String, _ entry: JSON) {
        if m[pubkey] == nil { order.append(pubkey) }
        var l = m[pubkey] ?? []
        if let i = l.firstIndex(where: { $0["id"] == entry["id"] }) { l[i] = entry } else { l.append(entry) }
        m[pubkey] = l
    }
}

final class DefaultsKv: KeyValueStore {
    private let d: UserDefaults
    private let prefix: String
    init(account: String) { d = .standard; prefix = "messenger.\(account)." }
    func get(_ key: String) -> String? { d.string(forKey: prefix + key) }
    func set(_ key: String, _ value: String?) { if let value { d.set(value, forKey: prefix + key) } else { d.removeObject(forKey: prefix + key) } }
}

/// THE MESSENGER, without a screen: the same port of the PWA's `threadsStore` (protocol 2) as
/// `MessengerEngine.kt`. Friends — requests, who wrote it, writing to every device of an account —
/// are `Friends` of dotrino-native (the port of `@dotrino/profile/friends`); this keeps the
/// conversations: threads, DM, HELLO, ratings, and the fixed Dotrino contact. An actor.
actor MessengerEngine {
    static let protocolVersion = 2
    /// THE DOTRINO ACCOUNT: a fixed contact of every messenger, like the PWA's (`DOTRINO_ACCOUNT` in
    /// `src/services/friends.js`) and `MessengerEngine.kt`. Dotrino answers there what is asked by
    /// email, so it cannot be removed or blocked: if it is missing, it comes back. It is the key of
    /// the PROFILE: any of its devices writes, recognised by a card signed by this key.
    static let dotrinoAccount = #"{"key_ops":["verify"],"ext":true,"kty":"EC","x":"McyhKieRw_Jcl3TY9EvLovL-ALzGoWqMOrfnFjT7XpA","y":"V7tfpDWN37tPnhXnIFUlMaTepcTzzxPWTj_72PkpKPw","crv":"P-256"}"#

    typealias Request = Friends.Request
    struct Notice: Sendable { let kind: String, id: String, fromPubkey: String, fromNickname: String, text: String; var vouched = false }
    struct EngineError: Error, CustomStringConvertible { let description: String; let code: String }

    nonisolated static func sanitizeNickname(_ s: String?) -> String { Friends.sanitizeNickname(s) }
    nonisolated static func sanitizeMessage(_ s: String?) -> String {
        String((s ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(1000))
    }

    private let transport: Transport
    private let peers: PeerBook
    private let threads: Threads
    private let kv: Kv
    private let reputation: Reputation?
    /// Where the files that arrive are kept (one per message, named by its id). Not in the thread: the
    /// thread goes to the vault backup, and a video does not belong there. nil = files are not kept.
    nonisolated let mediaDir: URL?
    /// The friends of the ecosystem: the inbox, the code and the sending live there.
    nonisolated let friends: Friends
    nonisolated let mine: Compat.Declaration
    /// The fixed contact: `dotrinoAccount` (another key only in tests).
    nonisolated let pinnedAccount: String
    private var greeted = Set<String>()
    private var outbox: [JSON] = []
    private var offs: [() -> Void] = []

    private(set) var peerCompat: [String: String] = [:]
    /// A file on its way in parts, per chat (the contact's account, or my device): «receiving… N %».
    /// `processing`: every part is here and the message is being opened and kept (seconds for a
    /// video); the bubble stays until it shows (dueño, 2026-12-10: «después de finalizar con la carga
    /// la carga desaparece y demora varios segundos en aparecer el mensaje, es inquietante»).
    /// BY WHERE IT COMES AND WHY IT DOES NOT ARRIVE (dueño, 2026-12-16: «una burbuja que explique qué
    /// pasa con el archivo, por qué no llega o cómo va llegando»). `via` is the road the pillar saw; a
    /// failure stays in the chat with its `code`; `retrying`: the sender resends it another way.
    struct Arriving: Sendable, Equatable {
        let id: String; let got: Int; let of: Int; var processing = false; var since: Int64 = nowMs()
        var via = "proxy"; var failed = false; var code: String? = nil; var status: Int? = nil; var retrying = false
        /// Parts stopped coming and the missing ones are being asked for (1 to 3).
        var asking = 0
    }
    /// One being resent waits this for the resend; one that is over stays this long in the chat.
    static let resendWaitSeconds: Double = 120
    static let failedShowSeconds: Double = 10 * 60
    private(set) var arriving: [String: Arriving] = [:]
    private var arrivingThread: [String: String] = [:]
    var active: String?

    private var onChange: @Sendable () -> Void = {}
    private var onNotice: @Sendable (Notice) -> Void = { _ in }

    init(transport: Transport, profile: Profile, peers: PeerBook, threads: Threads, kv: Kv, version: String, reputation: Reputation? = nil, pinnedAccount: String = MessengerEngine.dotrinoAccount, mediaDir: URL? = nil) {
        self.transport = transport; self.peers = peers; self.threads = threads; self.kv = kv; self.reputation = reputation
        self.mediaDir = mediaDir
        self.pinnedAccount = pinnedAccount
        let mine = Compat.declare(product: "messenger", version: version, protocolVersion: Self.protocolVersion)
        self.mine = mine
        let nick: @Sendable () -> String = { [kv] in kv.get("nickname") ?? "" }
        friends = Friends(transport: transport, profile: profile, peers: peers, kv: kv, nickname: nick, version: mine.json,
                          pinned: [.init(publickey: pinnedAccount, nickname: "Dotrino")])
    }

    func setHandlers(onChange: @escaping @Sendable () -> Void, onNotice: @escaping @Sendable (Notice) -> Void) {
        self.onChange = onChange; self.onNotice = onNotice
    }
    private func changed() { onChange() }
    private func notice(_ n: Notice) { onNotice(n) }

    /// What Friends says, the messenger turns into its own: a notice, the outbox, the thread that moves, the version.
    private func installHooks() async {
        var h = Friends.Hooks()
        h.onChange = { [weak self] in Task { await self?.changed() } }
        h.onRequest = { [weak self] r in await self?.notice(Notice(kind: "request", id: "request-\(r.pubkey)", fromPubkey: r.pubkey, fromNickname: r.nickname.isEmpty ? String(r.pubkey.prefix(8)) : r.nickname, text: "", vouched: r.vouched)) }
        h.onFriend = { [weak self] _ in await self?.flushOutbox() }
        h.onMoved = { [weak self] from, to in await self?.moveThread(from, to) }
        h.onProfile = { [weak self] pk, payload in await self?.noteVersion(pk, payload) }
        h.isVouched = { [weak self] pk in await self?.isVouched(pk) ?? false }
        await friends.setHooks(h)
    }
    /// Opening a chat (or coming back to it) asks for the files its messages have and this device does not (`askMissingFiles`).
    func setActive(_ pk: String?) {
        active = pk
        if let pk { Task { await askMissingFiles(pk) } }
    }

    /** Stops listening and renewing the code (the app is starting again with another profile). */
    func stop() async {
        offs.forEach { $0() }; offs.removeAll()
        await friends.stop()
    }

    /// PONERSE AL DÍA, A LA VISTA (dueño, 2026-12-08: «abro la notificación y no hay nada […] que
    /// haya un mensaje que diga que está reconectando, buscando mensajes»), like `MessengerEngine.kt`.
    /// The session is online once the proxy answered `identified`, which it sends AFTER handing over
    /// the offline queue; what came in it is still being opened. So: true from online until
    /// `quietSeconds` pass with nothing new. A file starting to arrive ends it (its «N %» takes over).
    private(set) var fetching = false
    /// Online at least once: the next «connecting» is a reconnection.
    private(set) var everOnline = false
    static let quietSeconds: Double = 2
    private var quietTask: Task<Void, Never>?

    private func beganOnline() { everOnline = true; fetching = true; changed(); settleSoon() }
    private func noteMessage() { if fetching { settleSoon() } }
    private func settleSoon() {
        quietTask?.cancel()
        quietTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(MessengerEngine.quietSeconds * 1_000_000_000))
            if !Task.isCancelled { await self?.settled() }
        }
    }
    private func settled() { if fetching { fetching = false; changed() } }
    private func stopFetching() { quietTask?.cancel(); settled() }

    func start() async {
        await installHooks()
        offs.append(transport.onMessage { [weak self] m in Task { await self?.noteMessage(); await self?.handle(m) } })
        offs.append(transport.onIncoming { [weak self] a in Task { await self?.stopFetching(); await self?.onArriving(a) } })
        offs.append(transport.onOnline { [weak self] in Task { await self?.beganOnline(); await self?.whenOnline() } })
        offs.append(transport.onPeerGone { [weak self] t in Task { await self?.peerGone(t) } })
        if transport.isOnline { Task { await whenOnline() } }
    }

    /// LO QUE ESTÁ LLEGANDO (dueño, 2026-12-05: «si está sincronizando algo, no debería aparecer en
    /// el chat algo como (...)?»). Who it is from, as a message (`Friends.sender`): a stranger shows nothing.
    private func onArriving(_ a: SealedSession.Arriving) async {
        let key: String
        if let k = arrivingThread[a.id] { key = k } else {
            guard let who = await friends.sender(a), let k = who.own?.pub ?? who.contact?["publickey"]?.string else { return }
            arrivingThread[a.id] = k; key = k
        }
        // CADA AVISO VA EN SU Task y el actor se reentra en el `await` de arriba: llegan aquí
        // desordenados (dueño, 2026-12-06: «Recibiendo un archivo… 66 %» pegado debajo de un video
        // que ya había llegado). Lo terminado se recuerda y no vuelve, y el aviso no retrocede.
        if a.failed {
            noteDone(a.id)
            arrivingThread[a.id] = nil
            arriving[key] = Arriving(id: a.id, got: a.got, of: a.of, via: a.via, failed: true, code: a.code ?? "failed", status: a.status, retrying: a.retrying)
            print("[messenger] a message did not arrive by \(a.via): \(a.code ?? "?")\(a.status.map { " (\($0))" } ?? "")\(a.retrying ? ", the sender resends it another way" : "")")
            changed()
            forgetFailed(key: key, id: a.id, retrying: a.retrying)
            return
        }
        if a.done {
            guard !arrivingDone.contains(a.id) else { return }
            noteDone(a.id)
            arrivingThread[a.id] = nil
            arriving[key] = Arriving(id: a.id, got: a.of, of: a.of, processing: true, since: arriving[key]?.since ?? nowMs(), via: a.via)
            changed()
            let id = a.id
            Task { [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(MessengerEngine.processingSeconds * 1_000_000_000))
                await self?.forgetIfNeverShows(key: key, id: id)
            }
            return
        }
        if arrivingDone.contains(a.id) { return }
        if let cur = arriving[key], cur.id == a.id, cur.got >= a.got, cur.asking == a.asking { return }
        let prev = arriving[key]
        arriving[key] = Arriving(id: a.id, got: a.got, of: a.of, since: prev == nil || prev!.failed ? nowMs() : prev!.since, via: a.via, asking: a.asking)
        changed()
        // Lo que deja de recibir partes no se queda «recibiendo» para siempre: dotrino-native solo
        // caduca un mensaje a medias cuando llega OTRA parte.
        let (id, got) = (a.id, a.got)
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(MessengerEngine.arrivingStallSeconds * 1_000_000_000))
            await self?.forgetIfStalled(key: key, id: id, got: got)
        }
    }

    /// Los mensajes en partes ya terminados (llegaron o fallaron), los últimos 256.
    private var arrivingDone = Set<String>()
    private var arrivingDoneOrder: [String] = []
    static let arrivingStallSeconds: Double = 5 * 60
    /// Lo «abriendo» que no se vuelve mensaje en este plazo se quita.
    static let processingSeconds: Double = 60

    /// «Processing» that never becomes a message (a file that did not open) does not stay forever.
    private func forgetIfNeverShows(key: String, id: String) {
        guard let cur = arriving[key], cur.id == id, cur.processing else { return }
        arriving[key] = nil
        print("[messenger] a whole message never showed in its chat")
        changed()
    }

    /// The message that was «processing» in `pk`'s chat is there now: the bubble goes.
    private func landed(_ pk: String) {
        guard arriving[pk]?.processing == true || arriving[pk]?.failed == true else { return }
        arriving[pk] = nil
        changed()
    }

    /// WHEN THE CHAT LAST MOVED, for the order of the list (dueño, 2026-12-10: «los chats se ordenan
    /// de acuerdo a la recepción de mensajes»): when a message ARRIVED here (`rx`), not when it was
    /// written. Something arriving right now counts as now.
    func lastActivity(_ pk: String) -> Int64 {
        let inThread = threads.list(pk).map { $0["rx"]?.int ?? $0["ts"]?.int ?? 0 }.max() ?? 0
        return max(inThread, arriving[pk]?.since ?? 0)
    }

    private func noteDone(_ id: String) {
        guard arrivingDone.insert(id).inserted else { return }
        arrivingDoneOrder.append(id)
        if arrivingDoneOrder.count > 256 { arrivingDone.remove(arrivingDoneOrder.removeFirst()) }
    }

    private func forgetIfStalled(key: String, id: String, got: Int) {
        guard var cur = arriving[key], cur.id == id, cur.got == got, !cur.failed else { return }
        noteDone(id)
        arrivingThread[id] = nil
        // It stays in the chat saying so, instead of vanishing.
        cur.failed = true; cur.code = "mailbox-stalled"
        arriving[key] = cur
        print("[messenger] a file stopped arriving at part \(got)")
        changed()
        forgetFailed(key: key, id: id, retrying: false)
    }

    /// A failure stays in the chat a while: one being resent waits for the resend and then says the
    /// sender did not; one that is over stays a while (or until something else comes in that chat).
    private func forgetFailed(key: String, id: String, retrying: Bool) {
        Task { [weak self] in
            if retrying {
                try? await Task.sleep(nanoseconds: UInt64(MessengerEngine.resendWaitSeconds * 1_000_000_000))
                guard let self, await self.resendTimedOut(key: key, id: id) else { return }
            }
            try? await Task.sleep(nanoseconds: UInt64(MessengerEngine.failedShowSeconds * 1_000_000_000))
            await self?.dropFailed(key: key, id: id)
        }
    }
    private func resendTimedOut(key: String, id: String) -> Bool {
        guard var cur = arriving[key], cur.id == id, cur.failed, cur.retrying else { return false }
        cur.retrying = false; cur.code = "resend-timeout"; cur.status = nil
        arriving[key] = cur
        print("[messenger] the sender did not resend it")
        changed()
        return true
    }
    private func dropFailed(key: String, id: String) {
        guard let cur = arriving[key], cur.id == id, cur.failed, !cur.retrying else { return }
        arriving[key] = nil
        changed()
    }

    private func peerGone(_ t: String) async { greeted.remove(t); await friends.markOffline(t) }

    private func whenOnline() async {
        await friends.refreshCode()
        for c in await friends.contacts() { if let pk = c["publickey"]?.string { await sendHello(to: pk) } }
        await flushOutbox()
        if let pk = active { await askMissingFiles(pk) }
        onChange()
    }

    // MARK: account values

    var nickname: String { kv.get("nickname") ?? "" }
    func setNickname(_ v: String) { kv.set("nickname", String(Self.sanitizeNickname(v).prefix(40))); onChange() }
    var hasNickname: Bool { !nickname.isEmpty }

    // MARK: what the screen reads

    func contacts() async -> [JSON] { await friends.contacts() }

    /// Is it the Dotrino account (the fixed contact)?
    nonisolated func isPinned(_ pk: String?) -> Bool { friends.isPinned(pk) }

    /// Block or unblock someone: private, in the address book (travels to the vault), never published. Not Dotrino.
    func setBlocked(_ pk: String, _ blocked: Bool) throws {
        if isPinned(pk) { throw EngineError(description: "the Dotrino account cannot be blocked", code: "pinned-contact") }
        try peers.setBlocked(pk, blocked); onChange()
    }
    func isBlocked(_ pk: String) async -> Bool { await friends.isBlocked(pk) }
    /// Whether there is any device to write to (Dotrino has none until it writes first).
    func canWrite(_ pk: String) async -> Bool {
        if await ownDevice(pk) != nil { return true }
        return await !friends.recipientsOf(pk).isEmpty
    }

    // MARK: my other devices (the record's)

    /// MY OTHER DEVICES: the members of the record (`Friends.ownDevices`). Each one is a thread, with no
    /// friend request: the record already says they are mine. A console of my PC writes here
    /// (`dotrino-terminal send`), and what I answer it reads with `dotrino-terminal inbox`.
    func ownDevices() async -> [Friends.OwnDevice] { await friends.ownDevices() }
    /// The device of a thread: of its own, or of the person who writes through it (`chats`).
    func ownDevice(_ pk: String?) async -> Friends.OwnDevice? { await friends.ownDevice(pk.map { Chat.device(of: $0) }) }

    /// ONE THREAD PER PERSON IN A DEVICE OF MINE (dueño, 2026-12-11: «mejor que se cree un chat»): the
    /// WhatsApp agent is a device of the account that speaks for many people, and each message of its
    /// says whose it is (`chat: { id, title }`). The thread's key is the same as in the PWA
    /// (src/utils/chat.js): the history travels between them in the backup.
    func chats() async -> [(key: String, title: String)] {
        var out: [(key: String, title: String)] = []
        for k in threads.threads() where Chat.id(of: k) != nil && !threads.list(k).isEmpty {
            if await ownDevice(k) != nil { out.append((k, chatTitle(k))) }
        }
        return out
    }

    /// The title of a chat: the one of the last message that brought it.
    func chatTitle(_ key: String) -> String { thread(key).last { $0["chat"]?.string != nil }?["chat"]?.string ?? Chat.id(of: key) ?? "" }

    /// The `chat` that goes on the wire with what is written in the thread `key`; nil in an ordinary one.
    private func chatOf(_ key: String) -> JSON? {
        Chat.id(of: key).map { ["id": .string($0), "title": .string(chatTitle(key))] }
    }

    /// The file kept for message `id` (nil if none arrived, or files are not kept). It keeps the
    /// extension of its `name`: the system player tells the format of a local file by it.
    nonisolated func mediaFile(_ id: String, name: String) -> URL? {
        guard let dir = mediaDir else { return nil }
        let u = dir.appendingPathComponent(Self.fileName(id, name))
        return FileManager.default.fileExists(atPath: u.path) ? u : nil
    }
    nonisolated static func fileName(_ id: String, _ name: String) -> String {
        let ext = (name as NSString).pathExtension.lowercased()
        let ok = !ext.isEmpty && ext.count <= 8 && ext.unicodeScalars.allSatisfy { CharacterSet.alphanumerics.contains($0) && $0.isASCII }
        return safeName(id) + (ok ? "." + ext : "")
    }
    nonisolated static func safeName(_ id: String) -> String {
        String(String(id.unicodeScalars.map { CharacterSet.alphanumerics.contains($0) || "._-".unicodeScalars.contains($0) ? Character($0) : "_" }).prefix(80))
    }
    func isOnline(_ pk: String) async -> Bool { await friends.isOnline(pk) }
    func thread(_ pk: String) -> [JSON] { threads.list(pk).sorted { ($0["ts"]?.int ?? 0) < ($1["ts"]?.int ?? 0) } }
    /// THE FIRST UNREAD, as the PWA (`firstUnreadOf`): only what came AFTER the last message read or
    /// sent. An old one that arrived unmarked (backup, another device) put «New» far back.
    func firstUnread(_ pk: String) -> String? {
        let th = thread(pk)
        var i = th.count
        while i > 0, th[i - 1]["dir"]?.string == "in", th[i - 1]["_read"]?.bool != true { i -= 1 }
        return i < th.count ? th[i]["id"]?.string : nil
    }
    func unread(_ pk: String) -> Int { threads.list(pk).filter { $0["dir"]?.string == "in" && $0["_read"]?.bool != true }.count }
    func requests() async -> [Request] { await friends.requests }
    var pairingCode: String? { get async { await friends.code } }

    // MARK: friends (dotrino-native `Friends`)

    /// Redeem someone's code and send a CONTACT REQUEST. Throws `own`, `offline` or `invalid` (`Friends.FriendsError`).
    func addByCode(_ code: String, alias: String) async throws { try await friends.requestByCode(code, alias: alias) }
    /// A contact request to the key of a LINK (`#to=…`): with their card it goes to every device of the account.
    func addByLink(pubkey: String, alias: String, card: JSON?) async throws { try await friends.request(pubkey: pubkey, alias: alias, card: card) }
    func acceptRequest(_ pubkey: String) async { await friends.accept(pubkey) }
    func dismissRequest(_ pubkey: String, dir: String) async { await friends.dismiss(pubkey, dir: dir) }

    // MARK: sending

    /// To a contact, to every device of their account; to one of my devices, to its record key.
    private func sendToContact(_ pubkey: String, _ payload: JSON, quiet: Bool = false) async throws {
        if await ownDevice(pubkey) != nil { try await friends.sendOwn(Chat.device(of: pubkey), payload, quiet: quiet); return }
        try await friends.send(pubkey, payload, quiet: quiet)
    }

    /// `re`: the message this one answers («Responder», dueño 2026-12-06). It travels as `re: <mid>`:
    /// the PC's console that sent that message gets the answer typed in (dotrino-terminal).
    func sendDM(_ pubkey: String, _ text: String, re: String? = nil) async throws {
        let t = Self.sanitizeMessage(text)
        if t.isEmpty { return }
        if await ownDevice(pubkey) == nil {
            guard (try? peers.get(pubkey))?["isContact"]?.bool == true else { throw EngineError(description: "not a contact", code: "not-contact") }
            if await friends.recipientsOf(pubkey).isEmpty { throw EngineError(description: "no device of this account is known yet", code: "no-devices") }
        }
        let id = UUID().uuidString.lowercased(), ts = nowMs()
        var entry: [String: JSON] = ["id": .string(id), "dir": "out", "text": .string(t), "ts": .int(ts), "pending": true]
        var item: [String: JSON] = ["pubkey": .string(pubkey), "entryId": .string(id), "text": .string(t), "ts": .int(ts)]
        var copy: [String: JSON] = ["mid": .string(id), "text": .string(t), "ts": .int(ts)]
        if let re { entry["re"] = .string(re); item["re"] = .string(re); copy["re"] = .string(re) }
        threads.put(pubkey, .object(entry))
        onChange()
        _ = await deliver(.object(item))
        await copyToOwn(pubkey, copy)
    }

    /// MANDAR UN ARCHIVO (dueño, 2026-12-21: «que al messenger se pueda adjuntar contenido»), like the
    /// PWA's `sendFile`: the file goes AS IS, with what is typed as its caption. It is kept on this
    /// device first (the chat shows it, and `giveFile` can give it later); the outbox keeps only the
    /// message id and reads the bytes again on each try. Up to `fileGiveMaxBytes`: the transport carries
    /// up to 25 MB live, and a bigger one would not fit in memory as base64 on a phone.
    func sendFile(_ pubkey: String, name: String, mime: String, bytes: Data, caption: String = "", re: String? = nil) async throws {
        if bytes.isEmpty { throw EngineError(description: "the file is empty", code: "file-empty") }
        if bytes.count > Self.fileGiveMaxBytes { throw EngineError(description: "the file is \(bytes.count) bytes: up to \(Self.fileGiveMaxBytes) go", code: "file-too-big") }
        if await ownDevice(pubkey) == nil {
            guard (try? peers.get(pubkey))?["isContact"]?.bool == true else { throw EngineError(description: "not a contact", code: "not-contact") }
            if await friends.recipientsOf(pubkey).isEmpty { throw EngineError(description: "no device of this account is known yet", code: "no-devices") }
        }
        let id = UUID().uuidString.lowercased(), ts = nowMs()
        guard let media = keepFile(id, Self.wireFile(name, mime, bytes)) else { throw EngineError(description: "this device has no place for files", code: "no-media-dir") }
        let t = Self.sanitizeMessage(caption)
        var entry: [String: JSON] = ["id": .string(id), "dir": "out", "text": .string(t), "ts": .int(ts), "pending": true, "media": media]
        var item: [String: JSON] = ["pubkey": .string(pubkey), "entryId": .string(id), "text": .string(t), "ts": .int(ts), "file": true]
        var copy: [String: JSON] = ["mid": .string(id), "text": .string(t), "ts": .int(ts)]
        if let re { entry["re"] = .string(re); item["re"] = .string(re); copy["re"] = .string(re) }
        threads.put(pubkey, .object(entry))
        onChange()
        _ = await deliver(.object(item))
        guard let file = fileOf(pubkey, id) else { return }
        copy["file"] = file
        await copyToOwn(pubkey, copy)
    }

    private static func wireFile(_ name: String, _ mime: String, _ bytes: Data) -> JSON {
        ["name": .string(name), "mime": .string(mime), "size": .int(Int64(bytes.count)), "data": .string(bytes.base64EncodedString())]
    }

    /// The file of my message `id` in `pubkey`'s chat as it travels, read again from this device.
    private func fileOf(_ pubkey: String, _ id: String) -> JSON? {
        guard let e = threads.list(pubkey).first(where: { $0["id"]?.string == id }), let md = e["media"],
              let name = md["name"]?.string, let url = mediaFile(id, name: name), let bytes = try? Data(contentsOf: url) else { return nil }
        return Self.wireFile(name, md["mime"]?.string ?? "application/octet-stream", bytes)
    }

    /// A COPY TO MY OTHER DEVICES of what I send a friend (dueño, 2026-12-05: «un mensaje mío no me
    /// llegó a mí mismo en otro dispositivo»): sealed to each device of the record, without ringing;
    /// live if it is connected, else in the 24 h queue. The other one puts it in the chat as mine
    /// (`DM_COPY`). Not for my own devices: that conversation is already between them. What I write in a
    /// person's chat (`chats`) does go to the others; the device that speaks for them already got it.
    private func copyToOwn(_ pubkey: String, _ msg: [String: JSON]) async {
        let chat = chatOf(pubkey), to = Chat.device(of: pubkey)
        if chat == nil, await ownDevice(pubkey) != nil { return }
        var payload = msg
        payload["type"] = "DM_COPY"; payload["to"] = .string(to)
        if let chat { payload["chat"] = chat }
        for d in await friends.ownDevices() where d.pub != to {
            do { try await friends.sendOwn(d.pub, .object(payload), quiet: true) }
            catch { print("[messenger] copy to my device \(d.label ?? String(d.pub.prefix(8))) failed: \(error)") }
        }
    }

    private func deliver(_ item: JSON) async -> Bool {
        guard let pk = item["pubkey"]?.string, let id = item["entryId"]?.string else { return false }
        // A file is read again from this device on each try: the outbox does not keep the bytes. One
        // that is no longer here cannot go, and retrying would not bring it back: it is said and dropped.
        var file: JSON? = nil
        if item["file"]?.bool == true {
            guard let f = fileOf(pk, id) else { print("[messenger] the file of \(id) is no longer on this device: not sent"); return false }
            file = f
        }
        do {
            var dm: [String: JSON] = ["type": "DM", "text": item["text"]!, "ts": item["ts"]!, "mid": .string(id)]
            if let file { dm["file"] = file }
            if let re = item["re"]?.string { dm["re"] = .string(re) }
            if let chat = chatOf(pk) { dm["chat"] = chat }
            try await sendToContact(pk, .object(dm))
            update(pk, id) { $0["pending"] = false }
            return true
        } catch {
            if !outbox.contains(where: { $0["entryId"]?.string == id }) { outbox.append(item) }
            return false
        }
    }

    private func flushOutbox() async {
        if outbox.isEmpty { return }
        let pending = outbox; outbox = []
        for item in pending { _ = await deliver(item) }
    }

    private func update(_ pk: String, _ id: String, _ f: (inout [String: JSON]) -> Void) {
        guard var e = threads.list(pk).first(where: { $0["id"]?.string == id })?.object else { return }
        f(&e); threads.put(pk, .object(e)); onChange()
    }

    func markRead(_ pk: String) {
        for e in threads.list(pk) where e["dir"]?.string == "in" && e["_read"]?.bool != true {
            var o = e.object!; o["_read"] = true; threads.put(pk, .object(o))
        }
        onChange()
    }

    /// Presence: token, nickname and card. Queued quietly if they are offline.
    func sendHello(to pk: String) async {
        // An account with no known device (Dotrino before it writes) has nobody to greet.
        if await friends.recipientsOf(pk).isEmpty { return }
        try? await sendToContact(pk, await friends.me("HELLO"), quiet: true)
    }

    // MARK: receiving

    private func handle(_ m: SealedSession.Message) async {
        // Sealed, authenticated, not blocked, and the friend requests: `Friends`.
        guard let r = await friends.receive(m), !r.handled else { return }
        // One of MY devices (the record says so): a thread of its own, no friendship involved.
        if let own = r.who.own {
            switch m.payload["type"]?.string {
            case "DM":
                if let chat = Chat.read(m.payload["chat"]) { await onDM(m, Chat.key(own.pub, chat.id), chat.title, chat: chat.title) }
                else if m.payload["chat"] == nil { await onDM(m, own.pub, own.label ?? String(own.pub.prefix(8))) }
                // Not into the device's thread: it would be read as if the device had said it.
                else { print("[messenger] a chat that could not be read: message dropped") }
            case "DM_ACK": onAck(m)
            case "DM_COPY": await onCopy(m)
            // My device asks for a file it does not have: from any chat of mine.
            case Self.fileAsk:
                if let id = m.payload["id"]?.string { await giveFile(id, threads.threads()) { [friends] p in try await friends.sendOwn(own.pub, p, quiet: true) } }
            case Self.fileGive: takeFile(m, threads.threads())
            default: break
            }
            return
        }
        guard let c = r.who.contact, let cpk = c["publickey"]?.string else { return }   // a stranger's message goes nowhere
        switch m.payload["type"]?.string {
        case "HELLO": await onHello(m, r.who)
        case "DM": await onDM(m, cpk, c["nickname"]?.string ?? String(cpk.prefix(8)))
        case "DM_ACK": onAck(m)
        // A contact asks only for what is in ITS chat, and what it gives goes only there.
        case Self.fileAsk:
            if let id = m.payload["id"]?.string { await giveFile(id, [cpk]) { [weak self] p in try await self?.sendToContact(cpk, p, quiet: true) } }
        case Self.fileGive: takeFile(m, [cpk])
        case "RATING_QUERY": await onRatingQuery(m, c)
        case "RATING_REPLY": onRatingReply(m)
        default: break
        }
    }

    /// Their version (§14): noted, not blocking — talking to a version that does not understand looks like silence.
    private func noteVersion(_ pk: String, _ payload: JSON) {
        let v = Compat.check(mine: mine, theirs: payload["v"])
        if v.compatible { peerCompat[pk] = nil } else { peerCompat[pk] = v.code == "undeclared" ? "unknown" : "incompatible" }
    }

    /// A contact kept by a device key moved to its account (`Friends.upgradeToAccount`): its thread goes with it.
    private func moveThread(_ from: String, _ to: String) {
        for e in threads.list(from) { threads.put(to, e) }
        if active == from { active = to }
    }

    private func onHello(_ m: SealedSession.Message, _ who: Friends.Who) async {
        await friends.noteProfile(who.pubkey, m.payload)
        guard let c = await friends.upgradeToAccount(who, m.payload), let pk = c["publickey"]?.string else { return }
        var patch: [String: String?] = [:]
        if let t = m.fromToken { patch["lastToken"] = t }
        if (c["nickname"]?.string ?? "").isEmpty { let n = Self.sanitizeNickname(m.payload["nickname"]?.string); if !n.isEmpty { patch["nickname"] = n } }
        if !patch.isEmpty { _ = try? peers.updateContact(pk, patch) }
        if let t = m.fromToken {
            await friends.markOnline(pk, t)
            await flushOutbox()
            if greeted.insert(t).inserted { await sendHello(to: pk) }
        }
        onChange()
    }

    private func onAck(_ m: SealedSession.Message) {
        if let id = m.payload["id"]?.string { for pk in threads.threads() { update(pk, id) { $0["pending"] = false } } }
    }

    /// A file in a DM: `{ name, mime, data }`, the bytes as base64 (dotrino-native turns the binary
    /// package into that). Kept AS IS, in `mediaDir`; the thread only gets its name, type and size.
    private func keepFile(_ mid: String, _ raw: JSON?) -> JSON? {
        guard let dir = mediaDir, let b64 = raw?["data"]?.string else { return nil }
        guard let bytes = Data(base64Encoded: b64), !bytes.isEmpty else { print("messenger: a file that is not base64: dropped"); return nil }
        var mime = (raw?["mime"]?.string ?? "").lowercased()
        if mime.range(of: "^[a-z0-9.+-]+/[a-z0-9.+-]+$", options: .regularExpression) == nil { mime = "application/octet-stream" }
        let base = (raw?["name"]?.string ?? "").split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? ""
        let clean = String(base.unicodeScalars.filter { $0.value >= 0x20 && $0.value != 0x7f }.map(Character.init)).trimmingCharacters(in: .whitespaces)
        let name = clean.isEmpty ? "archivo" : String(clean.prefix(200))
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try bytes.write(to: dir.appendingPathComponent(Self.fileName(mid, name)), options: [.atomic, .completeFileProtection])
        } catch { print("messenger: could not keep a file: \(error)"); return nil }
        // INCOMPLETE (dueño, 2026-12-18): the sender says how many bytes it has (`size`); if others
        // arrived, what came is kept and the chat says so (`of`). Without `size` there is nothing to compare.
        var out: [String: JSON] = ["name": .string(name), "mime": .string(mime), "size": .int(Int64(bytes.count))]
        if let declared = raw?["size"]?.int, declared > 0, declared != Int64(bytes.count) { out["of"] = .int(declared) }
        return .object(out)
    }

    // MARK: a file that is not on this device is asked for

    /// LO QUE NO ESTÁ SE PIDE (dueño, 2026-12-18: «¿por qué no intenta descargar?»). The history of the
    /// account travels between its devices by the vault backup, which does not carry the bytes: a video
    /// that reached the phone was, here, a message with «this file is not on this device» and nothing
    /// more; the account's CDN keeps up to 512 KB, so a video is not there either. Now the open chat
    /// asks, by the message id, my other devices (the PC's agent among them) and, if it is a contact's
    /// chat, that contact: whoever has the bytes gives them (`giveFile`) and they go into the message
    /// that was waiting (`takeFile`). Once every `fileAskAgainSeconds` per file.
    static let fileAsk = "FILE_ASK"
    static let fileGive = "FILE_GIVE"
    static let fileAskShowSeconds: Double = 60
    static let fileAskAgainSeconds: Double = 5 * 60
    /// The biggest file this device gives when asked (it goes whole in memory, as base64).
    static let fileGiveMaxBytes = 25 * 1024 * 1024
    private var fileAskedAt: [String: Int64] = [:]

    /// The files asked for a moment ago: the chat says «asking» instead of «missing».
    func askingFiles() -> Set<String> {
        let t = nowMs()
        return Set(fileAskedAt.filter { Double(t - $0.value) < Self.fileAskShowSeconds * 1000 }.keys)
    }

    private func wantsFile(_ e: JSON) -> Bool {
        guard let id = e["id"]?.string, let md = e["media"], let name = md["name"]?.string else { return false }
        return md["of"] != nil || mediaFile(id, name: name) == nil
    }

    func askMissingFiles(_ pk: String) async {
        guard mediaDir != nil else { return }
        let t = nowMs()
        let ids = threads.list(pk).filter { wantsFile($0) }.compactMap { $0["id"]?.string }
            .filter { id in fileAskedAt[id].map { Double(t - $0) >= Self.fileAskAgainSeconds * 1000 } ?? true }
        if ids.isEmpty { return }
        for id in ids { fileAskedAt[id] = t }
        onChange()
        let own = await friends.ownDevices()
        let toContact = await ownDevice(pk) == nil && chatOf(pk) == nil
        for id in ids {
            let ask: JSON = ["type": .string(Self.fileAsk), "id": .string(id)]
            for d in own {
                do { try await friends.sendOwn(d.pub, ask, quiet: true) }
                catch { print("[messenger] file ask to \(d.label ?? String(d.pub.prefix(8))) failed: \(error)") }
            }
            if toContact {
                do { try await sendToContact(pk, ask, quiet: true) } catch { print("[messenger] file ask to the contact failed: \(error)") }
            }
        }
        // When the wait is over the chat stops saying «asking»: it says the file is not here.
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64((Self.fileAskShowSeconds + 0.5) * 1_000_000_000))
            await self?.changed()
        }
    }

    /// Someone asks for the file of message `id`: if it is in one of `pks`'s chats and whole on this
    /// device, it goes back with `reply`.
    private func giveFile(_ id: String, _ pks: [String], reply: @escaping @Sendable (JSON) async throws -> Void) async {
        guard !id.isEmpty, id.count <= 64 else { return }
        guard let e = pks.lazy.compactMap({ pk in self.threads.list(pk).first { $0["id"]?.string == id } }).first,
              let md = e["media"], md["of"] == nil, let name = md["name"]?.string,
              let url = mediaFile(id, name: name), let bytes = try? Data(contentsOf: url) else { return }
        if bytes.count > Self.fileGiveMaxBytes { print("[messenger] asked for a file of \(bytes.count) bytes: too big to give"); return }
        let file: JSON = ["name": .string(name), "mime": .string(md["mime"]?.string ?? "application/octet-stream"),
                          "size": .int(Int64(bytes.count)), "data": .string(bytes.base64EncodedString())]
        do { try await reply(["type": .string(Self.fileGive), "id": .string(id), "file": file]) }
        catch { print("[messenger] could not give the file \(id): \(error)") }
    }

    /// The file of a message that was waiting for it: only into one of `pks`'s chats, only if it is missing here.
    private func takeFile(_ m: SealedSession.Message, _ pks: [String]) {
        guard let id = m.payload["id"]?.string, let file = m.payload["file"], file.object != nil else { return }
        guard let pk = pks.first(where: { pk in threads.list(pk).contains { $0["id"]?.string == id && wantsFile($0) } }) else { return }
        keepLateFile(pk, id, file)
        fileAskedAt[id] = nil
        onChange()
    }

    /// EL MENSAJE YA ESTÁ, PERO SU ARCHIVO NO (dueño, 2026-12-06: «si un video llega a un dispositivo
    /// ya no llega a otro»). El historial se reconcilia entre los aparatos por el respaldo de la bóveda,
    /// que no lleva los bytes: si otro aparato recibió el video primero, aquí llegaba la entrada por el
    /// respaldo y el video se descartaba como repetido. Si el archivo no está aquí, se guarda y se apunta.
    private func keepLateFile(_ pk: String, _ mid: String, _ file: JSON?) {
        guard var e = threads.list(pk).first(where: { $0["id"]?.string == mid })?.object else { return }
        let name = e["media"]?["name"]?.string ?? file?["name"]?.string ?? ""
        // One that arrived incomplete is replaced by the new copy (the sender resent it).
        if mediaFile(mid, name: name) != nil, e["media"]?["of"] == nil { return }
        guard let media = keepFile(mid, file) else { return }
        e["media"] = media
        threads.put(pk, .object(e))
        onChange()
    }

    /// What I sent a friend from another device of mine (`copyToOwn`): into their chat as mine and
    /// already delivered. Only for a contact of my book; a repeat (queue + live, or the backup) once.
    private func onCopy(_ m: SealedSession.Message) async {
        guard let to = m.payload["to"]?.string, let mid = m.payload["mid"]?.string else { return }
        let chat = Chat.read(m.payload["chat"])
        if chat == nil && m.payload["chat"] != nil { return }
        if chat != nil { guard await friends.ownDevice(to) != nil else { return } }
        else { guard (try? peers.get(to))?["isContact"]?.bool == true else { return } }
        let pk = chat.map { Chat.key(to, $0.id) } ?? to
        let file = m.payload["file"]
        if threads.list(pk).contains(where: { $0["id"]?.string == mid }) { if file?.object != nil { keepLateFile(pk, mid, file); landed(pk) }; return }
        guard let text = m.payload["text"]?.string ?? (file?.object != nil ? "" : nil) else { return }
        let clean = Self.sanitizeMessage(text)
        let media = keepFile(mid, file)
        if clean.isEmpty && media == nil { return }
        var e: [String: JSON] = ["id": .string(mid), "dir": "out", "text": .string(clean), "ts": .int(m.payload["ts"]?.int ?? nowMs()), "rx": .int(nowMs())]
        if let media { e["media"] = media }
        if let re = m.payload["re"]?.string, re.count <= 64 { e["re"] = .string(re) }
        if let chat { e["chat"] = .string(chat.title) }
        threads.put(pk, .object(e))
        if file?.object != nil { landed(pk) }
        onChange()
    }

    /// ¿YA TENGO ESTE MENSAJE? (`SealedSession.hasMessage`; dueño, 2026-12-13: «se puso a cargar un archivo
    /// fantasma que creería era uno que ya descargó»). Quien manda reintenta hasta que se le acusa; lo que ya
    /// está aquí con su archivo no se baja otra vez: se acusa y ya.
    func alreadyHave(_ a: SealedSession.Arriving) async -> Bool {
        guard let who = await friends.sender(a), let pk = who.own?.pub ?? who.contact?["publickey"]?.string else { return false }
        guard let entry = threads.threads().lazy.compactMap({ [threads] t in threads.list(t).first { $0["id"]?.string == a.id } }).first,
              mediaFile(a.id, name: entry["media"]?["name"]?.string ?? "") != nil,
              // One that arrived incomplete is fetched again: the new copy can come whole.
              entry["media"]?["of"] == nil else { return false }
        // The copy of something I wrote on another device of mine is not acknowledged: there, «delivered» is the other person's to say.
        if entry["dir"]?.string == "out" { return true }
        try? await sendToContact(pk, ["type": "DM_ACK", "id": .string(a.id)], quiet: true)
        return true
    }

    private func onDM(_ m: SealedSession.Message, _ pk: String, _ nickname: String, chat: String? = nil) async {
        let file = m.payload["file"]
        guard let text = m.payload["text"]?.string ?? (file?.object != nil ? "" : nil) else { return }
        let clean = Self.sanitizeMessage(text)
        let mid = m.payload["mid"]?.string ?? UUID().uuidString.lowercased()
        let ts = m.payload["ts"]?.int ?? nowMs()
        let re = m.payload["re"]?.string.flatMap { $0.count <= 64 ? $0 : nil }
        // Where it comes from (a console of my PC, `ctx.title`): shown above the bubble.
        let from = m.payload["ctx"]?["title"]?.string.map { t in
            String(String(t.unicodeScalars.filter { $0.value >= 0x20 && $0.value != 0x7f }.map(Character.init)).trimmingCharacters(in: .whitespaces).prefix(80))
        }.flatMap { $0.isEmpty ? nil : $0 }
        if !threads.list(pk).contains(where: { $0["id"]?.string == mid }) {
            let media = keepFile(mid, file)
            if clean.isEmpty && media == nil { return }
            var e: [String: JSON] = ["id": .string(mid), "dir": "in", "text": .string(clean), "ts": .int(ts), "rx": .int(nowMs()), "queued": .bool(m.queued)]
            if let q = m.queuedAt { e["queuedAt"] = .int(q) }
            if let media { e["media"] = media }
            if let re { e["re"] = .string(re) }
            if let from { e["from"] = .string(from) }
            if let chat { e["chat"] = .string(chat) }
            if active == pk { e["_read"] = true }
            threads.put(pk, .object(e))
            if file?.object != nil { landed(pk) }
            onChange()
            if active != pk { onNotice(Notice(kind: "message", id: mid, fromPubkey: pk, fromNickname: nickname, text: clean.isEmpty ? (media?["name"]?.string ?? "") : clean)) }
        } else if file?.object != nil { keepLateFile(pk, mid, file); landed(pk) }
        if let t = m.fromToken { await friends.markOnline(pk, t) }
        try? await sendToContact(pk, ["type": "DM_ACK", "id": .string(mid)], quiet: true)
    }

    // MARK: ratings

    private func isVouched(_ pk: String) async -> Bool { ((await reputation?.aggregateTrust(pk))?.trustedCount ?? 0) > 0 }

    func rate(_ pk: String, _ indicators: [String: Int]) async throws {
        guard let r = reputation else { throw EngineError(description: "no reputation registry", code: "no-reputation") }
        try await r.rate(pk, indicators)
        onChange()
    }

    func myIndicatorsFor(_ pk: String) async -> [String: Double] { (try? await reputation?.myIndicatorsFor(pk)) ?? [:] }

    func askRatingsAbout(_ subject: String) async {
        let qid = UUID().uuidString.lowercased()
        for c in await contacts() {
            guard let pk = c["publickey"]?.string, pk != subject, await friends.isOnline(pk) else { continue }
            try? await sendToContact(pk, ["type": "RATING_QUERY", "queryId": .string(qid), "subject": .string(subject)])
        }
    }

    private func onRatingQuery(_ m: SealedSession.Message, _ c: JSON) async {
        guard let subject = m.payload["subject"]?.string, let qid = m.payload["queryId"]?.string, let pk = c["publickey"]?.string else { return }
        try? peers.recordQuery(asker: pk, subject: subject)
        let r: (mine: JSON?, endorsements: [JSON]) = (try? peers.ratingsFor(subject)) ?? (nil, [])
        try? await sendToContact(pk, ["type": "RATING_REPLY", "queryId": .string(qid), "subject": .string(subject), "mine": r.mine ?? .null, "endorsements": .array(r.endorsements)])
    }

    private func onRatingReply(_ m: SealedSession.Message) {
        guard let subject = m.payload["subject"]?.string else { return }
        var list: [JSON] = []
        if let mine = m.payload["mine"], mine.object != nil { list.append(mine) }
        list += (m.payload["endorsements"]?.array ?? []).filter { $0.object != nil }
        if !list.isEmpty { _ = try? peers.mergeEndorsements(subject, list) }
        onChange()
    }
}
