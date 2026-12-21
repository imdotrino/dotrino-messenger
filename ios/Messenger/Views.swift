import DotrinoNative
import DotrinoNativeUI
import AVKit
import PhotosUI
import QuickLook
import SwiftUI
import UniformTypeIdentifiers

/// The app: the nickname the first time; then the contacts (requests on top) and, from there,
/// a conversation. SwiftUI, no WebView (CONVENCIONES §16.2).
struct RootView: View {
    @StateObject private var m = AppModel()
    @ObservedObject private var lang = DotrinoLang.shared
    @Environment(\.scenePhase) private var scene
    @State private var addOpen = false
    @State private var incomingCode: String?
    @State private var incomingPeer: FriendLink?
    @State private var addTab: AddFriendSheet.Tab = .add
    /// Creating or adopting the first profile, inside the app (DotrinoWebSheet).
    @State private var profileWeb: URL?

    var body: some View {
        VStack(spacing: 0) {
            DotrinoTopbar(repo: "imdotrino/dotrino-messenger", brand: .init(name: "Messenger", image: Image("Brand")),
                          profile: m.topbarProfile, waiting: m.waiting, onProfileChanged: { Task { await m.reboot() } }) {
                if let code = m.code {
                    Button(code) { incomingCode = nil; addTab = .mine; addOpen = true }
                        .font(.system(.footnote, design: .monospaced).bold()).foregroundColor(Palette.text)
                        .padding(.horizontal, 10).padding(.vertical, 6).background(Capsule().fill(Palette.card2))
                        .accessibilityLabel(t("topbar.copyCode")).accessibilityIdentifier("my-code")
                }
            }
            if let sync = m.syncText {
                Text(sync).accessibilityIdentifier("sync-status")
                    .font(.footnote).foregroundColor(Palette.muted).frame(maxWidth: .infinity).padding(6).background(Palette.card2)
            }
            content.frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .background(Palette.bg.ignoresSafeArea())
        .task { await m.boot() }
        // A system alert (the Bluetooth permission itself) makes the scene inactive: only the background turns it off.
        .onChange(of: scene) { phase in if phase == .active { m.sceneActive(true) } else if phase == .background { m.sceneActive(false) } }
        .onOpenURL { url in
            // The QR link (https://messenger.dotrino.com/#add=CODE) opens with the code in place.
            if let p = FriendLink.from(url.fragment) { incomingCode = nil; incomingPeer = p; addOpen = true }
            else if let f = url.fragment, let r = f.range(of: "add=") { incomingCode = Friends.normalizeCode(String(f[r.upperBound...])); addOpen = true }
        }
        .fullScreenCover(isPresented: Binding(get: { profileWeb != nil }, set: { if !$0 { profileWeb = nil } })) {
            if let u = profileWeb { DotrinoWebSheet(url: u) { profileWeb = nil; Task { await m.reboot() } } }
        }
        .sheet(isPresented: $addOpen, onDismiss: { addTab = .add; incomingPeer = nil }) {
            // La hoja de añadir es la del ecosistema (dotrino-native `AddFriendSheet`): código, mi código y «Cerca».
            if let e = m.engine {
                AddFriendSheet(friends: e.friends, nearby: m.nearby, me: m.profile?.publickey, shareBase: "https://messenger.dotrino.com/",
                               initialCode: incomingCode ?? "", tab: addTab, peer: incomingPeer,
                               prepareNearby: { await m.prepareBluetooth() })
                    .onDisappear { Task { await m.refresh() } }
            }
        }
        .id(lang.code)
    }

    @ViewBuilder private var content: some View {
        if let p = m.problem {
            VStack(spacing: 18) {
                Text(p).foregroundColor(Palette.muted).multilineTextAlignment(.center)
                if m.noProfile {
                    Button(t("native.createProfile")) { profileWeb = DotrinoTopbarURLs.create }.buttonStyle(Pill(filled: true))
                    Button(t("native.adoptProfile")) { profileWeb = DotrinoTopbarURLs.adopt }.buttonStyle(Pill(filled: false))
                }
                Button(t("store.retry")) { m.problem = nil; Task { await m.reboot() } }.buttonStyle(Pill(filled: !m.noProfile))
            }.padding(32)
        } else if !m.booted {
            ProgressView()
        } else if !m.hasNickname {
            NicknameView(m: m)
        } else if let pk = m.open {
            ConversationView(m: m, pk: pk).id(pk)
        } else {
            ContactsView(m: m, add: { incomingCode = nil; incomingPeer = nil; addOpen = true })
        }
    }
}

/// A pill: the «Cool & Cozy» button. `filled` = the main action.
struct Pill: ButtonStyle {
    var filled = false
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.body.weight(.bold))
            .foregroundColor(filled ? Palette.onAccent : Palette.text)
            .padding(.horizontal, 20).padding(.vertical, 12)
            .background(Capsule().fill(filled ? Palette.accent : Palette.card))
            .overlay(Capsule().stroke(filled ? Color.clear : Palette.line2))
            .opacity(configuration.isPressed ? 0.8 : 1)
    }
}

/// A round avatar with the initial, coloured from the key.
struct Avatar: View {
    let name: String, key: String
    var size: CGFloat = 44
    private static let palette: [UInt32] = [0x00658C, 0x006B5C, 0x665590, 0x8C4A00, 0x3F6B00, 0x7A3E6B]
    var body: some View {
        let i = abs(key.unicodeScalars.reduce(0) { ($0 &* 31) &+ Int($1.value) }) % Self.palette.count
        Circle().fill(Color(hex: Self.palette[i])).frame(width: size, height: size)
            .overlay(Text(String(name.prefix(1)).uppercased()).font(.system(size: size * 0.4, weight: .bold)).foregroundColor(.white))
    }
}

func clock(_ ts: Int64) -> String {
    let d = Date(timeIntervalSince1970: Double(ts) / 1000)
    let f = DateFormatter()
    f.dateFormat = Calendar.current.isDateInToday(d) ? "HH:mm" : "dd/MM HH:mm"
    return f.string(from: d)
}

struct NicknameView: View {
    @ObservedObject var m: AppModel
    @State private var nick = ""
    var body: some View {
        ScrollView {
            VStack(spacing: 8) {
                Image("Brand").resizable().frame(width: 72, height: 72).clipShape(RoundedRectangle(cornerRadius: 16))
                Text("Messenger").font(.title.bold()).foregroundColor(Palette.text)
                Text(t("welcome.tagline")).foregroundColor(Palette.muted)
                VStack(alignment: .leading, spacing: 10) {
                    Text(t("welcome.intro")).foregroundColor(Palette.text)
                    Text(t("welcome.label")).font(.footnote.bold()).foregroundColor(Palette.muted)
                    TextField(t("welcome.placeholder"), text: $nick).textFieldStyle(.plain).padding(12)
                        .background(RoundedRectangle(cornerRadius: 16).stroke(Palette.line2)).accessibilityIdentifier("nickname-input")
                    Text(t("welcome.helper")).font(.footnote).foregroundColor(Palette.muted)
                    Button(t("welcome.submit")) { Task { await m.setNickname(nick) } }.buttonStyle(Pill(filled: true))
                        .frame(maxWidth: .infinity).disabled(MessengerEngine.sanitizeNickname(nick).isEmpty).accessibilityIdentifier("nickname-submit")
                    Text(t("native.welcomeInfo")).font(.footnote).foregroundColor(Palette.muted)
                }.padding(16).background(RoundedRectangle(cornerRadius: 16).fill(Palette.card)).padding(.top, 16)
            }.padding(24)
        }
    }
}

struct ContactsView: View {
    @ObservedObject var m: AppModel
    let add: () -> Void
    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    if !m.requests.isEmpty { requestsBox }
                    // PEOPLE WHO WRITE THROUGH A DEVICE OF MINE (the WhatsApp agent): a chat each, on top.
                    if !m.chats.isEmpty {
                        Text(t("list.chats")).font(.title3.bold()).foregroundColor(Palette.text).padding(.top, 8)
                            .accessibilityIdentifier("chats-title")
                        ForEach(m.chats) { c in
                            Button { Task { await m.openConversation(c.id) } } label: { row(c) }.accessibilityIdentifier("chat-item")
                        }
                    }
                    // MY OTHER DEVICES (the record's): a thread each, no request involved.
                    if !m.devices.isEmpty {
                        Text(t("list.ownDevices")).font(.title3.bold()).foregroundColor(Palette.text).padding(.top, 8)
                            .accessibilityIdentifier("own-devices-title")
                        ForEach(m.devices) { c in
                            Button { Task { await m.openConversation(c.id) } } label: { row(c) }.accessibilityIdentifier("own-device-item")
                        }
                    }
                    Text(t("sidebar.title")).font(.title3.bold()).foregroundColor(Palette.text).padding(.top, 8)
                    if m.contacts.isEmpty {
                        Text("\(t("list.emptyBefore")) \(t("list.emptyPress")) + \(t("list.emptyAfter"))")
                            .foregroundColor(Palette.muted).multilineTextAlignment(.center).frame(maxWidth: .infinity).padding(.top, 32)
                    }
                    ForEach(m.contacts) { c in
                        Button { Task { await m.openConversation(c.id) } } label: { row(c) }.accessibilityIdentifier("contact-item")
                    }
                }.padding(12).padding(.bottom, 90)
            }
            Button(action: add) {
                Image(systemName: "plus").font(.title2.bold()).foregroundColor(.white).frame(width: 60, height: 60)
                    .background(Circle().fill(Palette.accent)).shadow(radius: 4)
            }.padding(24).accessibilityLabel(t("sidebar.add")).accessibilityIdentifier("add-contact")
        }
    }

    private var requestsBox: some View {
        let incoming = m.requests.filter { $0.dir == "in" }
        return VStack(alignment: .leading, spacing: 10) {
            Text(t("requests.title") + (incoming.isEmpty ? "" : " · \(incoming.count)")).font(.footnote.bold()).foregroundColor(Palette.muted)
            ForEach(m.requests, id: \.pubkey) { r in
                HStack(spacing: 10) {
                    let name = r.nickname.isEmpty ? String(r.pubkey.prefix(8)) + "…" : r.nickname
                    Avatar(name: name, key: r.pubkey, size: 36)
                    VStack(alignment: .leading) {
                        Text(name + (r.dir == "in" ? "  · " + (r.vouched ? t("requests.vouched") : t("requests.stranger")) : "")).bold().foregroundColor(Palette.text)
                        Text(r.dir == "in" ? t("requests.defaultMsg") : t("requests.waiting")).font(.footnote).foregroundColor(Palette.muted)
                    }
                    Spacer()
                    if r.dir == "in" {
                        Button("✓") { Task { await m.accept(r.pubkey) } }.foregroundColor(Palette.online)
                            .frame(width: 40, height: 40).background(Circle().stroke(Palette.line2))
                            .accessibilityLabel(t("requests.accept")).accessibilityIdentifier("accept-request")
                    }
                    Button("✕") { Task { await m.dismiss(r.pubkey, r.dir) } }.foregroundColor(Palette.danger)
                        .frame(width: 40, height: 40).background(Circle().stroke(Palette.line2))
                        .accessibilityLabel(r.dir == "in" ? t("requests.dismiss") : t("requests.cancel"))
                }
            }
        }.padding(16).background(RoundedRectangle(cornerRadius: 16).fill(Palette.card))
    }

    private func row(_ c: AppModel.Contact) -> some View {
        HStack(spacing: 12) {
            Avatar(name: c.name, key: c.id).overlay(alignment: .bottomTrailing) {
                if c.online { Circle().fill(Palette.online).frame(width: 14, height: 14).overlay(Circle().stroke(Palette.card, lineWidth: 2)) }
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(c.name).bold().foregroundColor(Palette.text).lineLimit(1)
                if c.blocked { Text(t("list.blocked")).font(.caption.bold()).foregroundColor(Palette.danger).accessibilityIdentifier("contact-blocked") }
                // Something on its way says so in the list, not just a time that moved.
                if let a = m.arriving[c.id] {
                    HStack(spacing: 6) {
                        if !a.failed || a.retrying { ProgressView().controlSize(.mini) }
                        Text(arrivingText(a, long: false)).font(.subheadline.bold()).foregroundColor(Palette.accent).lineLimit(1)
                    }.accessibilityIdentifier("contact-arriving")
                } else {
                    Text(c.last ?? (c.own ? t("list.ownDevice") : t("list.noMessages"))).font(.subheadline).foregroundColor(Palette.muted).lineLimit(1)
                }
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 4) {
                if c.lastTs > 0 && (c.last != nil || m.arriving[c.id] != nil) { Text(clock(c.lastTs)).font(.caption).foregroundColor(Palette.muted) }
                if c.unread > 0 { Text("\(c.unread)").font(.caption.bold()).foregroundColor(.white).padding(.horizontal, 7).padding(.vertical, 1).background(Capsule().fill(Palette.accent)) }
            }
        }.padding(12).background(RoundedRectangle(cornerRadius: 16).fill(Palette.card))
    }
}

struct ConversationView: View {
    @ObservedObject var m: AppModel
    let pk: String
    @State private var draft = ""
    /// The message being answered («Responder»): it goes as `re` with what is sent next.
    @State private var replyTo: AppModel.Message?
    @State private var rateOpen = false
    @State private var error: String?
    /// An account with no known device (Dotrino before it writes): nobody to send to. The
    /// composer is there, off, with the reason.
    @State private var canWrite = true
    /// The file playing (an own device's preview), full screen.
    @State private var playing: URL?
    /// The file shown with Quick Look (an image, a document, a format the player cannot open).
    @State private var previewing: URL?
    /// A file being saved to Files («Descargar»).
    @State private var exporting: URL?
    /// 📎 (dueño, 2026-12-21: «que al messenger se pueda adjuntar contenido»): from Photos or from Files.
    @State private var pickingPhoto: PhotosPickerItem?
    @State private var importing = false
    @State private var sendingFile = false
    /// The scroll already went to the «New» separator once: from then on it follows the last message.
    @State private var placed = false
    /// THE WINDOW (dueño, 2026-12-08: «solo debe mostrar unos 30 mensajes y los otros aparecen si
    /// presiono un botón "Mostrar más" en el tope»), like the PWA's `WINDOW`: the last `shown` are drawn.
    static let window = 30
    @State private var shown = ConversationView.window
    /// The thread as it was in the last change: what arrives new widens the window.
    @State private var seenCount = -1
    @State private var seenLast: String?
    /// When it opened (ms): only what arrives after that is new; what loads after opening is the thread.
    @State private var openedAt: Int64 = 0

    private var visible: ArraySlice<AppModel.Message> { m.messages.suffix(shown) }

    var body: some View {
        let c = m.contacts.first { $0.id == pk } ?? m.devices.first { $0.id == pk } ?? m.chats.first { $0.id == pk }
        let own = c?.own == true
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Button { Task { await m.openConversation(nil) } } label: { Image(systemName: "arrow.left").font(.title3) }
                    .foregroundColor(Palette.text).accessibilityLabel(t("conv.back"))
                Avatar(name: c?.name ?? "?", key: pk, size: 38)
                VStack(alignment: .leading) {
                    Text(c?.name ?? String(pk.prefix(8))).bold().foregroundColor(Palette.text)
                    Text(Chat.id(of: pk) != nil ? t("conv.chat") : own ? t("conv.ownDevice") : c?.online == true ? t("conv.online") : t("conv.offline")).font(.caption)
                        .foregroundColor(c?.online == true && !own ? Palette.online : Palette.muted)
                }
                Spacer()
                // One of MY devices: nothing to rate.
                if !own { Button("★") { rateOpen = true }.font(.title2).foregroundColor(Palette.gold).accessibilityLabel(t("conv.rate")) }
            }.padding(12).background(Palette.card)
            if let mark = m.compat[pk] {
                Text(t("conv.compat.\(mark)")).font(.footnote).foregroundColor(Palette.text).padding(10).frame(maxWidth: .infinity).background(Palette.card2)
            }
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(spacing: 6) {
                        if m.messages.isEmpty {
                            Text(t("conv.emptyBig")).font(.headline).padding(.top, 40)
                            Text(t("conv.emptySmall")).foregroundColor(Palette.muted)
                        }
                        if m.messages.count > shown {
                            Button(t("conv.showMore")) {
                                // The message that was on top stays there: it does not jump.
                                let top = visible.first?.id
                                shown += ConversationView.window
                                if let top { DispatchQueue.main.async { proxy.scrollTo(top, anchor: .top) } }
                            }
                            .font(.subheadline.bold()).foregroundColor(Palette.text)
                            .padding(.horizontal, 16).padding(.vertical, 8)
                            .background(Capsule().stroke(Palette.muted.opacity(0.4)))
                            .accessibilityIdentifier("show-more")
                        }
                        ForEach(visible) { msg in
                            if msg.id == m.firstUnread { newSeparator.id("new-sep") }
                            bubble(msg).id(msg.id)
                        }
                        // A file on its way in parts: at the end, until it is whole.
                        if let a = m.arriving[pk] {
                            // A failure that is over says why without the spinner: nothing is coming any more.
                            let over = a.failed && !a.retrying
                            HStack(spacing: 8) {
                                if !over { ProgressView().controlSize(.small) }
                                Text(arrivingText(a, long: true))
                                    .italic(!over).foregroundColor(over ? Palette.text : Palette.muted)
                            }
                                .padding(.horizontal, 14).padding(.vertical, 10)
                                .background(RoundedRectangle(cornerRadius: 18).fill(Palette.card))
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .accessibilityIdentifier("msg-arriving").id("msg-arriving")
                        }
                    }.padding(12)
                }
                .onAppear { openedAt = Int64(Date().timeIntervalSince1970 * 1000); openWindow(); place(proxy) }
                .onChange(of: m.messages.count) { _ in growWindow(); place(proxy) }
                // Back to the app: «New» moved before what arrived meanwhile; the window takes it in and the scroll goes there.
                .onChange(of: m.firstUnread) { u in
                    guard let u, let at = m.messages.firstIndex(where: { $0.id == u }) else { return }
                    shown = max(shown, m.messages.count - at + 5)
                    seenCount = m.messages.count; seenLast = m.messages.last?.id
                    placed = false; place(proxy)
                }
                .onChange(of: m.arriving[pk] != nil) { on in
                    if on { DispatchQueue.main.async { proxy.scrollTo("msg-arriving", anchor: .bottom) } }
                }
            }
            if let error { Text(error).font(.footnote).foregroundColor(Palette.danger).padding(.horizontal) }
            if !canWrite {
                Text(t("conv.noDevices")).font(.footnote).foregroundColor(Palette.muted).padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading).background(Palette.card2).accessibilityIdentifier("no-devices")
            }
            if let r = replyTo {
                HStack {
                    Text("↩ " + t("conv.replyingTo") + ": " + (r.text.isEmpty ? (r.media.map { "📎 " + $0.name } ?? "") : r.text))
                        .font(.footnote).foregroundColor(Palette.muted).lineLimit(1)
                    Spacer()
                    Button { replyTo = nil } label: { Image(systemName: "xmark").foregroundColor(Palette.muted) }
                        .accessibilityLabel(t("conv.cancelReply")).accessibilityIdentifier("reply-cancel")
                }.padding(.horizontal, 16).padding(.vertical, 6).background(Palette.card2).accessibilityIdentifier("reply-bar")
            }
            HStack(spacing: 8) {
                Menu {
                    PhotosPicker(selection: $pickingPhoto, matching: .any(of: [.images, .videos])) { Label(t("native.attachMedia"), systemImage: "photo.on.rectangle") }
                    Button { importing = true } label: { Label(t("native.attachFiles"), systemImage: "folder") }
                } label: {
                    Image(systemName: sendingFile ? "hourglass" : "paperclip").font(.title3).foregroundColor(Palette.text).frame(width: 40, height: 46)
                }
                .accessibilityLabel(t("conv.attach")).accessibilityIdentifier("attach-file")
                .disabled(!canWrite || sendingFile).opacity(canWrite ? 1 : 0.4)
                TextField(t("conv.placeholder"), text: $draft, axis: .vertical).lineLimit(1...5).padding(12)
                    .background(RoundedRectangle(cornerRadius: 24).stroke(Palette.line2)).accessibilityIdentifier("composer-input")
                    .disabled(!canWrite)
                Button {
                    let text = draft, re = replyTo?.id; draft = ""; replyTo = nil
                    Task { do { try await m.send(text, re: re); error = nil } catch { self.error = t("native.sealFailed", ["reason": "\(error)"]) } }
                } label: { Image(systemName: "paperplane.fill").foregroundColor(.white).frame(width: 46, height: 46).background(Circle().fill(Palette.accent)) }
                    .accessibilityLabel(t("conv.send")).accessibilityIdentifier("send-message")
                    .disabled(!canWrite).opacity(canWrite ? 1 : 0.4)
            }.padding(12).background(Palette.card)
        }
        .task(id: m.messages.count) { canWrite = await m.canWrite(pk) }
        .onChange(of: pickingPhoto) { item in
            guard let item else { return }
            pickingPhoto = nil
            Task {
                guard let data = try? await item.loadTransferable(type: Data.self) else { error = t("native.fileUnreadable"); return }
                let type = item.supportedContentTypes.first
                let ext = type?.preferredFilenameExtension ?? "bin"
                let kind = type?.conforms(to: .movie) == true ? "video" : "foto"
                await sendPicked(name: "\(kind)-\(Int(Date().timeIntervalSince1970)).\(ext)", mime: type?.preferredMIMEType ?? "application/octet-stream", data: data)
            }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.item]) { result in
            guard case .success(let url) = result else { return }
            Task {
                let scoped = url.startAccessingSecurityScopedResource()
                defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                guard let data = try? Data(contentsOf: url) else { error = t("native.fileUnreadable"); return }
                await sendPicked(name: url.lastPathComponent, mime: UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? "application/octet-stream", data: data)
            }
        }
        .sheet(isPresented: $rateOpen) { RateSheet(m: m, pk: pk, name: c?.name ?? "") }
        .fullScreenCover(isPresented: Binding(get: { playing != nil }, set: { if !$0 { playing = nil } })) {
            if let u = playing { MediaPlayer(url: u) { playing = nil } }
        }
        .sheet(isPresented: Binding(get: { previewing != nil }, set: { if !$0 { previewing = nil } })) {
            if let u = previewing { FilePreview(url: u) { previewing = nil } }
        }
        .sheet(isPresented: Binding(get: { exporting != nil }, set: { if !$0 { exporting = nil } })) {
            if let u = exporting { SaveToFiles(url: u) }
        }
    }

    /// The file goes as is, with what is typed as its caption (like the PWA's 📎).
    private func sendPicked(name: String, mime: String, data: Data) async {
        let max = MessengerEngine.fileGiveMaxBytes
        if data.count > max {
            error = t("native.fileTooBig", ["size": ByteCountFormatter.string(fromByteCount: Int64(data.count), countStyle: .file), "limit": ByteCountFormatter.string(fromByteCount: Int64(max), countStyle: .file)])
            return
        }
        let caption = draft, re = replyTo?.id
        sendingFile = true
        defer { sendingFile = false }
        do { try await m.sendFile(name: name, mime: mime, bytes: data, caption: caption, re: re); draft = ""; replyTo = nil; error = nil }
        catch { self.error = t("native.fileFailed", ["reason": "\(error)"]) }
    }

    /// A file that arrived. Audio and video the system player opens: ▶, full screen. An image: its
    /// picture in the bubble. Anything else, and a format AVFoundation does not play (WebM): 📎, and a
    /// tap opens it with Quick Look, which shows documents and images and, with its share button,
    /// hands to another app what it cannot show. The bytes are in the engine's media folder, never in
    /// the thread.
    /// A file and, under it, its actions: share it with another app, or save a copy in Files.
    static func bytes(_ b: Int64) -> String {
        if b < 1024 { return "\(b) B" }
        if b < 1024 * 1024 { return "\(b / 1024) KB" }
        return b < 10 * 1048576 ? String(format: "%.1f MB", Double(b) / 1048576) : "\(b / 1048576) MB"
    }

    @ViewBuilder private func mediaChip(_ md: AppModel.Media, mine: Bool) -> some View {
        VStack(alignment: .trailing, spacing: 4) {
            mediaContent(md, mine: mine)
            // INCOMPLETE, or not on this device: said, not a name that does nothing on a tap.
            if md.asking, md.url == nil {
                Text(t("conv.fileAsking")).font(.footnote.bold()).foregroundColor(mine ? .white : Palette.text).accessibilityIdentifier("msg-file-asking")
            } else if let of = md.of {
                Text(t("conv.fileIncomplete", ["got": Self.bytes(md.size), "of": Self.bytes(of)]))
                    .font(.footnote.bold()).foregroundColor(mine ? .white : Palette.text).accessibilityIdentifier("msg-file-incomplete")
            } else if md.url == nil {
                Text(t("conv.fileMissing")).font(.footnote.bold()).foregroundColor(mine ? .white : Palette.text).accessibilityIdentifier("msg-file-missing")
            }
            if let u = md.url {
                HStack(spacing: 14) {
                    ShareLink(item: u) { Label(t("conv.share"), systemImage: "square.and.arrow.up") }
                        .accessibilityIdentifier("msg-file-share")
                    Button { exporting = u } label: { Label(t("conv.download"), systemImage: "arrow.down.circle") }
                        .accessibilityIdentifier("msg-file-download")
                }.font(.footnote).foregroundColor(mine ? .white : Palette.accent)
            }
        }
    }

    @ViewBuilder private func mediaContent(_ md: AppModel.Media, mine: Bool) -> some View {
        let ext = (md.name as NSString).pathExtension.lowercased()
        let playable = (md.mime.hasPrefix("audio/") || md.mime.hasPrefix("video/")) && !md.mime.hasSuffix("/webm") && ext != "webm"
        let id = md.mime.hasPrefix("video/") ? "msg-video" : md.mime.hasPrefix("audio/") ? "msg-audio" : md.mime.hasPrefix("image/") ? "msg-image" : "msg-file"
        let color = mine ? Color.white : Palette.accent
        if let u = md.url {
            if playable {
                Button { playing = u } label: {
                    Label(md.name, systemImage: "play.circle.fill").font(.body.bold()).foregroundColor(color)
                }.accessibilityLabel(t("conv.play") + " " + md.name).accessibilityIdentifier(id)
            } else if md.mime.hasPrefix("image/"), let img = UIImage(contentsOfFile: u.path) {
                Button { previewing = u } label: {
                    Image(uiImage: img).resizable().scaledToFit().frame(maxWidth: 240, maxHeight: 240).clipShape(RoundedRectangle(cornerRadius: 12))
                }.accessibilityLabel(t("conv.open") + " " + md.name).accessibilityIdentifier(id)
            } else {
                Button { previewing = u } label: {
                    Label(md.name, systemImage: "paperclip").font(.body.bold()).foregroundColor(color)
                }.accessibilityLabel(t("conv.open") + " " + md.name).accessibilityIdentifier(id)
            }
        } else {
            Label(md.name, systemImage: "paperclip").font(.body.bold()).foregroundColor(color).accessibilityIdentifier(id)
        }
    }

    /// It opens at the last `window`, or from the first unread if that is further back.
    private func openWindow() {
        let unread = m.firstUnread.flatMap { u in m.messages.firstIndex { $0.id == u } }
        shown = max(ConversationView.window, unread.map { m.messages.count - $0 + 5 } ?? 0)
        seenCount = m.messages.count; seenLast = m.messages.last?.id
    }

    /// What arrives new widens the window: otherwise the top one would leave and push what you read.
    private func growWindow() {
        let n = m.messages.count, last = m.messages.last
        // The thread loading after opening is not new: the window starts again from it.
        if seenCount < 0 || (last?.ts ?? 0) < openedAt { openWindow(); return }
        if n > seenCount, last?.id != seenLast { shown += n - seenCount }
        seenCount = n; seenLast = last?.id
    }

    /// It opens at the first unread («New»); with everything read, or once something arrives, at the last.
    private func place(_ proxy: ScrollViewProxy) {
        guard !m.messages.isEmpty else { return }
        if !placed, m.firstUnread != nil, m.messages.contains(where: { $0.id == m.firstUnread }) {
            placed = true
            DispatchQueue.main.async { proxy.scrollTo("new-sep", anchor: .top) }
        } else if let last = m.messages.last {
            // Still waiting for the thread with the unread one (the list can be the one before): not placed yet.
            if m.firstUnread == nil || placed { placed = true }
            DispatchQueue.main.async { proxy.scrollTo(last.id, anchor: .bottom) }
        }
    }

    /// «New»: a line with the word, before the first message that was unread.
    private var newSeparator: some View {
        HStack(spacing: 10) {
            Rectangle().fill(Palette.accent).frame(height: 1)
            Text(t("conv.newMessages").uppercased()).font(.caption2.bold()).foregroundColor(Palette.accent).fixedSize()
            Rectangle().fill(Palette.accent).frame(height: 1)
        }.padding(.vertical, 8).accessibilityIdentifier("new-sep")
    }

    private func bubble(_ msg: AppModel.Message) -> some View {
        HStack {
            if msg.mine { Spacer(minLength: 48) }
            VStack(alignment: .trailing, spacing: 2) {
                // Where it comes from (a console of my PC) and, in an answer, what it answers.
                if let from = msg.from {
                    Text(verbatim: from).font(.caption.bold()).foregroundColor(msg.mine ? .white : Palette.accent).lineLimit(1)
                        .frame(maxWidth: .infinity, alignment: .leading).accessibilityIdentifier("msg-from")
                }
                if let q = msg.quote {
                    Text(verbatim: "↩ " + q).font(.caption).foregroundColor(msg.mine ? .white.opacity(0.8) : Palette.muted).lineLimit(2)
                        .frame(maxWidth: .infinity, alignment: .leading).accessibilityIdentifier("msg-quote")
                }
                if let md = msg.media { mediaChip(md, mine: msg.mine) }
                // Text as TEXT, never markup: what the other side wrote arrives letter by letter.
                if !msg.text.isEmpty || msg.media == nil {
                    Text(verbatim: msg.text).foregroundColor(msg.mine ? .white : Palette.text).textSelection(.enabled)
                }
                Text(clock(msg.ts) + (msg.mine ? (msg.pending ? "  ⏱" : "  ✓") : "")).font(.caption2)
                    .foregroundColor(msg.mine ? .white.opacity(0.8) : Palette.muted)
                // What arrived can be answered: the answer says which message it answers (`re`).
                if !msg.mine {
                    Button { replyTo = msg } label: { Label(t("conv.reply"), systemImage: "arrowshape.turn.up.left") }
                        .font(.footnote).foregroundColor(Palette.accent).accessibilityIdentifier("msg-reply")
                }
            }
            .padding(.horizontal, 14).padding(.vertical, 9)
            .background(RoundedRectangle(cornerRadius: 18).fill(msg.mine ? Palette.accent : Palette.card))
            .overlay(RoundedRectangle(cornerRadius: 18).stroke(msg.mine ? Color.clear : Palette.line))
            .accessibilityIdentifier(msg.mine ? "msg-out" : "msg-in")
            if !msg.mine { Spacer(minLength: 48) }
        }
    }
}

/// Rate a contact: trust and affinity, 0–5; what I rated before comes back.
struct RateSheet: View {
    @ObservedObject var m: AppModel
    let pk: String, name: String
    @State private var values = ["confianza": 0, "afinidad": 0]
    @State private var note: String?
    @State private var blocked = false
    @State private var blocking = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(t("native.rateTitle", ["name": name])).font(.title3.bold())
            ForEach([("confianza", "native.rateTrust"), ("afinidad", "native.rateAffinity")], id: \.0) { axis, key in
                Text(t(key)).font(.footnote.bold()).foregroundColor(Palette.muted)
                HStack {
                    ForEach(1...5, id: \.self) { n in
                        Button("★") { values[axis] = values[axis] == n ? 0 : n }.font(.system(size: 34))
                            .foregroundColor(n <= (values[axis] ?? 0) ? Palette.gold : Palette.line2)
                    }
                }
            }
            // BLOCK: a flag apart from the stars, private, applied at once (not part of «Save»).
            // Dotrino, the fixed contact, cannot be blocked: the button is there, off, with the reason.
            let pinned = m.isPinned(pk)
            Text(t(pinned ? "native.pinnedNoBlock" : blocked ? "native.blockedHint" : "native.blockHint")).font(.footnote).foregroundColor(Palette.muted)
            Button(t(blocked ? "native.unblock" : "native.block")) {
                blocking = true
                Task {
                    do { try await m.setBlocked(pk, !blocked); blocked.toggle() }
                    catch { note = t("native.blockFailed", ["reason": "\(error)"]) }
                    blocking = false
                }
            }.disabled(blocking || pinned).opacity(pinned ? 0.4 : 1).foregroundColor(blocked ? Palette.text : Palette.danger).bold().accessibilityIdentifier("block-toggle")
            if let note { Text(note).font(.footnote).foregroundColor(Palette.muted) }
            Button(t("native.rateSave")) {
                Task {
                    do { try await m.rate(pk, values); dismiss() }
                    catch { note = t("native.rateFailed", ["reason": "\(error)"]) }
                }
            }.buttonStyle(Pill(filled: true)).frame(maxWidth: .infinity)
        }
        .padding(24)
        .presentationDetents([.medium, .large])
        .task {
            blocked = await m.isBlocked(pk)
            for (k, v) in await m.myIndicators(pk) where values[k] != nil { values[k] = Int(v) }
            await m.askRatings(pk)
        }
    }
}

/// Shows a file that arrived in a chat with Quick Look: documents (PDF, Word, text, CSV…) and
/// images. What it cannot show it says so, and its share button opens the file with another app,
/// which is the person's own choice. The file is the app's own (its media folder).
/// «Descargar» on iOS: the system's picker to save a copy of the file in Files (on the phone, in
/// iCloud, or any provider the person has). The app's own copy stays where it is.
struct SaveToFiles: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let p = UIDocumentPickerViewController(forExporting: [url], asCopy: true)
        p.view.accessibilityIdentifier = "save-to-files"
        return p
    }
    func updateUIViewController(_ vc: UIDocumentPickerViewController, context: Context) {}
}

struct FilePreview: UIViewControllerRepresentable {
    let url: URL
    let close: () -> Void
    func makeCoordinator() -> Source { Source(url, close) }
    func makeUIViewController(context: Context) -> UINavigationController {
        let q = QLPreviewController()
        q.dataSource = context.coordinator
        q.view.accessibilityIdentifier = "file-preview"
        // Inside a navigation controller Quick Look puts no Done of its own: this one closes it.
        let done = UIBarButtonItem(title: t("conv.close"), style: .done, target: context.coordinator, action: #selector(Source.done))
        done.accessibilityIdentifier = "file-preview-close"
        q.navigationItem.leftBarButtonItem = done
        return UINavigationController(rootViewController: q)
    }
    func updateUIViewController(_ vc: UINavigationController, context: Context) {}

    final class Source: NSObject, QLPreviewControllerDataSource {
        let url: URL
        let close: () -> Void
        init(_ url: URL, _ close: @escaping () -> Void) { self.url = url; self.close = close }
        @objc func done() { close() }
        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }
        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> QLPreviewItem { url as NSURL }
    }
}

/// Plays an audio or video that arrived in a chat (an own device's preview, dueño 2026-12-04) with
/// the system's player: nothing of what the file carries runs, and a format the phone cannot open
/// shows its error there. The file is the app's own (its media folder).
struct MediaPlayer: View {
    let url: URL
    let close: () -> Void
    @State private var player: AVPlayer?
    var body: some View {
        ZStack(alignment: .topTrailing) {
            Color.black.ignoresSafeArea()
            if let player { VideoPlayer(player: player).ignoresSafeArea().accessibilityIdentifier("player") }
            Button(action: close) { Image(systemName: "xmark").font(.title2.bold()).foregroundColor(.white).padding(18) }
                .accessibilityLabel(t("conv.back")).accessibilityIdentifier("player-close")
        }
        .onAppear {
            // Sound even with the silent switch on: the person pressed play.
            try? AVAudioSession.sharedInstance().setCategory(.playback)
            let p = AVPlayer(url: url); player = p; p.play()
        }
        .onDisappear { player?.pause(); player = nil }
    }
}
