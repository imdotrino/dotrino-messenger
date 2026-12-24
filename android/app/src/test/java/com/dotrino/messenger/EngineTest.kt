package com.dotrino.messenger

import com.dotrino.messenger.engine.MemoryThreads
import com.dotrino.messenger.engine.MessengerEngine
import com.dotrino.sdk.FriendsTransport
import com.dotrino.sdk.Kv
import com.dotrino.sdk.MemoryKv
import com.dotrino.sdk.Crypto
import com.dotrino.sdk.DeviceKeys
import com.dotrino.sdk.IdentitySealing
import com.dotrino.sdk.PeerBook
import com.dotrino.sdk.Profile
import com.dotrino.sdk.ProxyConnection
import com.dotrino.sdk.RingFlow
import com.dotrino.sdk.SealedSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.dotrino.sdk.Canonical
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyAgreement

/**
 * The messenger's rules, with REAL engines and REAL sealing over an in-memory proxy: a request
 * never touches a chat, strangers and forged senders reach no conversation, Dotrino is fixed, and a
 * contact is their account. The friend protocol itself is tested in dotrino-native (`FriendsTest`).
 */
class EngineTest {
    private class SoftKeys : DeviceKeys {
        private fun pair() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        private val s = pair(); private val e = pair()
        override val publickey = Crypto.jwkOf(s.public as ECPublicKey)
        override val encPub = Crypto.jwkOf(e.public as ECPublicKey)
        override suspend fun sign(text: String): String {
            val g = Signature.getInstance("SHA256withECDSA"); g.initSign(s.private as PrivateKey); g.update(text.toByteArray())
            return Crypto.b64(Crypto.derToP1363(g.sign()))
        }
        override suspend fun agree(peer: PublicKey): ByteArray {
            val k = KeyAgreement.getInstance("ECDH"); k.init(e.private); k.doPhase(peer, true); return k.generateSecret()
        }
    }

    /** The proxy, in memory: tokens, pubkeys, announced keys, codes. Everything sealed for real. */
    private class Net {
        val byToken = java.util.concurrent.ConcurrentHashMap<String, Phone>()
        // Each person asks for a code from its own coroutine: a plain map lost entries («bad code»).
        val codes = java.util.concurrent.ConcurrentHashMap<String, String>()
        var codeTtl = 60_000L
        var codeCalls = 0
        inner class Phone(val name: String, val keys: SoftKeys = SoftKeys(), acta: JsonObject? = null) : FriendsTransport {
            val profile = Profile.of(keys, acta)
            /** Every payload type that reached this device, whoever it was for. */
            val got = CopyOnWriteArrayList<String>()
            val token = "T-$name"
            val sealing = IdentitySealing(profile, "messenger")
            val listeners = CopyOnWriteArrayList<(SealedSession.Message) -> Unit>()
            val arriving = CopyOnWriteArrayList<(SealedSession.Arriving) -> Unit>()
            init { byToken[token] = this }
            private suspend fun deliverTo(to: Phone, payload: JsonObject, keys: List<String>) {
                val env = sealing.seal(payload, keys.ifEmpty { listOf(to.profile.encPub) })
                val opened = runCatching { to.sealing.open(env) }.getOrNull() ?: return
                to.got.add((opened.payload["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "?")
                val m = SealedSession.Message(token, profile.publickey, opened.payload, opened.senderEncPub, false, null)
                to.listeners.forEach { it(m) }
            }
            /** A message that claims to be from [claimed] but is sealed by this phone. */
            suspend fun forge(to: Phone, claimed: String, payload: JsonObject) {
                val env = sealing.seal(payload, listOf(to.profile.encPub))
                val o = to.sealing.open(env)
                to.listeners.forEach { it(SealedSession.Message(token, claimed, o.payload, o.senderEncPub, false, null)) }
            }
            suspend fun raw(to: Phone, payload: JsonObject) = deliverTo(to, payload, emptyList())
            /** By token from a token the other side has not greeted: it arrives WITHOUT the pubkey. */
            suspend fun unannounced(to: Phone, payload: JsonObject) {
                val o = to.sealing.open(sealing.seal(payload, listOf(to.profile.encPub)))
                to.listeners.forEach { it(SealedSession.Message(token, null, o.payload, o.senderEncPub, false, null)) }
            }
            override suspend fun sendSealedTo(token: String, payload: JsonObject, recipientEncPubs: List<String>, peerPubkey: String?) = deliverTo(byToken.getValue(token), payload, recipientEncPubs)
            override suspend fun sendSealed(pubkey: String, payload: JsonObject, recipientEncPubs: List<String>, quiet: Boolean) =
                deliverTo(byToken.values.first { it.profile.publickey == pubkey }, payload, recipientEncPubs)
            override suspend fun encPubOf(publickey: String) = byToken.values.first { it.profile.publickey == publickey }.profile.encPub
            override fun pubkeyOfToken(token: String) = byToken[token]?.profile?.publickey
            override suspend fun whoIs(token: String) = pubkeyOfToken(token)
            override suspend fun requestPairingCode(): ProxyConnection.PairingCode {
                codeCalls++
                // A code of the proxy's alphabet (without the letters that are confused), one per person.
                val alphabet = "123456789ACDEFHJKMNOPQRTUVWXY"
                val c = (0 until 6).map { alphabet[Math.floorMod(name.hashCode() * 31 + it * 7, alphabet.length)] }.joinToString(""); codes[c] = token
                return ProxyConnection.PairingCode(c, System.currentTimeMillis() + codeTtl)
            }
            override suspend fun redeemPairingCode(code: String) = codes.remove(code) ?: throw ProxyConnection.ProxyError("bad code", "pair-invalid")
            override val isOnline = true
            override fun onMessage(l: (SealedSession.Message) -> Unit): () -> Unit { listeners.add(l); return { listeners.remove(l) } }
            override fun onIncoming(l: (SealedSession.Arriving) -> Unit): () -> Unit { arriving.add(l); return { arriving.remove(l) } }
            val online = CopyOnWriteArrayList<() -> Unit>()
            override fun onOnline(l: () -> Unit): () -> Unit { online.add(l); return { online.remove(l) } }
            override fun onPeerGone(l: (String) -> Unit): () -> Unit = {}
        }
    }

    private class Person(net: Net, name: String, keys: SoftKeys = SoftKeys(), acta: JsonObject? = null, pinned: String = MessengerEngine.DOTRINO_ACCOUNT, media: java.io.File? = null, stallMs: Long = 300_000, quietMs: Long = MessengerEngine.QUIET_MS, processingMs: Long = MessengerEngine.PROCESSING_MS, resendWaitMs: Long = 120_000, failedShowMs: Long = 600_000, book: PeerBook.Storage = PeerBook.MemoryStorage()) {
        val phone = net.Phone(name, keys, acta)
        val kv: Kv = MemoryKv()
        val threads = MemoryThreads()
        val peers = PeerBook(book, phone.profile)
        val engine = MessengerEngine(phone, phone.profile, peers, threads, kv, "0.3.0", pinnedAccount = pinned, mediaDir = media, arrivingStallMs = stallMs, quietMs = quietMs, processingMs = processingMs, resendWaitMs = resendWaitMs, failedShowMs = failedShowMs).also { it.nickname = name; it.start() }
        /** The contacts, without the fixed one (Dotrino). */
        suspend fun people() = engine.contacts().filterNot { engine.isPinned(it["publickey"]!!.jsonPrimitive.content) }
        val notices = CopyOnWriteArrayList<MessengerEngine.Notice>()
        init { engine.onNotice = { notices.add(it) } }
        val pubkey get() = phone.profile.publickey
    }

    private suspend fun until(what: String, f: suspend () -> Boolean) = withTimeout(5_000) { while (!f()) delay(20) }.also { assertTrue(what, f()) }

    /** A record with these devices, the vault's master and its communication key (`cn: "vault"`). */
    private fun recordOf(vararg devices: Pair<SoftKeys, String>): JsonObject {
        val master = SoftKeys(); val vault = SoftKeys()
        return kotlinx.serialization.json.buildJsonObject {
            put("members", kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.buildJsonObject { put("pub", master.publickey); put("encPub", master.encPub); put("label", "") })
                add(kotlinx.serialization.json.buildJsonObject { put("pub", vault.publickey); put("cn", "vault"); put("vault", master.publickey) })
                devices.forEach { (k, label) -> add(kotlinx.serialization.json.buildJsonObject { put("pub", k.publickey); put("encPub", k.encPub); put("label", label) }) }
            })
        }
    }

    @Test fun myOtherDeviceHasAThreadSendsAFileAndGetsTheAnswer() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa")
        val media = java.nio.file.Files.createTempDirectory("media").toFile()
        val phone = Person(net, "Tel", phoneKeys, record, media = media); val pc = Person(net, "PC", pcKeys, record)
        assertEquals(listOf("PC de casa"), phone.engine.ownDevices().map { it.label })
        // The PC (dotrino-terminal send does the same) sends a preview with a file.
        val clip = ByteArray(3000) { (it % 251).toByte() }
        pc.engine.friends.sendOwn(phone.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("type", "DM"); put("mid", "m-1"); put("text", "Vista previa"); put("ts", 5L)
            put("file", kotlinx.serialization.json.buildJsonObject { put("name", "../corte.mp4"); put("mime", "video/mp4"); put("data", java.util.Base64.getEncoder().encodeToString(clip)) })
        })
        until("the phone keeps it in the PC's thread") { phone.engine.thread(pc.pubkey).isNotEmpty() }
        val e = phone.engine.thread(pc.pubkey).single()
        assertEquals("Vista previa", e["text"]!!.jsonPrimitive.content)
        val m = e["media"] as JsonObject
        assertEquals("corte.mp4", m["name"]!!.jsonPrimitive.content)
        assertEquals("video/mp4", m["mime"]!!.jsonPrimitive.content)
        assertFalse("the bytes are not in the thread", e.toString().contains(java.util.Base64.getEncoder().encodeToString(clip).take(40)))
        assertTrue(phone.engine.mediaFile("m-1")!!.readBytes().contentEquals(clip))
        assertEquals("Notice with the device's name", "PC de casa", phone.notices.single().fromNickname)
        until("the PC gets the receipt") { pc.phone.got.contains("DM_ACK") }
        assertTrue("no friendship involved", phone.people().isEmpty())
        // The answer goes back to the PC, sealed to its record key.
        assertTrue(phone.engine.canWrite(pc.pubkey))
        phone.engine.sendDM(pc.pubkey, "Me gusta")
        until("the PC gets the answer") { pc.phone.got.contains("DM") }
        until("and the phone's entry is no longer pending") { phone.engine.thread(pc.pubkey).last()["pending"]!!.jsonPrimitive.content == "false" }
    }

    /** The WhatsApp agent: one device that speaks for many people, a thread for each (dueño, 2026-12-11). */
    @Test fun eachPersonWhoWritesThroughADeviceOfMineHasAChat() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val tabletKeys = SoftKeys(); val agentKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", tabletKeys to "Tablet", agentKeys to "whatsapp")
        val phone = Person(net, "Tel", phoneKeys, record); val tablet = Person(net, "Tab", tabletKeys, record); val agent = Person(net, "WA", agentKeys, record)
        fun chat(id: String, title: String) = kotlinx.serialization.json.buildJsonObject { put("id", id); put("title", title) }
        for ((mid, c) in listOf("m1" to chat("wa:1", "Ana"), "m2" to chat("wa:2", "Luis"), "m3" to chat("with spaces", "X"))) for (to in listOf(phone, tablet))
            agent.engine.friends.sendOwn(to.pubkey, kotlinx.serialization.json.buildJsonObject { put("type", "DM"); put("mid", mid); put("text", "hola"); put("ts", 5L); put("chat", c) })
        val ana = agent.pubkey + "#wa:1"
        until("both people are on both devices") { phone.engine.chats().size == 2 && tablet.engine.chats().size == 2 }
        assertEquals(setOf("Ana", "Luis"), phone.engine.chats().map { it["nickname"]!!.jsonPrimitive.content }.toSet())
        assertTrue("nothing in the device's own thread", phone.engine.thread(agent.pubkey).isEmpty())
        assertEquals("Ana", phone.notices.first { it.id == "m1" }.fromNickname)
        assertTrue(phone.engine.canWrite(ana))
        phone.engine.sendDM(ana, "soy yo", re = "m1")
        // The agent is another messenger here: it keeps what it gets under MY key and the same chat.
        until("the agent gets it, with whose chat it is") { agent.engine.thread(phone.pubkey + "#wa:1").any { it["re"]?.jsonPrimitive?.content == "m1" } }
        until("my tablet has it in ana's chat, as mine") { tablet.engine.thread(ana).any { it["text"]!!.jsonPrimitive.content == "soy yo" && it["dir"]!!.jsonPrimitive.content == "out" } }
        assertEquals("the chat keeps its name", "Ana", tablet.engine.chatTitle(ana))
        until("delivered") { phone.engine.thread(ana).last()["pending"]?.jsonPrimitive?.content == "false" }
    }

    private fun dm(mid: String, chat: JsonObject? = null) = buildJsonObject { put("type", "DM"); put("mid", mid); put("text", "hola"); put("ts", 5L); chat?.let { put("chat", it) } }
    private fun Person.read(chat: String, id: String) = engine.thread(chat).single { it["id"]!!.jsonPrimitive.content == id }["_read"]?.jsonPrimitive?.content == "true"

    /** The ring said a message is coming (dueño, 2026-12-24): the chat says so, even one never seen before, and that goes by itself. */
    @Test fun aChatSaysAMessageIsMissingUntilItLands() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val agentKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", agentKeys to "whatsapp")
        val phone = Person(net, "Tel", phoneKeys, record); val agent = Person(net, "WA", agentKeys, record)
        val ana = agent.pubkey + "#wa:1"
        assertTrue(phone.engine.chats().isEmpty())
        phone.engine.marks.expect(ana, "m1")
        assertEquals(listOf("m1"), phone.engine.waitingFor(ana))
        assertEquals("the chat shows although nothing is in it", ana, phone.engine.chats().single()["publickey"]!!.jsonPrimitive.content)
        assertEquals(RingFlow.State.MISSING, MessengerEngine.stateOf(phone.threads, phone.engine.marks, ana, "m1"))
        agent.engine.friends.sendOwn(phone.pubkey, dm("m1", buildJsonObject { put("id", "wa:1"); put("title", "Ana") }))
        until("it lands") { phone.engine.thread(ana).isNotEmpty() }
        assertTrue("nothing missing any more", phone.engine.waitingFor(ana).isEmpty())
        assertEquals(RingFlow.State.UNREAD, MessengerEngine.stateOf(phone.threads, phone.engine.marks, ana, "m1"))
        // One that came by the backup, without passing through here, is not missing either.
        phone.engine.marks.expect(ana, "m2")
        phone.threads.put(ana, buildJsonObject { put("id", "m2"); put("dir", "in"); put("text", "otra"); put("ts", 6L) })
        assertTrue(phone.engine.waitingFor(ana).isEmpty())
    }

    /** Read on the tablet: the phone marks it read and its notice can go (dueño, 2026-12-24). */
    @Test fun whatIsReadOnOneDeviceIsReadOnTheOther() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val tabletKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", tabletKeys to "Tablet", pcKeys to "PC de casa")
        val phone = Person(net, "Tel", phoneKeys, record); val tablet = Person(net, "Tab", tabletKeys, record); val pc = Person(net, "PC", pcKeys, record)
        val swept = java.util.concurrent.atomic.AtomicInteger(0); phone.engine.onRead = { swept.incrementAndGet() }
        for (to in listOf(phone, tablet)) pc.engine.friends.sendOwn(to.pubkey, dm("m1"))
        until("both have it") { phone.engine.unread(pc.pubkey) == 1 && tablet.engine.unread(pc.pubkey) == 1 }
        tablet.engine.markRead(pc.pubkey)
        until("read on the phone too") { phone.read(pc.pubkey, "m1") }
        until("and its notices are looked at") { swept.get() > 0 }
        assertEquals(RingFlow.State.READ, MessengerEngine.stateOf(phone.threads, phone.engine.marks, pc.pubkey, "m1"))
        // Read there before it came down here: the notice of its ring goes, and it lands without another.
        phone.engine.marks.expect(pc.pubkey, "m2")
        pc.engine.friends.sendOwn(tablet.pubkey, dm("m2"))
        until("the tablet has it") { tablet.engine.unread(pc.pubkey) == 1 }
        tablet.engine.markRead(pc.pubkey)
        until("nothing missing on the phone") { phone.engine.waitingFor(pc.pubkey).isEmpty() }
        val before = phone.notices.size
        pc.engine.friends.sendOwn(phone.pubkey, dm("m2"))
        until("it lands, read") { phone.engine.thread(pc.pubkey).size == 2 }
        assertTrue(phone.read(pc.pubkey, "m2")); assertEquals("without a notice", before, phone.notices.size)
    }

    /** Only my devices say what I read. */
    @Test fun aContactCannotMarkMyMessagesAsRead() = runBlocking {
        val net = Net(); val tabKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(tabKeys to "Tablet", pcKeys to "PC de casa")
        val tab = Person(net, "Tab", tabKeys, record); val pc = Person(net, "PC", pcKeys, record)
        val ana = Person(net, "Ana")
        until("ana has a code") { ana.engine.pairingCode != null }
        tab.engine.friends.requestByCode(ana.engine.pairingCode!!, "Ana")
        until("ana gets the request") { ana.engine.requests().any { it.dir == "in" } }
        ana.engine.acceptRequest(ana.engine.requests().first { it.dir == "in" }.pubkey)
        until("they are contacts") { ana.people().isNotEmpty() && tab.people().isNotEmpty() }
        pc.engine.friends.sendOwn(tab.pubkey, dm("m1"))
        until("the tablet has it") { tab.engine.unread(pc.pubkey) == 1 }
        ana.engine.friends.send(ana.people().single()["publickey"]!!.jsonPrimitive.content, buildJsonObject { put("type", "DM_READ"); put("to", pc.pubkey); put("ids", buildJsonArray { add(JsonPrimitive("m1")) }) })
        until("it got there") { tab.phone.got.contains("DM_READ") }
        delay(300)
        assertEquals(1, tab.engine.unread(pc.pubkey))
    }

    @Test fun aFileWhoseMessageCameFirstByTheBackupIsStillKept() = runBlocking {
        val net = Net(); val tabKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(tabKeys to "Tablet", pcKeys to "PC de casa")
        val media = java.nio.file.Files.createTempDirectory("media").toFile()
        val tab = Person(net, "Tab", tabKeys, record, media = media); val pc = Person(net, "PC", pcKeys, record)
        // The phone got the video first and the vault backup already brought its entry here:
        // the message, without the bytes.
        tab.threads.put(pc.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("id", "m-9"); put("dir", "in"); put("text", "Vista previa 15"); put("ts", 5L)
            put("media", kotlinx.serialization.json.buildJsonObject { put("name", "v.mp4"); put("mime", "video/mp4"); put("size", 3000) })
        })
        assertNull(tab.engine.mediaFile("m-9"))
        val clip = ByteArray(3000) { (it % 251).toByte() }
        pc.engine.friends.sendOwn(tab.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("type", "DM"); put("mid", "m-9"); put("text", "Vista previa 15"); put("ts", 5L)
            put("file", kotlinx.serialization.json.buildJsonObject { put("name", "v.mp4"); put("mime", "video/mp4"); put("data", java.util.Base64.getEncoder().encodeToString(clip)) })
        })
        until("the video is kept even though the message was already there") { tab.engine.mediaFile("m-9") != null }
        assertTrue(tab.engine.mediaFile("m-9")!!.readBytes().contentEquals(clip))
        assertEquals("still one entry", 1, tab.engine.thread(pc.pubkey).size)
        until("and it is acknowledged") { pc.phone.got.contains("DM_ACK") }
    }

    /** «¿Por qué no intenta descargar?» (dueño, 2026-12-18): the open chat asks my other devices, and the one that has it gives it. */
    @Test fun aFileThatIsNotHereIsAskedForAndMyOtherDeviceGivesIt() = runBlocking {
        val net = Net(); val tabKeys = SoftKeys(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(tabKeys to "Tablet", phoneKeys to "Teléfono", pcKeys to "PC de casa")
        val tab = Person(net, "Tab", tabKeys, record, media = java.nio.file.Files.createTempDirectory("tab").toFile())
        val phone = Person(net, "Tel", phoneKeys, record, media = java.nio.file.Files.createTempDirectory("tel").toFile())
        val pc = Person(net, "PC", pcKeys, record)
        val clip = ByteArray(5000) { (it % 241).toByte() }
        // The PC sent the video to the phone only (the tablet was off); the backup brought the tablet the message without it.
        pc.engine.friends.sendOwn(phone.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("type", "DM"); put("mid", "m-7"); put("text", "Vista previa 47"); put("ts", 5L)
            put("file", kotlinx.serialization.json.buildJsonObject { put("name", "m47.mp4"); put("mime", "video/mp4"); put("data", java.util.Base64.getEncoder().encodeToString(clip)) })
        })
        until("the phone has it") { phone.engine.mediaFile("m-7") != null }
        tab.threads.put(pc.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("id", "m-7"); put("dir", "in"); put("text", "Vista previa 47"); put("ts", 5L)
            put("media", kotlinx.serialization.json.buildJsonObject { put("name", "m47.mp4"); put("mime", "video/mp4"); put("size", 5000) })
        })
        assertNull(tab.engine.mediaFile("m-7"))
        tab.engine.active = pc.pubkey
        until("it is being asked for") { tab.engine.askingFile("m-7") || tab.engine.mediaFile("m-7") != null }
        until("the phone gives it and it lands in the message that was waiting") { tab.engine.mediaFile("m-7") != null }
        assertTrue(tab.engine.mediaFile("m-7")!!.readBytes().contentEquals(clip))
        assertFalse("no longer «asking»", tab.engine.askingFile("m-7"))
        assertEquals("still one entry", 1, tab.engine.thread(pc.pubkey).size)
    }

    /** 📎: a file I attach reaches my contact whole, with its caption, and a copy goes to my other device. */
    @Test fun aFileIAttachReachesMyContactAndMyOtherDevice() = runBlocking {
        val net = Net(); val tabKeys = SoftKeys(); val phoneKeys = SoftKeys()
        val record = recordOf(tabKeys to "Tablet", phoneKeys to "Teléfono")
        val tab = Person(net, "Tab", tabKeys, record, media = java.nio.file.Files.createTempDirectory("tab").toFile())
        val phone = Person(net, "Tel", phoneKeys, record, media = java.nio.file.Files.createTempDirectory("tel").toFile())
        val ana = Person(net, "Ana", media = java.nio.file.Files.createTempDirectory("ana").toFile())
        until("ana has a code") { ana.engine.pairingCode != null }
        tab.engine.friends.requestByCode(ana.engine.pairingCode!!, "Ana")
        until("ana gets the request") { ana.engine.requests().any { it.dir == "in" } }
        ana.engine.acceptRequest(ana.engine.requests().first { it.dir == "in" }.pubkey)
        until("they are contacts") { ana.people().isNotEmpty() && tab.people().isNotEmpty() }
        val anaPk = tab.people().single()["publickey"]!!.jsonPrimitive.content
        val photo = ByteArray(9000) { (it % 251).toByte() }
        tab.engine.sendFile(anaPk, "foto.jpg", "image/jpeg", photo, "mira")
        val mine = tab.engine.thread(anaPk).single()
        org.junit.Assert.assertNotNull("kept on this device", tab.engine.mediaFile(mine["id"]!!.jsonPrimitive.content))
        until("ana has it") { ana.people().isNotEmpty() && ana.engine.thread(ana.people().single()["publickey"]!!.jsonPrimitive.content).isNotEmpty() }
        val got = ana.engine.thread(ana.people().single()["publickey"]!!.jsonPrimitive.content).single()
        assertEquals("mira", got["text"]!!.jsonPrimitive.content)
        val id = got["id"]!!.jsonPrimitive.content
        until("its bytes are kept") { ana.engine.mediaFile(id) != null }
        assertTrue(ana.engine.mediaFile(id)!!.readBytes().contentEquals(photo))
        // My phone gets the copy (it keeps it only for a contact of its book, which here it lacks: in
        // the app the book travels by the backup).
        until("my phone gets the copy") { phone.phone.got.contains("DM_COPY") }
    }

    /** One over the limit is refused before anything is kept or sent. */
    @Test fun aFileOverTheLimitIsRefused() = runBlocking {
        val net = Net()
        val tab = Person(net, "Tab", media = java.nio.file.Files.createTempDirectory("tab").toFile())
        val err = runCatching { tab.engine.sendFile("x", "big.bin", "application/octet-stream", ByteArray((MessengerEngine.FILE_GIVE_MAX_BYTES + 1).toInt())) }.exceptionOrNull()
        assertEquals("file-too-big", (err as MessengerEngine.EngineError).code)
    }

    /** A contact asks only for what is in its own chat: another chat's file is not given. */
    @Test fun aContactIsNotGivenAFileFromAnotherChat() = runBlocking {
        val net = Net(); val tabKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(tabKeys to "Tablet", pcKeys to "PC de casa")
        val tab = Person(net, "Tab", tabKeys, record, media = java.nio.file.Files.createTempDirectory("tab").toFile()); val pc = Person(net, "PC", pcKeys, record)
        val ana = Person(net, "Ana")
        until("ana has a code") { ana.engine.pairingCode != null }
        tab.engine.friends.requestByCode(ana.engine.pairingCode!!, "Ana")
        until("ana gets the request") { ana.engine.requests().any { it.dir == "in" } }
        ana.engine.acceptRequest(ana.engine.requests().first { it.dir == "in" }.pubkey)
        until("they are contacts") { ana.people().isNotEmpty() && tab.people().isNotEmpty() }
        pc.engine.friends.sendOwn(tab.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("type", "DM"); put("mid", "secret"); put("text", "privado"); put("ts", 5L)
            put("file", kotlinx.serialization.json.buildJsonObject { put("name", "a.pdf"); put("mime", "application/pdf"); put("data", java.util.Base64.getEncoder().encodeToString(ByteArray(10) { 1 })) })
        })
        until("the tablet has it") { tab.engine.mediaFile("secret") != null }
        val tabAccount = ana.people().single()["publickey"]!!.jsonPrimitive.content
        ana.engine.friends.send(tabAccount, kotlinx.serialization.json.buildJsonObject { put("type", "FILE_ASK"); put("id", "secret") })
        until("the tablet got the ask") { tab.phone.got.contains("FILE_ASK") }
        kotlinx.coroutines.delay(1500)
        assertFalse("nothing given to the contact", ana.phone.got.contains("FILE_GIVE"))
    }

    @Test fun anAnswerSaysWhichMessageItAnswersAndWhereThatOneCameFrom() = runBlocking {
        val net = Net(); val tabKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(tabKeys to "Tablet", pcKeys to "PC de casa")
        val tab = Person(net, "Tab", tabKeys, record); val pc = Person(net, "PC", pcKeys, record)
        // A console of the PC writes (dotrino-terminal send): the message says which one.
        pc.engine.friends.sendOwn(tab.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("type", "DM"); put("mid", "m-1"); put("text", "¿Lo publico?"); put("ts", 5L)
            put("ctx", kotlinx.serialization.json.buildJsonObject { put("title", "Login de facturero\n") })
        })
        until("it arrives") { tab.engine.thread(pc.pubkey).isNotEmpty() }
        assertEquals("Login de facturero", tab.engine.thread(pc.pubkey).single()["from"]!!.jsonPrimitive.content)
        tab.engine.sendDM(pc.pubkey, "sí, publícalo", re = "m-1")
        assertEquals("m-1", tab.engine.thread(pc.pubkey).last()["re"]!!.jsonPrimitive.content)
        until("the PC gets the answer, saying which message it answers") { pc.engine.thread(tab.pubkey).any { it["re"]?.jsonPrimitive?.content == "m-1" } }
    }

    @Test fun aRequestIsControlNotChatAndAcceptMakesContactsOnBothSides() = runBlocking {
        val net = Net(); val ana = Person(net, "Ana"); val beto = Person(net, "Beto")
        until("ana has a code") { ana.engine.pairingCode != null }
        beto.engine.friends.requestByCode(ana.engine.pairingCode!!, "Anita")

        until("ana gets the request") { ana.engine.requests().any { it.dir == "in" && it.pubkey == beto.pubkey } }
        assertEquals("request", ana.notices.single().kind)
        // Nothing in any chat, and nobody is a contact yet.
        assertTrue(ana.threads.threads().isEmpty()); assertTrue(beto.threads.threads().isEmpty())
        assertTrue(ana.people().isEmpty()); assertTrue(beto.people().isEmpty())
        assertEquals("out", beto.engine.requests().single().dir)

        ana.engine.acceptRequest(beto.pubkey)
        until("beto sees ana as a contact") { beto.people().any { it["publickey"]!!.jsonPrimitive.content == ana.pubkey } }
        assertEquals("Anita", beto.people().single()["nickname"]!!.jsonPrimitive.content) // the alias Beto chose
        assertTrue(ana.engine.requests().isEmpty()); assertTrue(beto.engine.requests().isEmpty())

        beto.engine.sendDM(ana.pubkey, "hola ana & ñ <b>")
        until("ana reads it") { ana.engine.thread(beto.pubkey).any { it["text"]!!.jsonPrimitive.content == "hola ana & ñ <b>" } }
        assertEquals(1, ana.engine.thread(beto.pubkey).size)   // only the message; the request left no trace
        until("the ack reaches beto") { beto.engine.thread(ana.pubkey).single()["pending"]!!.jsonPrimitive.content == "false" }
    }

    @Test fun aContactsMessageFromAnUngreetedTokenStillArrives() = runBlocking {
        // After a restart the other side writes from a token we never greeted: the message comes
        // without its pubkey. The key that sealed it says which contact it is (it was dropped).
        val net = Net(); val ana = Person(net, "Ana"); val beto = Person(net, "Beto")
        until("ana has a code") { ana.engine.pairingCode != null }
        beto.engine.friends.requestByCode(ana.engine.pairingCode!!, "Anita")
        until("ana gets the request") { ana.engine.requests().any { it.dir == "in" } }
        ana.engine.acceptRequest(beto.pubkey)
        until("beto sees ana") { beto.people().isNotEmpty() }
        beto.phone.unannounced(ana.phone, buildJsonObject { put("type", "DM"); put("text", "tras reiniciar"); put("mid", "m9"); put("ts", 1L) })
        until("ana reads it") { ana.engine.thread(beto.pubkey).any { it["text"]!!.jsonPrimitive.content == "tras reiniciar" } }
    }

    @Test fun aStrangersMessageGoesNowhere() = runBlocking {
        val net = Net(); val ana = Person(net, "Ana"); val carla = Person(net, "Carla")
        carla.phone.raw(ana.phone, buildJsonObject { put("type", "DM"); put("text", "hola"); put("mid", "m1"); put("ts", 1) })
        delay(300)
        assertTrue(ana.threads.threads().isEmpty()); assertTrue(ana.engine.requests().isEmpty()); assertTrue(ana.notices.isEmpty())
    }

    @Test fun aForgedSenderIsDropped() = runBlocking {
        val net = Net(); val ana = Person(net, "Ana"); val beto = Person(net, "Beto"); val eve = Person(net, "Eve")
        until("code") { ana.engine.pairingCode != null }
        beto.engine.friends.requestByCode(ana.engine.pairingCode!!, "")
        until("request") { ana.engine.requests().isNotEmpty() }
        ana.engine.acceptRequest(beto.pubkey)
        until("contacts") { beto.people().isNotEmpty() }
        // Eve seals with HER key but claims to be Beto: the key does not belong to Beto.
        eve.phone.forge(ana.phone, beto.pubkey, buildJsonObject { put("type", "DM"); put("text", "soy beto"); put("mid", "f1"); put("ts", 1) })
        delay(300)
        assertTrue(ana.engine.thread(beto.pubkey).none { it["text"]!!.jsonPrimitive.content == "soy beto" })
    }

    // ---------- by ACCOUNT, and the fixed Dotrino contact (PWA 0.5.0) ----------

    /** An account with its own profile key [owner] and these devices: its card, signed by the owner. */
    private suspend fun cardFor(owner: SoftKeys, vararg devices: SoftKeys): JsonObject {
        val body = buildJsonObject {
            put("v", 1); put("profileId", owner.publickey); put("seq", 1); put("sealedBy", owner.publickey)
            put("keys", buildJsonArray { devices.forEach { d -> add(buildJsonObject { put("pub", d.publickey); put("encPub", d.encPub) }) } })
            put("iat", 1L)
        }
        return JsonObject(body + ("sig" to JsonPrimitive(owner.sign(Canonical.stringify(body)))))
    }
    private fun acta(card: JsonObject) = buildJsonObject { put("card", card) }
    private fun key(o: JsonObject) = o["publickey"]!!.jsonPrimitive.content

    @Test fun dotrinoIsAFixedContactThatCannotBeRemovedOrBlocked() = runBlocking {
        val net = Net(); val ana = Person(net, "Ana")
        val dotrino = MessengerEngine.DOTRINO_ACCOUNT
        assertTrue(ana.engine.contacts().any { ana.engine.isPinned(key(it)) })
        assertFalse("no device of Dotrino is known before it writes", ana.engine.canWrite(dotrino))
        val e = runCatching { ana.engine.setBlocked(dotrino, true) }.exceptionOrNull() as MessengerEngine.EngineError
        assertEquals("pinned-contact", e.code)
        assertFalse(ana.engine.isBlocked(dotrino))
        ana.peers.removeContact(dotrino)                         // removed from another app sharing the book
        assertTrue("it comes back", ana.engine.contacts().any { ana.engine.isPinned(key(it)) })
    }

    @Test fun theDotrinoAccountWritesFromAnyDeviceAndIsAcceptedAlone() = runBlocking {
        val net = Net(); val owner = SoftKeys(); val d1 = SoftKeys()
        val ana = Person(net, "Ana", pinned = owner.publickey)
        val dotrino = Person(net, "Dotrino", d1, acta(cardFor(owner, d1)))
        // Dotrino answers an email: a request to the key that signed it (the #to= link).
        dotrino.engine.friends.request(ana.pubkey, "Ana")
        until("ana accepted it by herself") { dotrino.people().isNotEmpty() }
        assertTrue("never in the inbox", ana.engine.requests().isEmpty())
        assertTrue(ana.notices.none { it.kind == "request" })
        assertTrue(ana.engine.canWrite(owner.publickey))
        dotrino.engine.sendDM(ana.pubkey, "respuesta")
        until("ana reads it, under the Dotrino account") { ana.engine.thread(owner.publickey).any { it["text"]!!.jsonPrimitive.content == "respuesta" } }
        assertEquals(listOf(owner.publickey), ana.engine.contacts().map(::key).filter { ana.engine.isPinned(it) })
    }

    @Test fun whatISendAFriendReachesMyOtherDeviceAsMine() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa")
        val phone = Person(net, "Tel", phoneKeys, record); val pc = Person(net, "PC", pcKeys, record)
        val ana = Person(net, "Ana")
        for (me in listOf(phone, pc)) {
            until("ana has a code") { ana.engine.pairingCode != null }
            me.engine.friends.requestByCode(ana.engine.pairingCode!!, "")
            until("ana gets the request") { ana.engine.requests().any { it.dir == "in" && it.pubkey == me.pubkey } }
            ana.engine.acceptRequest(me.pubkey)
            until("ana is a contact") { me.people().any { key(it) == ana.pubkey } }
        }
        phone.engine.sendDM(ana.pubkey, "hola desde el teléfono")
        until("the PC has it in ana's chat, as mine") { pc.engine.thread(ana.pubkey).any { it["text"]!!.jsonPrimitive.content == "hola desde el teléfono" } }
        val e = pc.engine.thread(ana.pubkey).single()
        assertEquals("out", e["dir"]!!.jsonPrimitive.content)
        assertTrue("no notice for my own message", pc.notices.none { it.fromPubkey == ana.pubkey })
    }

    @Test fun whatIsArrivingInPartsShowsInItsChatUntilItIsWhole() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa")
        val media = java.nio.file.Files.createTempDirectory("media").toFile()
        val phone = Person(net, "Tel", phoneKeys, record, media = media); val pc = Person(net, "PC", pcKeys, record)
        fun part(got: Int, done: Boolean = false, failed: Boolean = false, enc: String = pcKeys.encPub) =
            phone.phone.arriving.forEach { it(SealedSession.Arriving(null, pcKeys.publickey, enc, "f1", got, 4, done, failed)) }
        part(1)
        until("the PC's chat shows it arriving") { phone.engine.arriving[pcKeys.publickey]?.got == 1 }
        part(3)
        until("and how far it got") { phone.engine.arriving[pcKeys.publickey]?.got == 3 }
        part(4, done = true)
        // Whole, but not yet opened and kept: «opening the message…» until it shows (dueño, 2026-12-10).
        until("whole: it says it is opening it") { phone.engine.arriving[pcKeys.publickey]?.processing == true }
        pc.engine.friends.sendOwn(phone.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("type", "DM"); put("mid", "f-1"); put("text", ""); put("ts", 5L)
            put("file", kotlinx.serialization.json.buildJsonObject { put("name", "v.mp4"); put("mime", "video/mp4"); put("data", java.util.Base64.getEncoder().encodeToString(ByteArray(10) { 1 })) })
        })
        until("the message shows: the bubble goes") { phone.engine.thread(pcKeys.publickey).isNotEmpty() && phone.engine.arriving.isEmpty() }
        // Sealed with a key the record does not give that device: not shown.
        part(1, enc = SoftKeys().encPub)
        kotlinx.coroutines.delay(200)
        assertTrue("an impostor shows nothing", phone.engine.arriving.isEmpty())
    }

    /** El «archivo fantasma» (dueño, 2026-12-13): lo que se reenvía y ya está aquí no se baja otra vez, y se acusa. */
    @Test fun whatIsAlreadyHereIsNotDownloadedAgainAndIsAcknowledged() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa")
        val media = java.nio.file.Files.createTempDirectory("media").toFile()
        val phone = Person(net, "Tel", phoneKeys, record, media = media); val pc = Person(net, "PC", pcKeys, record)
        fun notice(id: String, enc: String = pcKeys.encPub) = SealedSession.Arriving(null, pcKeys.publickey, enc, id, 0, 1)
        assertEquals("nothing yet: download it", false, phone.engine.alreadyHave(notice("f-1")))
        pc.engine.friends.sendOwn(phone.pubkey, kotlinx.serialization.json.buildJsonObject {
            put("type", "DM"); put("mid", "f-1"); put("text", ""); put("ts", 5L)
            put("file", kotlinx.serialization.json.buildJsonObject { put("name", "v.mp4"); put("mime", "video/mp4"); put("data", java.util.Base64.getEncoder().encodeToString(ByteArray(10) { 1 })) })
        })
        until("the file is here, and acknowledged") { phone.engine.mediaFile("f-1") != null && pc.phone.got.count { it == "DM_ACK" } == 1 }
        assertEquals("a resend is not downloaded", true, phone.engine.alreadyHave(notice("f-1")))
        until("and it is acknowledged again, so the sender stops") { pc.phone.got.count { it == "DM_ACK" } == 2 }
        assertEquals("another message is", false, phone.engine.alreadyHave(notice("f-2")))
        assertEquals("an impostor learns nothing", false, phone.engine.alreadyHave(notice("f-1", SoftKeys().encPub)))
        // The entry came by the vault's backup, without the file: it has to be downloaded.
        assertTrue(phone.engine.mediaFile("f-1")!!.delete())
        assertEquals("without its file, it is downloaded", false, phone.engine.alreadyHave(notice("f-1")))
    }

    /** Cuánto va de un archivo no redibuja la pantalla: con el campo de escribir rehecho en cada parte no se podía escribir. */
    @Test fun howFarAFileGotIsNotAChangeOfTheScreen() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val phone = Person(net, "Tel", phoneKeys, recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa"))
        fun part(got: Int, done: Boolean = false) = phone.phone.arriving.forEach { it(SealedSession.Arriving(null, pcKeys.publickey, pcKeys.encPub, "p1", got, 40, done)) }
        delay(200)
        val changes = java.util.concurrent.atomic.AtomicInteger(); val steps = java.util.concurrent.atomic.AtomicInteger()
        phone.engine.onChange = { changes.incrementAndGet() }; phone.engine.onProgress = { steps.incrementAndGet() }
        part(1)
        until("the bubble shows: a change") { changes.get() == 1 }
        for (g in 2..30) { part(g); until("part $g") { phone.engine.arriving[pcKeys.publickey]?.got == g } }
        until("the rest is only progress") { steps.get() == 29 }
        assertEquals(1, changes.get())
        part(40, done = true)
        until("whole: a change again") { changes.get() == 2 }
    }

    /**
     * LOS AVISOS DE UNA PARTE LLEGAN DESORDENADOS (dueño, 2026-12-06: «Recibiendo un archivo… 66 %»
     * pegado debajo de un video que ya había llegado). Cada aviso se atiende en su corrutina: el de
     * una parte vieja puede terminar después del de «entero», y no puede volver a poner el aviso.
     */
    @Test fun aLateNoticeOfAPartDoesNotBringBackWhatAlreadyArrived() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa")
        val phone = Person(net, "Tel", phoneKeys, record)
        fun part(id: String, got: Int, done: Boolean = false) =
            phone.phone.arriving.forEach { it(SealedSession.Arriving(null, pcKeys.publickey, pcKeys.encPub, id, got, 6, done, false)) }
        // «entero» primero y la parte 4 después: lo que pasa cuando la corrutina de la 4 se retrasa.
        part("v1", 6, done = true)
        part("v1", 4)
        kotlinx.coroutines.delay(300)
        assertEquals("a file that arrived does not go back to arriving", true, phone.engine.arriving[pcKeys.publickey]?.processing)
        // Y una ráfaga de las seis a la vez, con la última diciendo «entero».
        for (g in 1..5) part("v2", g)
        part("v2", 6, done = true)
        kotlinx.coroutines.delay(300)
        assertEquals("after a burst, it is being opened", true, phone.engine.arriving[pcKeys.publickey]?.processing)
        // El aviso no retrocede: la 5 y luego la 3 dejan 5.
        part("v3", 5); part("v3", 3)
        until("it shows the furthest part") { phone.engine.arriving[pcKeys.publickey]?.got == 5 }
        kotlinx.coroutines.delay(200)
        assertEquals(5, phone.engine.arriving[pcKeys.publickey]?.got)
    }

    /** «Abriendo el mensaje…» que nunca se vuelve mensaje no se queda para siempre: se quita y se dice en el log. */
    @Test fun whatNeverShowsStopsShowingAsOpening() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val phone = Person(net, "Tel", phoneKeys, recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa"), processingMs = 300)
        val warns = CopyOnWriteArrayList<String>(); phone.engine.onWarn = { w, _ -> warns.add(w) }
        phone.phone.arriving.forEach { it(SealedSession.Arriving(null, pcKeys.publickey, pcKeys.encPub, "p1", 3, 3, true, false)) }
        until("it says it is opening it") { phone.engine.arriving[pcKeys.publickey]?.processing == true }
        until("and after the wait it goes, said in the log") { phone.engine.arriving.isEmpty() && warns.any { it.contains("never showed") } }
    }

    /** La lista va por cuándo LLEGÓ el último mensaje, no por cuándo se escribió (dueño, 2026-12-10). */
    @Test fun theListGoesByWhenAMessageArrivedHere() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val record = recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa")
        val phone = Person(net, "Tel", phoneKeys, record); val pc = Person(net, "PC", pcKeys, record)
        val before = System.currentTimeMillis()
        // Written long ago (it waited in the queue), received now.
        pc.engine.friends.sendOwn(phone.pubkey, kotlinx.serialization.json.buildJsonObject { put("type", "DM"); put("mid", "old"); put("text", "de anoche"); put("ts", 5L) })
        until("it arrives") { phone.engine.thread(pc.pubkey).isNotEmpty() }
        assertTrue("its activity is when it arrived", phone.engine.lastActivity(pc.pubkey) >= before)
        // Something arriving counts as now.
        val other = SoftKeys().publickey
        assertEquals(0L, phone.engine.lastActivity(other))
    }

    /** Lo que deja de recibir partes no se queda «recibiendo» para siempre: lo dice un rato, y se quita. */
    @Test fun whatStopsArrivingStopsShowingAsArriving() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val phone = Person(net, "Tel", phoneKeys, recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa"), stallMs = 300, failedShowMs = 300)
        val warns = CopyOnWriteArrayList<String>(); phone.engine.onWarn = { w, _ -> warns.add(w) }
        phone.phone.arriving.forEach { it(SealedSession.Arriving(null, pcKeys.publickey, pcKeys.encPub, "s1", 2, 3, false, false)) }
        until("it shows arriving") { phone.engine.arriving[pcKeys.publickey]?.got == 2 }
        until("after the stall it says it stopped") { phone.engine.arriving[pcKeys.publickey]?.code == "mailbox-stalled" && warns.any { it.contains("stopped arriving") } }
        until("and after a while it goes") { phone.engine.arriving.isEmpty() }
    }

    /**
     * POR DÓNDE LLEGA Y POR QUÉ NO (dueño, 2026-12-16): un fallo se queda en el chat con su motivo; si
     * quien lo mandó lo reenvía, espera, y el reenvío lo reemplaza; si no lo reenvía, lo dice.
     */
    @Test fun aFailureSaysWhyAndWaitsForTheResend() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val phone = Person(net, "Tel", phoneKeys, recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa"), resendWaitMs = 300)
        val pk = pcKeys.publickey
        fun fire(a: SealedSession.Arriving) = phone.phone.arriving.forEach { it(a) }
        fire(SealedSession.Arriving(null, pk, pcKeys.encPub, "mb-1", 0, 10, via = "tunnel"))
        until("it says by where") { phone.engine.arriving[pk]?.via == "tunnel" }
        fire(SealedSession.Arriving(null, pk, pcKeys.encPub, "mb-1", 3, 10, failed = true, via = "tunnel", code = "mailbox-stalled", retrying = true))
        until("the failure stays, waiting for the resend") { phone.engine.arriving[pk]?.let { it.failed && it.retrying && it.code == "mailbox-stalled" } == true }
        fire(SealedSession.Arriving(null, pk, pcKeys.encPub, "mb-2", 1, 10, via = "mailbox"))
        until("the resend replaces it") { phone.engine.arriving[pk]?.let { !it.failed && it.via == "mailbox" } == true }
        fire(SealedSession.Arriving(null, pk, pcKeys.encPub, "mb-2", 1, 10, failed = true, via = "mailbox", code = "mailbox-fetch-failed", status = 503, retrying = true))
        until("no resend in time: it says so") { phone.engine.arriving[pk]?.let { it.failed && !it.retrying && it.code == "resend-timeout" } == true }
    }

    /**
     * PONERSE AL DÍA, A LA VISTA (dueño, 2026-12-08): online, «Looking for messages…» while what came in
     * the queue keeps arriving, and it goes after a quiet moment; a file starting to arrive ends it.
     */
    @Test fun lookingForMessagesLastsUntilAQuietMomentOrAFileArriving() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val phone = Person(net, "Tel", phoneKeys, recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa"), quietMs = 400)
        assertFalse("not online yet: nothing to look for", phone.engine.fetching)
        assertFalse(phone.engine.everOnline)
        phone.phone.online.forEach { it() }
        assertTrue("online: looking for messages", phone.engine.fetching)
        assertTrue("and the next connecting is a reconnection", phone.engine.everOnline)
        // Something from the queue arrives: the quiet moment starts again.
        kotlinx.coroutines.delay(250)
        val queued = SealedSession.Message("T-x", SoftKeys().publickey, buildJsonObject { put("type", "HELLO") }, SoftKeys().encPub, true, 1L)
        phone.phone.listeners.forEach { it(queued) }
        kotlinx.coroutines.delay(250)
        assertTrue("a message from the queue keeps it looking", phone.engine.fetching)
        until("a quiet moment ends it") { !phone.engine.fetching }
        // Online again, and a file starts arriving: its «N %» takes over at once.
        phone.phone.online.forEach { it() }
        assertTrue(phone.engine.fetching)
        phone.phone.arriving.forEach { it(SealedSession.Arriving(null, pcKeys.publickey, pcKeys.encPub, "q1", 1, 3, false, false)) }
        assertFalse("a file arriving ends it", phone.engine.fetching)
    }

    /**
     * EL TIMBRE SE COMÍA LA NOTIFICACIÓN (dueño, 2026-12-22): «no viene nada más» no es «ya está en su
     * chat». A phone just woken takes seconds to read the book from the identity app; the message has
     * to count as pending until it announced itself and its receipt went back.
     */
    @Test fun aMessageOfMyPcCountsAsPendingUntilItIsAnnouncedAndAcknowledged() = runBlocking {
        val net = Net(); val phoneKeys = SoftKeys(); val pcKeys = SoftKeys()
        val slow = object : PeerBook.Storage {
            private val inner = PeerBook.MemoryStorage()
            override suspend fun load(): String? { delay(150); return inner.load() }
            override suspend fun save(text: String) = inner.save(text)
        }
        val phone = Person(net, "Tel", phoneKeys, recordOf(phoneKeys to "Teléfono", pcKeys to "PC de casa"), quietMs = 100, book = slow)
        val pc = net.Phone("PC", pcKeys)
        phone.phone.online.forEach { it() }
        pc.raw(phone.phone, buildJsonObject { put("type", "DM"); put("mid", "m1"); put("text", "listo"); put("ts", 1L) })
        until("nothing more is coming") { phone.engine.quiet }
        assertEquals("but this one is not in its chat yet", 1, phone.engine.arrivals.busy)
        assertTrue(phone.notices.isEmpty())
        until("done with it") { phone.engine.arrivals.busy == 0 }
        assertEquals(listOf("listo"), phone.notices.map { it.text })
        assertEquals(1, phone.engine.arrivals.announced)
        assertTrue("the receipt went back", pc.got.contains("DM_ACK"))
        // Its resend is acknowledged again and announced no more.
        pc.raw(phone.phone, buildJsonObject { put("type", "DM"); put("mid", "m1"); put("text", "listo"); put("ts", 1L) })
        until("the resend too") { pc.got.count { it == "DM_ACK" } == 2 }
        assertEquals(1, phone.notices.size)
    }

    @Test fun aContactIsTheirAccountAndEveryDeviceGetsTheMessage() = runBlocking {
        val net = Net(); val owner = SoftKeys(); val k1 = SoftKeys(); val k2 = SoftKeys()
        val card = cardFor(owner, k1, k2)
        val ana = Person(net, "Ana"); val b1 = Person(net, "Beto1", k1, acta(card)); val b2 = Person(net, "Beto2", k2, acta(card))
        until("ana has a code") { ana.engine.pairingCode != null }
        b1.engine.friends.requestByCode(ana.engine.pairingCode!!, "")
        until("ana gets the request") { ana.engine.requests().any { it.dir == "in" } }
        assertEquals("kept by the account, not the device", owner.publickey, ana.engine.requests().single().pubkey)
        ana.engine.acceptRequest(owner.publickey)
        until("beto sees ana") { b1.people().isNotEmpty() }
        assertEquals(listOf(owner.publickey), ana.people().map(::key))
        ana.engine.sendDM(owner.publickey, "a los dos")
        until("both devices got it") { b1.phone.got.contains("DM") && b2.phone.got.contains("DM") }
    }

    @Test fun aContactKeptByADeviceMovesToItsAccountWithItsThread() = runBlocking {
        val net = Net(); val owner = SoftKeys(); val k1 = SoftKeys()
        val ana = Person(net, "Ana"); val b1 = Person(net, "Beto", k1, acta(cardFor(owner, k1)))
        ana.peers.addContact(b1.pubkey, nickname = "Beto de antes")      // a contact from before 0.5.0
        ana.threads.put(b1.pubkey, buildJsonObject { put("id", "m1"); put("dir", "in"); put("text", "viejo"); put("ts", 1L) })
        b1.peers.addContact(ana.pubkey, nickname = "Ana")
        b1.engine.sendHelloTo(ana.pubkey)
        until("moved to the account") { ana.people().map(::key) == listOf(owner.publickey) }
        assertEquals("Beto de antes", ana.people().single()["nickname"]!!.jsonPrimitive.content)
        assertEquals(listOf("viejo"), ana.engine.thread(owner.publickey).map { it["text"]!!.jsonPrimitive.content })
    }
}
