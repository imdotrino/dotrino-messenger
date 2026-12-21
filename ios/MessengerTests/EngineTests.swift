import CryptoKit
import DotrinoNative
import XCTest
@testable import Messenger

/// The messenger's rules with REAL engines and REAL sealing over an in-memory proxy. The same
/// cases as `EngineTest.kt`. The friend requests on their own are tested in dotrino-native
/// (`FriendsTests`); here, the conversation around them.
final class EngineTests: XCTestCase {
    struct SoftKeys: DeviceKeys {
        let s = P256.Signing.PrivateKey(), e = P256.KeyAgreement.PrivateKey()
        var publickey: String { Crypto.jwk(raw: s.publicKey.rawRepresentation) }
        var encPub: String { Crypto.jwk(raw: e.publicKey.rawRepresentation) }
        func signBytes(_ bytes: Data) throws -> String { Crypto.b64(try s.signature(for: bytes).rawRepresentation) }
        func agree(_ peer: P256.KeyAgreement.PublicKey) throws -> Data { try e.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) } }
    }

    /// The in-memory proxy. Its engines run on several tasks at once, so every read and write goes
    /// through a lock: without it two of them pairing at the same time crashed the test run
    /// (`requestPairingCode` writing `codes` while another read it).
    final class Net: @unchecked Sendable {
        private let lock = NSLock()
        private var _phones: [String: Phone] = [:]
        private var _codes: [String: String] = [:]
        var phones: [String: Phone] {
            get { lock.withLock { _phones } }
            set { lock.withLock { _phones = newValue } }
        }
        func addCode(_ c: String, _ token: String) { lock.withLock { _codes[c] = token } }
        func takeCode(_ c: String) -> String? { lock.withLock { _codes.removeValue(forKey: c) } }
        func add(_ p: Phone) { lock.withLock { _phones[p.token] = p } }
    }

    final class Phone: Transport, @unchecked Sendable {
        let net: Net, name: String, token: String
        let profile: Profile
        lazy var sealing = IdentitySealing(profile: profile, app: "messenger")
        var listeners: [UUID: (SealedSession.Message) -> Void] = [:]
        /// Every payload type that reached this device, whoever it was for.
        private let gotLock = NSLock()
        private var _got: [String] = []
        var got: [String] { gotLock.withLock { _got } }
        init(_ net: Net, _ name: String, keys: SoftKeys = SoftKeys(), acta: JSON? = nil) {
            self.net = net; self.name = name; token = "T-\(name)"; profile = Profile.of(keys, acta: acta); net.add(self)
        }

        func deliver(to: Phone, _ payload: JSON, _ keys: [String]) throws {
            let env = try sealing.seal(payload, to: keys.isEmpty ? [to.profile.encPub] : keys)
            guard let o = try? to.sealing.open(env) else { return }
            to.gotLock.withLock { to._got.append(o.payload["type"]?.string ?? "?") }
            let m = SealedSession.Message(fromToken: token, fromPubkey: profile.publickey, payload: o.payload, senderEncPub: o.senderEncPub, queued: false, queuedAt: nil)
            to.listeners.values.forEach { $0(m) }
        }
        func sendSealed(toToken token: String, _ payload: JSON, recipientEncPubs: [String], peerPubkey: String?) async throws { try deliver(to: net.phones[token]!, payload, recipientEncPubs) }
        func sendSealed(toPubkey pubkey: String, _ payload: JSON, recipientEncPubs: [String], quiet: Bool) async throws {
            try deliver(to: net.phones.values.first { $0.profile.publickey == pubkey }!, payload, recipientEncPubs)
        }
        func encPubOf(_ publickey: String) async throws -> String { net.phones.values.first { $0.profile.publickey == publickey }!.profile.encPub }
        func whoIs(_ token: String) async throws -> String? { net.phones[token]?.profile.publickey }
        func requestPairingCode() async throws -> ProxyConnection.PairingCode {
            let c = "C" + String(name.uppercased().prefix(5)).padding(toLength: 5, withPad: "X", startingAt: 0)
            net.addCode(c, token)
            return .init(code: c, expiresAt: nowMs() + 60_000)
        }
        func redeemPairingCode(_ code: String) async throws -> String {
            guard let t = net.takeCode(code) else { throw ProxyError("bad code", code: "pair-invalid") }
            return t
        }
        var isOnline: Bool { true }
        func onMessage(_ l: @escaping (SealedSession.Message) -> Void) -> () -> Void { let k = UUID(); listeners[k] = l; return { [weak self] in self?.listeners[k] = nil } }
        var arriving: [(SealedSession.Arriving) -> Void] = []
        func onIncoming(_ l: @escaping (SealedSession.Arriving) -> Void) -> () -> Void { arriving.append(l); return {} }
        func onOnline(_ l: @escaping () -> Void) -> () -> Void { {} }
        func onPeerGone(_ l: @escaping (String) -> Void) -> () -> Void { {} }
    }

    struct Person {
        let phone: Phone, engine: MessengerEngine, threads = MemoryThreads(), peers: PeerBook
        init(_ net: Net, _ name: String, keys: SoftKeys = SoftKeys(), acta: JSON? = nil, pinned: String = MessengerEngine.dotrinoAccount, media: URL? = nil) async {
            phone = Phone(net, name, keys: keys, acta: acta)
            peers = PeerBook(storage: PeerBook.MemoryStorage(), profile: phone.profile)
            engine = MessengerEngine(transport: phone, profile: phone.profile, peers: peers,
                                     threads: threads, kv: MemoryKv(), version: "0.3.0", pinnedAccount: pinned, mediaDir: media)
            await engine.setNickname(name)
            await engine.start()
        }
        var pubkey: String { phone.profile.publickey }
        /// The contacts, without the fixed one (Dotrino).
        func people() async -> [JSON] { await engine.contacts().filter { !engine.isPinned($0["publickey"]?.string) } }
    }

    private func until(_ what: String, _ f: () async -> Bool) async {
        for _ in 0..<250 { if await f() { return }; try? await Task.sleep(nanoseconds: 20_000_000) }
        XCTFail("timed out: \(what)")
    }

    /// A record with these devices, the vault's master and its communication key (`cn: "vault"`).
    private func recordOf(_ devices: (SoftKeys, String)...) -> JSON {
        let master = SoftKeys(), vault = SoftKeys()
        var members: [JSON] = [
            .object(["pub": .string(master.publickey), "encPub": .string(master.encPub), "label": ""]),
            .object(["pub": .string(vault.publickey), "cn": "vault", "vault": .string(master.publickey)])
        ]
        for (k, label) in devices { members.append(.object(["pub": .string(k.publickey), "encPub": .string(k.encPub), "label": .string(label)])) }
        return .object(["members": .array(members)])
    }

    func testMyOtherDeviceHasAThreadSendsAFileAndGetsTheAnswer() async throws {
        let net = Net(), phoneKeys = SoftKeys(), pcKeys = SoftKeys()
        let record = recordOf((phoneKeys, "Teléfono"), (pcKeys, "PC de casa"))
        let media = FileManager.default.temporaryDirectory.appendingPathComponent("media-" + UUID().uuidString)
        let phone = await Person(net, "Tel", keys: phoneKeys, acta: record, media: media), pc = await Person(net, "PC", keys: pcKeys, acta: record)
        let devs = await phone.engine.ownDevices()
        XCTAssertEqual(devs.map { $0.label }, ["PC de casa"])
        let clip = Data((0..<3000).map { UInt8($0 % 251) })
        try await pc.engine.friends.sendOwn(phone.pubkey, ["type": "DM", "mid": "m-1", "text": "Vista previa", "ts": 5,
                                                          "file": ["name": "../corte.mp4", "mime": "video/mp4", "data": .string(clip.base64EncodedString())]])
        await until("the phone keeps it in the PC's thread") { await !phone.engine.thread(pc.pubkey).isEmpty }
        let e = await phone.engine.thread(pc.pubkey)[0]
        XCTAssertEqual(e["text"]?.string, "Vista previa")
        XCTAssertEqual(e["media"]?["name"]?.string, "corte.mp4")
        XCTAssertEqual(e["media"]?["mime"]?.string, "video/mp4")
        XCTAssertNil(e["file"], "the bytes are not in the thread")
        let url = phone.engine.mediaFile("m-1", name: "corte.mp4")
        XCTAssertEqual(url?.pathExtension, "mp4")
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(url)), clip)
        await until("the PC gets the receipt") { pc.phone.got.contains("DM_ACK") }
        let people = await phone.people()
        XCTAssertTrue(people.isEmpty, "no friendship involved")
        let can = await phone.engine.canWrite(pc.pubkey)
        XCTAssertTrue(can)
        try await phone.engine.sendDM(pc.pubkey, "Me gusta")
        await until("the PC gets the answer") { pc.phone.got.contains("DM") }
    }

    /// The WhatsApp agent: one device that speaks for many people, a thread for each (dueño, 2026-12-11).
    func testEachPersonWhoWritesThroughADeviceOfMineHasAChat() async throws {
        let net = Net(), phoneKeys = SoftKeys(), tabletKeys = SoftKeys(), agentKeys = SoftKeys()
        let record = recordOf((phoneKeys, "Teléfono"), (tabletKeys, "Tablet"), (agentKeys, "whatsapp"))
        let phone = await Person(net, "Tel", keys: phoneKeys, acta: record), tablet = await Person(net, "Tab", keys: tabletKeys, acta: record)
        let agent = await Person(net, "WA", keys: agentKeys, acta: record)
        let sent: [(String, JSON)] = [("m1", ["id": "wa:1", "title": "Ana"]), ("m2", ["id": "wa:2", "title": "Luis"]), ("m3", ["id": "with spaces", "title": "X"])]
        for (mid, chat) in sent { for to in [phone, tablet] {
            try await agent.engine.friends.sendOwn(to.pubkey, ["type": "DM", "mid": .string(mid), "text": "hola", "ts": 5, "chat": chat])
        } }
        let ana = agent.pubkey + "#wa:1"
        await until("both people are on both devices") { let a = await phone.engine.chats().count, b = await tablet.engine.chats().count; return a == 2 && b == 2 }
        let names = await phone.engine.chats().map { $0.title }
        XCTAssertEqual(Set(names), ["Ana", "Luis"])
        let device = await phone.engine.thread(agent.pubkey)
        XCTAssertTrue(device.isEmpty, "nothing in the device's own thread")
        let can = await phone.engine.canWrite(ana)
        XCTAssertTrue(can)
        try await phone.engine.sendDM(ana, "soy yo", re: "m1")
        // The agent is another messenger here: it keeps what it gets under MY key and the same chat.
        await until("the agent gets it, with whose chat it is") { await agent.engine.thread(phone.pubkey + "#wa:1").contains { $0["re"]?.string == "m1" } }
        await until("my tablet has it in ana's chat, as mine") { await tablet.engine.thread(ana).contains { $0["text"]?.string == "soy yo" && $0["dir"]?.string == "out" } }
        let title = await tablet.engine.chatTitle(ana)
        XCTAssertEqual(title, "Ana", "the chat keeps its name")
    }

    /// Entero pero sin abrir: «Abriendo el mensaje…» hasta que aparece; y la lista va por cuándo llegó (dueño, 2026-12-10).
    func testWholeButNotYetShownSaysOpeningAndTheListGoesByArrival() async throws {
        let net = Net(), phoneKeys = SoftKeys(), pcKeys = SoftKeys()
        let record = recordOf((phoneKeys, "Teléfono"), (pcKeys, "PC de casa"))
        let media = FileManager.default.temporaryDirectory.appendingPathComponent("media-" + UUID().uuidString)
        let phone = await Person(net, "Tel", keys: phoneKeys, acta: record, media: media), pc = await Person(net, "PC", keys: pcKeys, acta: record)
        func part(_ got: Int, done: Bool = false) {
            phone.phone.arriving.forEach { $0(SealedSession.Arriving(fromToken: nil, fromPubkey: pcKeys.publickey, senderEncPub: pcKeys.encPub, id: "f1", got: got, of: 4, done: done)) }
        }
        let before = nowMs()
        part(2)
        await until("it shows arriving") { await phone.engine.arriving[pc.pubkey]?.got == 2 }
        part(4, done: true)
        await until("whole: it says it is opening it") { await phone.engine.arriving[pc.pubkey]?.processing == true }
        let moving = await phone.engine.lastActivity(pc.pubkey)
        XCTAssertGreaterThanOrEqual(moving, before, "arriving counts as now")
        try await pc.engine.friends.sendOwn(phone.pubkey, ["type": "DM", "mid": "f-1", "text": "", "ts": 5,
                                                          "file": ["name": "v.mp4", "mime": "video/mp4", "data": .string(Data([1, 2, 3]).base64EncodedString())]])
        await until("the message shows: the bubble goes") { let shown = await !phone.engine.thread(pc.pubkey).isEmpty; let none = await phone.engine.arriving.isEmpty; return shown && none }
        let after = await phone.engine.lastActivity(pc.pubkey)
        XCTAssertGreaterThanOrEqual(after, before, "written at ts 5, but it ARRIVED now")
    }

    /// El «archivo fantasma» (dueño, 2026-12-13): lo que se reenvía y ya está aquí no se baja otra vez, y se acusa.
    /// «¿Por qué no intenta descargar?» (dueño, 2026-12-18): the open chat asks my other devices, and the one that has it gives it.
    func testAFileThatIsNotHereIsAskedForAndMyOtherDeviceGivesIt() async throws {
        let net = Net(), tabKeys = SoftKeys(), phoneKeys = SoftKeys(), pcKeys = SoftKeys()
        let record = recordOf((tabKeys, "Tablet"), (phoneKeys, "Teléfono"), (pcKeys, "PC de casa"))
        let dir = { FileManager.default.temporaryDirectory.appendingPathComponent("media-" + UUID().uuidString) }
        let tab = await Person(net, "Tab", keys: tabKeys, acta: record, media: dir())
        let phone = await Person(net, "Tel", keys: phoneKeys, acta: record, media: dir())
        let pc = await Person(net, "PC", keys: pcKeys, acta: record)
        let clip = Data((0..<5000).map { UInt8($0 % 241) })
        // The PC sent it to the phone only (the tablet was off); the backup brought the tablet the message without it.
        try await pc.engine.friends.sendOwn(phone.pubkey, ["type": "DM", "mid": "m-7", "text": "Vista previa 47", "ts": 5,
                                                          "file": ["name": "m47.mp4", "mime": "video/mp4", "data": .string(clip.base64EncodedString())]])
        await until("the phone has it") { phone.engine.mediaFile("m-7", name: "m47.mp4") != nil }
        tab.threads.put(pc.pubkey, ["id": "m-7", "dir": "in", "text": "Vista previa 47", "ts": 5, "media": ["name": "m47.mp4", "mime": "video/mp4", "size": 5000]])
        XCTAssertNil(tab.engine.mediaFile("m-7", name: "m47.mp4"))
        await tab.engine.setActive(pc.pubkey)
        await until("the phone gives it and it lands in the message that was waiting") { tab.engine.mediaFile("m-7", name: "m47.mp4") != nil }
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(tab.engine.mediaFile("m-7", name: "m47.mp4"))), clip)
        let asking = await tab.engine.askingFiles()
        XCTAssertFalse(asking.contains("m-7"), "no longer «asking»")
        let n = await tab.engine.thread(pc.pubkey).count
        XCTAssertEqual(n, 1, "still one entry")
    }

    /// 📎 (dueño, 2026-12-21): a file I attach reaches my other device whole, with its caption; one over the limit is refused.
    func testAFileIAttachReachesMyOtherDevice() async throws {
        let net = Net(), tabKeys = SoftKeys(), pcKeys = SoftKeys()
        let record = recordOf((tabKeys, "Tablet"), (pcKeys, "PC de casa"))
        let dir = { FileManager.default.temporaryDirectory.appendingPathComponent("media-" + UUID().uuidString) }
        let tab = await Person(net, "Tab", keys: tabKeys, acta: record, media: dir())
        let pc = await Person(net, "PC", keys: pcKeys, acta: record, media: dir())
        let photo = Data((0..<9000).map { UInt8($0 % 251) })
        try await tab.engine.sendFile(pc.pubkey, name: "foto.jpg", mime: "image/jpeg", bytes: photo, caption: "mira")
        let mine = await tab.engine.thread(pc.pubkey)
        let id = try XCTUnwrap(mine.first?["id"]?.string)
        XCTAssertNotNil(tab.engine.mediaFile(id, name: "foto.jpg"), "kept on this device")
        await until("my PC has it") { pc.engine.mediaFile(id, name: "foto.jpg") != nil }
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(pc.engine.mediaFile(id, name: "foto.jpg"))), photo)
        let got = await pc.engine.thread(tab.pubkey)
        XCTAssertEqual(got.first?["text"]?.string, "mira")
        do {
            try await tab.engine.sendFile(pc.pubkey, name: "big.bin", mime: "application/octet-stream", bytes: Data(count: MessengerEngine.fileGiveMaxBytes + 1))
            XCTFail("a file over the limit went")
        } catch let e as MessengerEngine.EngineError { XCTAssertEqual(e.code, "file-too-big") }
    }

    func testWhatIsAlreadyHereIsNotDownloadedAgain() async throws {
        let net = Net(), phoneKeys = SoftKeys(), pcKeys = SoftKeys()
        let record = recordOf((phoneKeys, "Teléfono"), (pcKeys, "PC de casa"))
        let media = FileManager.default.temporaryDirectory.appendingPathComponent("media-" + UUID().uuidString)
        let phone = await Person(net, "Tel", keys: phoneKeys, acta: record, media: media), pc = await Person(net, "PC", keys: pcKeys, acta: record)
        func notice(_ id: String, _ enc: String) -> SealedSession.Arriving {
            SealedSession.Arriving(fromToken: nil, fromPubkey: pcKeys.publickey, senderEncPub: enc, id: id, got: 0, of: 1)
        }
        let nothing = await phone.engine.alreadyHave(notice("f-1", pcKeys.encPub))
        XCTAssertFalse(nothing, "nothing yet: download it")
        try await pc.engine.friends.sendOwn(phone.pubkey, ["type": "DM", "mid": "f-1", "text": "", "ts": 5,
                                                          "file": ["name": "v.mp4", "mime": "video/mp4", "data": .string(Data([1, 2, 3]).base64EncodedString())]])
        await until("the file is here") { let shown = await !phone.engine.thread(pc.pubkey).isEmpty; return shown && phone.engine.mediaFile("f-1", name: "v.mp4") != nil }
        let again = await phone.engine.alreadyHave(notice("f-1", pcKeys.encPub))
        XCTAssertTrue(again, "a resend is not downloaded")
        let other = await phone.engine.alreadyHave(notice("f-2", pcKeys.encPub))
        XCTAssertFalse(other, "another message is")
        let impostor = await phone.engine.alreadyHave(notice("f-1", SoftKeys().encPub))
        XCTAssertFalse(impostor, "an impostor learns nothing")
    }

    func testARequestIsControlNotChatAndAcceptMakesContacts() async throws {
        let net = Net()
        let ana = await Person(net, "Ana"), beto = await Person(net, "Beto")
        await until("code") { await ana.engine.pairingCode != nil }
        try await beto.engine.addByCode(await ana.engine.pairingCode!, alias: "Anita")
        await until("request") { await ana.engine.requests().contains { $0.dir == "in" } }
        XCTAssertTrue(ana.threads.threads().isEmpty)
        let none = await ana.people()
        XCTAssertTrue(none.isEmpty)
        await ana.engine.acceptRequest(beto.pubkey)
        await until("beto has ana") { await !beto.people().isEmpty }
        let bc = await beto.people()
        XCTAssertEqual(bc.first?["nickname"]?.string, "Anita")
        try await beto.engine.sendDM(ana.pubkey, "hola & ñ <b>")
        await until("ana reads") { await ana.engine.thread(beto.pubkey).contains { $0["text"]?.string == "hola & ñ <b>" } }
        let th = await ana.engine.thread(beto.pubkey)
        XCTAssertEqual(th.count, 1)
    }

    func testAStrangersMessageGoesNowhere() async throws {
        let net = Net()
        let ana = await Person(net, "Ana"), carla = await Person(net, "Carla")
        try carla.phone.deliver(to: ana.phone, ["type": "DM", "text": "hola", "mid": "m1", "ts": 1], [])
        try await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertTrue(ana.threads.threads().isEmpty)
        let reqs = await ana.engine.requests()
        XCTAssertTrue(reqs.isEmpty)
    }

    // MARK: by ACCOUNT, and the fixed Dotrino contact (PWA 0.5.0). The same cases as EngineTest.kt.

    /// An account with its own profile key `owner` and these devices: its card, signed by the owner.
    private func cardFor(_ owner: SoftKeys, _ devices: SoftKeys...) throws -> JSON {
        var body: [String: JSON] = ["v": 1, "profileId": .string(owner.publickey), "seq": 1, "sealedBy": .string(owner.publickey), "iat": 1]
        body["keys"] = .array(devices.map { .object(["pub": .string($0.publickey), "encPub": .string($0.encPub)]) })
        let text = try Canonical.stringify(.object(body))
        body["sig"] = .string(Crypto.b64(try owner.s.signature(for: Data(text.utf8)).rawRepresentation))
        return .object(body)
    }
    private func acta(_ card: JSON) -> JSON { .object(["card": card]) }
    private func keys(_ l: [JSON]) -> [String] { l.compactMap { $0["publickey"]?.string } }

    func testDotrinoIsAFixedContactThatCannotBeRemovedOrBlocked() async throws {
        let ana = await Person(Net(), "Ana")
        let dotrino = MessengerEngine.dotrinoAccount
        let cs = await ana.engine.contacts()
        XCTAssertTrue(cs.contains { ana.engine.isPinned($0["publickey"]?.string) })
        let can = await ana.engine.canWrite(dotrino)
        XCTAssertFalse(can, "no device of Dotrino is known before it writes")
        do { try await ana.engine.setBlocked(dotrino, true); XCTFail("blocked Dotrino") } catch let e as MessengerEngine.EngineError { XCTAssertEqual(e.code, "pinned-contact") }
        _ = try ana.peers.removeContact(dotrino)          // removed from another app sharing the book
        let back = await ana.engine.contacts()
        XCTAssertTrue(back.contains { ana.engine.isPinned($0["publickey"]?.string) }, "it comes back")
    }

    func testTheDotrinoAccountWritesFromAnyDeviceAndIsAcceptedAlone() async throws {
        let net = Net(), owner = SoftKeys(), d1 = SoftKeys()
        let ana = await Person(net, "Ana", pinned: owner.publickey)
        let dotrino = await Person(net, "Dotrino", keys: d1, acta: acta(try cardFor(owner, d1)))
        try await dotrino.engine.addByLink(pubkey: ana.pubkey, alias: "Ana", card: nil)
        await until("ana accepted it by herself") { await !dotrino.people().isEmpty }
        let reqs = await ana.engine.requests()
        XCTAssertTrue(reqs.isEmpty, "never in the inbox")
        try await dotrino.engine.sendDM(ana.pubkey, "respuesta")
        await until("ana reads it, under the Dotrino account") { await ana.engine.thread(owner.publickey).contains { $0["text"]?.string == "respuesta" } }
    }

    func testAContactIsTheirAccountAndEveryDeviceGetsTheMessage() async throws {
        let net = Net(), owner = SoftKeys(), k1 = SoftKeys(), k2 = SoftKeys()
        let card = try cardFor(owner, k1, k2)
        let ana = await Person(net, "Ana"), b1 = await Person(net, "Beto1", keys: k1, acta: acta(card)), b2 = await Person(net, "Beto2", keys: k2, acta: acta(card))
        await until("code") { await ana.engine.pairingCode != nil }
        try await b1.engine.addByCode(await ana.engine.pairingCode!, alias: "")
        await until("request") { await ana.engine.requests().contains { $0.dir == "in" } }
        let req = await ana.engine.requests()
        XCTAssertEqual(req.first?.pubkey, owner.publickey, "kept by the account, not the device")
        await ana.engine.acceptRequest(owner.publickey)
        await until("beto sees ana") { await !b1.people().isEmpty }
        let people = await ana.people()
        XCTAssertEqual(keys(people), [owner.publickey])
        try await ana.engine.sendDM(owner.publickey, "a los dos")
        await until("both devices got it") { b1.phone.got.contains("DM") && b2.phone.got.contains("DM") }
    }

    func testAContactKeptByADeviceMovesToItsAccountWithItsThread() async throws {
        let net = Net(), owner = SoftKeys(), k1 = SoftKeys()
        let ana = await Person(net, "Ana"), b1 = await Person(net, "Beto", keys: k1, acta: acta(try cardFor(owner, k1)))
        _ = try ana.peers.addContact(b1.pubkey, nickname: "Beto de antes")      // a contact from before 0.5.0
        ana.threads.put(b1.pubkey, ["id": "m1", "dir": "in", "text": "viejo", "ts": 1])
        _ = try b1.peers.addContact(ana.pubkey, nickname: "Ana")
        await b1.engine.sendHello(to: ana.pubkey)
        await until("moved to the account") { await self.keys(ana.people()) == [owner.publickey] }
        let p = await ana.people()
        XCTAssertEqual(p.first?["nickname"]?.string, "Beto de antes")
        let th = await ana.engine.thread(owner.publickey)
        XCTAssertEqual(th.map { $0["text"]?.string }, ["viejo"])
    }
}
