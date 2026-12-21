import DotrinoNative
import DotrinoNativeUI
import DotrinoNativeBluetooth
import DotrinoNativeWebRTC
import CoreBluetooth
import Foundation
import UIKit
import UserNotifications

/// What the screens show, on the main thread: a snapshot of the engine, refreshed on every
/// change. The engine is an actor; the screens never touch it directly except through here.
@MainActor
final class AppModel: ObservableObject {
    static let proxies = ["wss://proxy.dotrino.com", "wss://proxy2.dotrino.com"]

    struct Contact: Identifiable, Equatable {
        let id: String   // pubkey
        let name: String
        let online: Bool
        let last: String?
        let lastTs: Int64
        let unread: Int
        var blocked = false
        /// One of MY devices (the record's), not a friend.
        var own = false
    }
    /// A file that arrived: name, type and where the engine kept it (nil = not kept).
    /// `url` nil: not on this device. `of`: it arrived incomplete (`size` bytes of `of`), and does not open.
    /// `asking`: not on this device, and asked for a moment ago to my other devices and to whoever sent it.
    struct Media: Equatable { let name: String; let mime: String; let url: URL?; var size: Int64 = 0; var of: Int64? = nil; var asking = false }
    /// `from`: where it comes from (a console of my PC); `quote`: in an answer, the message it answers, in one line.
    struct Message: Identifiable, Equatable { let id: String; let mine: Bool; let text: String; let ts: Int64; let pending: Bool; var media: Media? = nil; var from: String? = nil; var quote: String? = nil }

    @Published var problem: String?
    /// There is no profile yet: it is made or adopted HERE (no other app is needed).
    @Published var noProfile = false
    @Published var booted = false
    @Published var hasNickname = false
    @Published var code: String?
    @Published var status = "connecting"
    /// Online and still opening what came in the queue («Looking for messages…»): the engine's.
    @Published var fetching = false
    /// Online at least once: «connecting» again is a reconnection.
    @Published var everOnline = false
    @Published var contacts: [Contact] = []
    /// MY OTHER DEVICES (the record's): a thread each, above the contacts.
    @Published var devices: [Contact] = []
    /// The people who write through a device of mine (the WhatsApp agent): a chat each.
    @Published var chats: [Contact] = []
    @Published var requests: [MessengerEngine.Request] = []
    @Published var open: String?
    @Published var messages: [Message] = []
    /// The first message that was unread when the conversation opened: the «New» separator goes
    /// before it and the scroll starts there (owner, 2026-12-04). Nil when everything was read.
    @Published var firstUnread: String?
    @Published var compat: [String: String] = [:]
    /// What is arriving in parts, per chat («receiving a file… N %»).
    @Published var arriving: [String: MessengerEngine.Arriving] = [:]
    @Published var profileKey: String?
    /// The profile as the web topbar shows it: its name and its avatar (photo or identicon).
    @Published var topbarProfile: DotrinoTopbarProfile?
    @Published var nickname: String?
    /// The phone's accounts with something unread: a circle on each in the bar's selector.
    @Published var waiting: Set<String> = WaitingAccounts().all()

    /// The APNs token arrives at the app delegate, whenever Apple gives it: kept here and handed
    /// to the session that is running (or to the next one), which registers it with the proxy.
    private static weak var current: AppModel?
    private static var lastPush: SealedSession.PushToken?
    static func pushToken(_ t: SealedSession.PushToken) {
        lastPush = t
        current?.session?.setPushToken(t)
    }

    /// What a tapped notice asked to open, until there is an app to do it (it can be what launched it).
    private static var pendingTap: (account: String?, contact: String?)?
    static func tapped(account: String?, contact: String?) async {
        pendingTap = (account, contact)
        await current?.openTapped()
    }
    static func isOtherAccount(_ account: String?) -> Bool {
        guard let account, let running = current?.profile?.pid else { return false }
        return account != running
    }
    private var lastUnread: Bool?
    private static func clearDelivered(_ pid: String) async {
        let c = UNUserNotificationCenter.current()
        c.removeDeliveredNotifications(withIdentifiers: await c.deliveredNotifications().map(\.request)
            .filter { $0.content.userInfo["account"] as? String == pid }.map(\.identifier))
    }
    /// A notice of ANOTHER account: that account gets its circle in the bar.
    static func noteWaiting(_ account: String?) {
        guard let account, isOtherAccount(account) else { return }
        WaitingAccounts().set(account, true)
        current?.waiting = WaitingAccounts().all()
    }
    /// The notices that came with the app closed or behind are still in the notification centre.
    /// One dismissed there leaves nothing: iOS does not tell the app.
    func noteDelivered() async {
        if let pids = try? PhoneProfiles.load().map(\.id) { WaitingAccounts().keepOnly(pids) }
        for n in await UNUserNotificationCenter.current().deliveredNotifications() {
            Self.noteWaiting(n.request.content.userInfo["account"] as? String)
        }
        waiting = WaitingAccounts().all()
    }
    /// The account first (only in the messenger: the phone's active one stays as it was), then the chat.
    private func openTapped() async {
        guard let tap = Self.pendingTap else { return }
        if Self.isOtherAccount(tap.account) { await reboot(account: tap.account); return }   // `boot` comes back here
        Self.pendingTap = nil
        if let c = tap.contact { await openConversation(c) }
    }

    private(set) var engine: MessengerEngine?
    private var session: SealedSession?
    private(set) var profile: Profile?
    /// THE BLUETOOTH of the transport (step 3, after direct WebRTC) and of «Nearby». It is on only
    /// while the app is on screen and the permission was given (`sceneActive`): on, the phone tells
    /// whoever is near that a Dotrino device is there. The first `start()` asks for the permission.
    let bluetooth = BluetoothDirect()
    /// «Nearby» of the add sheet: the contact card over Bluetooth AND the local network (dotrino-native `Nearby`).
    lazy var nearby = Nearby(bluetooth: bluetooth)
    private var refreshQueued = false
    private var backup: VaultBackup?
    private var backupTask: Task<Void, Never>?
    private var backupLoop: Task<Void, Never>?
    private var peersBackup: PeerBookBackup?

    /// Reconcile with the vault in [delay] seconds (a moment after a write, or now).
    func syncSoon(_ delay: Double) {
        guard let backup else { return }
        backupTask?.cancel()
        backupTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
            if Task.isCancelled { return }
            do {
                let r = try await backup.sync()
                // THE CONTACT BOOK too: the same contacts on every device of the profile.
                let contacts = try await self?.peersBackup?.sync() ?? 0
                if !r.changed.isEmpty || contacts > 0 { await self?.refresh() }
            }
            catch { print("messenger: vault backup failed:", error) }
        }
    }

    /// ONE boot at a time: `boot` awaits inside, so a second call (the view's `.task` running
    /// again) could come in halfway and start a second session with its own token — and what
    /// reached the one nobody listened to was lost. Same fix as Android's `Messenger.boot`.
    private var booting = false

    /// `account`: which of the phone's accounts; nil = the active one (or the one a tapped notice is
    /// of). It opens ONLY HERE (owner, 2026-12-11: «ojo con la separación de perfiles por servicios»):
    /// the phone's active account, the one the other Dotrino apps use, is not touched.
    func boot(account: String? = nil) async {
        if engine != nil || booting { return }
        booting = true
        await start(account: account ?? Self.pendingTap?.account)
        booting = false
        // Without an account to open it there is nothing to tap into: it is said on screen.
        if engine != nil { await openTapped() } else { Self.pendingTap = nil }
    }

    private func start(account wanted: String?) async {
        do {
            let p = try Profile.fromPhone(pid: wanted)
            let s = SealedSession(urls: Self.proxies, profile: p, app: "messenger")
            s.useDirect(DirectLadder(webrtc: WebRTCDirect(), bluetooth: bluetooth))
            // THE PROFILE'S TRANSPORT (dotrino-native 0.61.0): its TURN for the direct road, and its
            // mailbox for what passes 768 KB with no direct channel (the proxy no longer carries it).
            s.useProfileTransport()
            // THE SIGNALS OVER THE LOCAL NETWORK (dotrino-native 0.66.0): with another device of the
            // acta on this network, WebRTC is negotiated by UDP and not through the proxy. Until Apple
            // grants the multicast entitlement nothing leaves the phone and everything goes by the proxy.
            s.useLanSignals()
            let peers = PeerBook(storage: PeerBook.PhoneStorage(profile: p), profile: p)
            let account = (p.pid ?? "default").lowercased().replacingOccurrences(of: "[^a-z0-9-]", with: "-", options: .regularExpression)
            let store = try DotrinoStore(app: "messenger-" + account)
            let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0.0.0"
            // THE BACKUP IN THE VAULT (when paired): the history reaches the PWA of the same
            // account and back. Only the messenger's threads: the contacts' keys.
            if p.vault != nil {
                backup = VaultBackup(profile: p, store: store, owns: { $0.hasPrefix("{") })
                peersBackup = PeerBookBackup(profile: p, book: peers)
                // A contact added, removed or renamed here goes to the vault right away.
                peers.onChange = { [weak self] in Task { @MainActor in self?.syncSoon(1.5) } }
            }
            let threads = MessengerThreads(store) { [weak self] in Task { @MainActor in self?.syncSoon(1.5) } }
            let e = MessengerEngine(transport: s, profile: p, peers: peers, threads: threads, kv: DefaultsKv(account: account),
                                    version: version, reputation: Reputation(profile: p, peers: peers),
                                    // Per profile, like the store: the files another device of mine (or a friend) sent.
                                    mediaDir: FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
                                        .appendingPathComponent("media/" + account, isDirectory: true))
            await e.setHandlers(onChange: { [weak self] in Task { @MainActor in self?.refreshSoon() } },
                                onNotice: { [pid = p.pid] n in Task { @MainActor in AppModel.notify(n, account: pid) } })
            _ = s.onStatus { [weak self] st in Task { @MainActor in self?.status = st.state } }
            // YOUR NAME IS THE PROFILE'S: without a nickname of its own yet, it takes the profile's name.
            if await !e.hasNickname, let n = p.name { await e.setNickname(n) }
            await e.start()
            // THE ACCOUNT'S CDN (dotrino-native 0.70.0): on connecting, ask my other devices (the
            // terminal, the vault, another messenger open) what they keep for me — what never arrived
            // comes now; and keep, while this app lives, what arrives also for them.
            // What is already here is not downloaded again when its sender resends it (dotrino-native 0.74.0).
            s.hasMessage = { [weak e] a in await e?.alreadyHave(a) ?? false }
            s.accountMembers = { [e] in await e.ownDevices().map { LanSignals.Member(pub: $0.pub, encPub: $0.encPub) } }
            // A DEVICE PAIRED LATER is not in the record this phone holds: the vault says it (on
            // connecting, and when someone unknown writes), and then my devices are asked again.
            await e.friends.setCatchUp { [weak s] in try await s?.recordFromVault() }
            _ = s.onOnline { [weak self, weak s] in
                Task { @MainActor in
                    guard await e.friends.refreshOwnRecord() else { return }
                    do { try await s?.cdnAsk() } catch { print("messenger: cdn ask: \(error)") }
                    self?.refreshSoon()
                }
            }
            s.start()
            engine = e; session = s; profile = p; booted = true; profileKey = p.profileId
            sceneActive(true)
            topbarProfile = p.name == nil ? DotrinoTopbarProfile(name: await e.nickname, key: p.avatarSeed, avatar: p.avatar, pid: p.pid) : p.topbar
            if backup != nil {
                backupLoop = Task { [weak self] in while !Task.isCancelled { self?.syncSoon(0); try? await Task.sleep(nanoseconds: 300_000_000_000) } }
            }
            Self.current = self
            if let t = Self.lastPush { s.setPushToken(t) }
            DotrinoPush.register()
            await refresh()
        } catch let e as Profile.ProfileError {
            problem = t("native.noProfile") + (e.code == "no-profile" ? "" : " (\(e.code))")
            noProfile = true
        } catch { problem = "\(error)" }
    }

    /// ANOTHER PROFILE (switched, created, adopted, signed in from the bar's menu): everything
    /// starts again with it — changing profile is not reactive, as on the web.
    /// `account`: one in particular, only here (a tapped notice); nil = the phone's active one.
    func reboot(account: String? = nil) async {
        await engine?.stop()
        session?.close()
        backupTask?.cancel(); backupLoop?.cancel()
        bluetooth.stop()
        engine = nil; session = nil; profile = nil; backup = nil; peersBackup = nil; booted = false; noProfile = false
        contacts = []; requests = []; messages = []; open = nil; code = nil; problem = nil
        lastUnread = nil; profileKey = nil; topbarProfile = nil; nickname = nil; hasNickname = false
        await boot(account: account)
    }

    /// On screen and allowed: Bluetooth on. In the background: off (and it stops saying it is there).
    func sceneActive(_ active: Bool) {
        if active, engine != nil { Task { await noteDelivered() } }
        // In the background nothing is in front of the eyes: what arrives stays unread. BACK WITH A CHAT
        // OPEN (dueño, 2026-12-18), «New» goes before what arrived meanwhile, and it is read.
        if let e = engine {
            Task {
                await e.setActive(active ? open : nil)
                guard active, let pk = open, let first = await e.firstUnread(pk) else { return }
                firstUnread = first
                await e.markRead(pk)
                await refresh()
            }
        }
        if active, engine != nil, CBManager.authorization == .allowedAlways { bluetooth.start() }
        else if !active { bluetooth.stop() }
    }

    /// Bluetooth ready for «Nearby» (the first time, iOS asks). Without it, «Nearby» still looks on
    /// the local network: nothing to say here.
    func prepareBluetooth() async {
        if CBManager.authorization == .denied || CBManager.authorization == .restricted { return }
        bluetooth.start()
        for _ in 0..<300 {   // up to 30 s: the first time, the person is reading the permission
            if bluetooth.available || CBManager.authorization == .denied { return }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
    }

    /// WHAT IT IS DOING WHILE IT CATCHES UP (the PWA's `syncState`): connecting (or reconnecting),
    /// then looking for messages until the queue has been opened. A normal state: not in red. Offline
    /// is the error state, and it says so; a file arriving shows its own «N %» in the chat. nil = nothing to say.
    var syncText: String? {
        if problem != nil || noProfile { return nil }
        if !booted { return t("sync.connecting") }
        switch status {
        case "connecting": return t(everOnline ? "sync.reconnecting" : "sync.connecting")
        case "online": return fetching && arriving.isEmpty ? t("sync.fetching") : nil
        default: return t("native.offline")
        }
    }

    func refreshSoon() {
        if refreshQueued { return }
        refreshQueued = true
        Task { try? await Task.sleep(nanoseconds: 60_000_000); refreshQueued = false; await refresh() }
    }

    func refresh() async {
        guard let e = engine else { return }
        hasNickname = await e.hasNickname
        nickname = await e.nickname
        code = await e.pairingCode
        requests = await e.requests()
        compat = await e.peerCompat
        arriving = await e.arriving
        fetching = await e.fetching
        everOnline = await e.everOnline
        var list: [Contact] = []
        for c in await e.contacts() {
            guard let pk = c["publickey"]?.string else { continue }
            let th = await e.thread(pk)
            let name = c["nickname"]?.string.flatMap { $0.isEmpty ? nil : $0 } ?? String(pk.prefix(8))
            // By when the chat last moved HERE (a message received, or arriving now), not when it was written.
            let moved = await e.lastActivity(pk)
            list.append(Contact(id: pk, name: name, online: await e.isOnline(pk), last: th.last?["text"]?.string,
                                lastTs: moved > 0 ? moved : (c["lastSeen"]?.int ?? 0), unread: await e.unread(pk),
                                blocked: c["blocked"]?.bool == true))
        }
        contacts = list.sorted { $0.lastTs > $1.lastTs }
        var mine: [Contact] = []
        for d in await e.ownDevices() {
            let th = await e.thread(d.pub)
            mine.append(Contact(id: d.pub, name: d.label ?? String(d.pub.prefix(8)), online: false, last: Self.preview(th.last),
                                lastTs: await e.lastActivity(d.pub), unread: await e.unread(d.pub), own: true))
        }
        devices = mine.sorted { $0.lastTs > $1.lastTs }
        var people: [Contact] = []
        for c in await e.chats() {
            let th = await e.thread(c.key)
            people.append(Contact(id: c.key, name: c.title, online: false, last: Self.preview(th.last),
                                  lastTs: await e.lastActivity(c.key), unread: await e.unread(c.key), own: true))
        }
        chats = people.sorted { $0.lastTs > $1.lastTs }
        if let pid = profile?.pid {
            let unread = requests.contains { $0.dir == "in" } || (contacts + devices + chats).contains { $0.unread > 0 }
            WaitingAccounts().set(pid, unread)
            // All read: its notices go too, or `noteDelivered` would mark it again from another account.
            if !unread, lastUnread != false { await Self.clearDelivered(pid) }
            lastUnread = unread
        }
        waiting = WaitingAccounts().all()
        if let pk = open {
            let thread = await e.thread(pk)
            let byId = Dictionary(thread.compactMap { m in m["id"]?.string.map { ($0, m) } }, uniquingKeysWith: { a, _ in a })
            let asking = await e.askingFiles()
            messages = thread.map { m in
                let id = m["id"]?.string ?? UUID().uuidString
                let media = m["media"].flatMap { md in md["name"]?.string.map { Media(name: $0, mime: md["mime"]?.string ?? "", url: md["of"] == nil ? e.mediaFile(id, name: $0) : nil, size: md["size"]?.int ?? 0, of: md["of"]?.int, asking: asking.contains(id)) } }
                return Message(id: id, mine: m["dir"]?.string == "out", text: m["text"]?.string ?? "",
                               ts: m["ts"]?.int ?? 0, pending: m["pending"]?.bool ?? false, media: media,
                               from: m["from"]?.string, quote: m["re"]?.string.flatMap { byId[$0] }.flatMap { Self.preview($0) })
            }
        }
    }

    /// What the list shows of the last message: its text, or the name of its file.
    private static func preview(_ m: JSON?) -> String? {
        guard let m else { return nil }
        let t = m["text"]?.string ?? ""
        if !t.isEmpty { return t }
        return m["media"]?["name"]?.string.map { "📎 " + $0 }
    }

    func setNickname(_ n: String) async { await engine?.setNickname(n); await refresh() }

    func openConversation(_ pk: String?) async {
        // Noted BEFORE marking it read.
        if let pk, let e = engine {
            firstUnread = await e.firstUnread(pk)
        } else { firstUnread = nil }
        open = pk
        await engine?.setActive(pk)
        if let pk { await engine?.markRead(pk); await engine?.sendHello(to: pk) }
        await refresh()
    }

    /// `re`: the message it answers («Responder»).
    func send(_ text: String, re: String? = nil) async throws { guard let pk = open else { return }; try await engine?.sendDM(pk, text, re: re) }
    func sendFile(name: String, mime: String, bytes: Data, caption: String, re: String? = nil) async throws { guard let pk = open else { return }; try await engine?.sendFile(pk, name: name, mime: mime, bytes: bytes, caption: caption, re: re) }
    func canWrite(_ pk: String) async -> Bool { await engine?.canWrite(pk) ?? false }
    func isPinned(_ pk: String) -> Bool { engine?.isPinned(pk) ?? false }
    func accept(_ pk: String) async { await engine?.acceptRequest(pk) }
    func dismiss(_ pk: String, _ dir: String) async { await engine?.dismissRequest(pk, dir: dir) }
    func rate(_ pk: String, _ v: [String: Int]) async throws { try await engine?.rate(pk, v) }
    func myIndicators(_ pk: String) async -> [String: Double] { await engine?.myIndicatorsFor(pk) ?? [:] }
    func setBlocked(_ pk: String, _ b: Bool) async throws { try await engine?.setBlocked(pk, b) }
    func isBlocked(_ pk: String) async -> Bool { await engine?.isBlocked(pk) ?? false }
    func askRatings(_ pk: String) async { await engine?.askRatingsAbout(pk) }

    /// The phone's notice for a message or a request (opened here: it arrived sealed to this phone).
    static func notify(_ n: MessengerEngine.Notice, account: String?) {
        let c = UNMutableNotificationContent()
        c.title = n.kind == "request" ? t("native.notifRequest", ["name": n.fromNickname]) : n.fromNickname
        c.body = n.kind == "request" ? t("requests.defaultMsg") : n.text
        var info: [String: String] = n.kind == "request" ? [:] : ["contact": n.fromPubkey]
        info["account"] = account
        c.userInfo = info
        // Los avisos de un mismo contacto van juntos en el centro de notificaciones.
        c.threadIdentifier = n.fromPubkey
        // EL TRINO. Con la app a la vista iOS no enseña este aviso ni lo hace sonar: lo toca la
        // app. Si no, va en el aviso (uno al azar, instalados por DotrinoPush). Una tanda, un
        // trino: lo que llega en los segundos siguientes entra sin sonar (DotrinoRing.burst).
        if UIApplication.shared.applicationState == .active { DotrinoRing.play() }
        else if DotrinoRing.ringTakesTurn() { c.sound = UNNotificationSound(named: UNNotificationSoundName(DotrinoRing.soundName)) }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: n.id, content: c, trigger: nil))
    }
}
