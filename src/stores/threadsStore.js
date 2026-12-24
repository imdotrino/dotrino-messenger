import { defineStore } from 'pinia'
import { ref, computed, markRaw } from 'vue'
import { useConnectionStore } from './connectionStore'
import { useContactsStore } from './contactsStore'
import { useRequestsStore } from './requestsStore'
import { getFriends, hooks as friendHooks } from '../services/friends'
import { shouldNotifyKind } from '../services/notifications'
import { getIdentity } from '../services/identity'
import { getStore, onVaultChanged } from '../services/store'
import { getReputation } from '../services/reputation'
import { sanitizeMessage, sanitizeNickname } from '../utils/sanitize'
import { key as accountKey } from '../services/account'
import { checkPeer } from '../services/compat'
import { readFile, validIncomingFile, toBase64, fromBase64 } from '../utils/file'
import { asError } from '../utils/errors'
import { chatKey, splitKey, readChat } from '../utils/chat'

/** @typedef {import('../types').ThreadEntry} ThreadEntry */
/** @typedef {import('../types').Threads} Threads */
/** @typedef {import('../types').OutboxItem} OutboxItem */
/** @typedef {import('../types').ChatFile} ChatFile */
/** @typedef {import('../types').Peer} Peer */
/** @typedef {import('../types').IncomingMeta} IncomingMeta */
/** @typedef {import('@dotrino/profile/friends').Who} Who */

// LOS BYTES DE LOS ARCHIVOS van en su propio hilo del almacén (`file:<contacto>`). En el
// hilo de la conversación queda solo su descripción ({ name, mime, size, w, h }): ese hilo
// se copia entero a localStorage en cada cambio, y unos archivos lo llenarían en minutos.
//
// Y cada archivo va en TROZOS de 256 K caracteres de base64 (`<id>#<i>`): el respaldo en la
// bóveda no admite entradas de más de 270 KB (@dotrino/store ≥ 0.15.1: al salir crecen ×16/9 y
// el proxio lleva 512 K caracteres), y un archivo entero se quedaría solo en este navegador.
// Con 384 K ningún trozo llegaba a la bóveda (smoke:messenger-ladder, 2026-12-09).
const FILE_PREFIX = 'file:'
/** @param {string} pubkey */
const fileKey = (pubkey) => FILE_PREFIX + pubkey
const FILE_PIECE = 256 * 1024

// Contactos a los que ya contestamos el saludo esta sesión (por token). Evita la
// "tormenta de HELLO": un saludo de respuesta es a su vez un saludo, y dos contactos en
// línea entraban en ping-pong. Los tokens son de una conexión: al reconectar, se re-saluda.
/** @type {Set<string>} */
const greetedTokens = new Set()
// "Avalado por tu red": alguien en quien confías (directo/transitivo) tiene una
// atestación sobre este pubkey. Si sí → la solicitud notifica; si no → silenciosa.
/**
 * @param {string} pubkey
 * @returns {Promise<boolean>}
 */
async function isVouched (pubkey) {
  try {
    const rep = await getReputation()
    if (!rep) return false
    const r = await rep.reputationOf(pubkey)
    return (r?.trustedCount || 0) > 0
  } catch (_) { return false }
}

const MAX_THREAD = 1000   // cap per-thread history (server-side cap también)
const LEGACY_KEY = 'messenger_threads_v1'  // migración del antiguo localStorage
// El espejo local es DE LA CUENTA activa (services/account.js). Sin namespacear, los
// hilos de una cuenta se veían al entrar con otra.
//
// Es una FUNCIÓN, no una constante de módulo: los imports se evalúan mucho antes de
// que `resolveAccount()` resuelva, así que una constante se quedaba con la clave
// pelada para siempre — y entonces esto no namespacea nada.
const cacheKey = () => accountKey('messenger_threads_cache_v1')

/** @returns {Threads} */
const loadLocalCache = () => {
  try {
    const raw = localStorage.getItem(cacheKey())
    return raw ? JSON.parse(raw) : {}
  } catch { return {} }
}
/** @param {Threads} data */
const saveLocalCache = (data) => {
  try { localStorage.setItem(cacheKey(), JSON.stringify(data)) }
  catch (e) { console.warn('local thread cache write failed:', e) }
}

/**
 * EL PRIMER NO LEÍDO cuenta solo lo que llegó DESPUÉS del último mensaje leído o enviado. Antes era
 * el primero sin `_read` de todo el hilo, y uno viejo que llegaba sin la marca (sincronizado desde
 * otro aparato, o al cargar los anteriores) mandaba el scroll al principio del chat (dueño,
 * 2026-12-07: «volvió a pasar que el scroll se puso al inicio»).
 * @param {ThreadEntry[] | undefined} list
 * @returns {string | null}
 */
function firstUnreadOf (list) {
  if (!list?.length) return null
  let i = list.length
  while (i > 0 && list[i - 1].dir === 'in' && !list[i - 1]._read) i--
  return i < list.length ? list[i].id : null
}

/**
 * Une dos mapas de hilos por id de mensaje, ordenando por fecha. Gana el más completo:
 * un mensaje que solo está de un lado se queda, y de los repetidos gana el remoto
 * (que trae el `pending:false` de un envío ya confirmado).
 * @param {Threads|null|undefined} local
 * @param {Threads|null|undefined} remote
 * @returns {Threads}
 */
function mergeThreads (local, remote) {
  /** @type {Threads} */
  const out = {}
  for (const k of new Set([...Object.keys(local || {}), ...Object.keys(remote || {})])) {
    /** @type {Map<string, ThreadEntry>} */
    const byId = new Map()
    for (const e of (local?.[k] || [])) if (e?.id) byId.set(e.id, e)
    for (const e of (remote?.[k] || [])) if (e?.id) byId.set(e.id, { ...byId.get(e.id), ...e })
    out[k] = [...byId.values()].sort((a, b) => (a.ts || 0) - (b.ts || 0)).slice(-MAX_THREAD)
  }
  return out
}

/**
 * Thread entry shape: { id, dir: 'in'|'out', text, ts, pending?: boolean, file?: { name, mime, size, w, h }, waits?: 'online'|'direct'|'version' }
 * Threads are keyed by contact pubkey.
 *
 * WIRE PROTOCOL (protocol 2). Every message is an object SEALED by the transport pillar
 * (`requireSealed`, CONVENCIONES §4.1): the proxy sees neither the type nor the content.
 * Nothing goes in the clear, not even the greeting.
 *
 *   CONTACT_REQUEST / CONTACT_ACCEPT          friend requests: handled by @dotrino/profile/friends
 *   HELLO           { nickname, v, card? }   presence between contacts (token + nickname)
 *   DM              { text, ts, mid, file?, re?, ctx? }  a chat message — only from a contact. `re`
 *                                            is the mid it answers; `ctx.title`, where it comes from
 *                                            (a console of my PC, dotrino-terminal). `file` is
 *                                            { name, mime, data (base64), w, h }, sent as is;
 *                                            `text` is its caption
 *                                            `chat` ({ id, title }): the person who writes through one of MY
 *                                            devices (the WhatsApp agent); it gets its own thread
 *   DM_ACK          { id }
 *   DM_READ         { to, ids }   solo entre mis aparatos: lo leído en uno queda leído en todos
 *   RATING_QUERY    { queryId, subject }
 *   RATING_REPLY    { queryId, subject, mine, endorsements }
 *
 * WHO WROTE IT is decided by @dotrino/profile/friends (`receive`): the key that sealed it has to be
 * one of the contact's, or the one that identity announced signed.
 */
export const useThreadsStore = defineStore('threads', () => {
  const connection = useConnectionStore()
  const contacts = useContactsStore()
  const requests = useRequestsStore()
  const friends = getFriends()

  // Dispara la notificación in-app (App.vue observa lastIncomingDM) respetando
  // las preferencias del panel compartido. `kind`: 'message' | 'hello'.
  /**
   * @param {'message'|'hello'} kind
   * @param {import('../types').IncomingNotice} dm
   * @param {boolean} [vouched]
   */
  const notify = (kind, dm, vouched = false) => {
    if (!shouldNotifyKind(kind, vouched)) return
    lastIncomingDM.value = dm
  }

  const threads = ref(loadLocalCache())   // hidratación inmediata desde cache local
  const ACTIVE_KEY = accountKey('messenger_active_pubkey_v1')
  const activePubkey = ref(localStorage.getItem(ACTIVE_KEY) || null)
  /** @type {import('vue').Ref<OutboxItem[]>} */
  const outbox = ref([])        // messages that could not leave yet (no connection)
  // Último DM entrante decodificado, para que App.vue muestre la notificación
  // centrada cuando llegue uno nuevo.
  /** @type {import('vue').Ref<import('../types').IncomingNotice|null>} */
  const lastIncomingDM = ref(null)
  // id de mensaje → data URI de su archivo. Se llena al leer el almacén.
  const files = ref(/** @type {Record<string, string>} */ ({}))
  /** @type {Set<string>} */
  const filesLoaded = new Set()
  // La conversación cuyos archivos se están leyendo del almacén: mientras tanto, una foto con su
  // tamaño conocido ocupa ya su sitio, para que nada empuje el scroll al llegar.
  const readingFiles = ref('')
  // pubkey -> 'incompatible' | 'unknown'. Lo que dijo su saludo (§14).
  const peerCompat = ref(/** @type {Record<string, 'incompatible'|'unknown'>} */ ({}))

  // MIS OTROS APARATOS (dueño, 2026-12-04): el agente de terminal de la PC, otro navegador mío.
  // Quién es quién lo dice el acta (@dotrino/profile/friends `ownDevices`), no la libreta: no son
  // amigos y no hace falta solicitud. Cada uno tiene su hilo, como un contacto.
  /** @type {import('vue').Ref<import('@dotrino/profile/friends').OwnDevice[]>} */
  const ownDevices = ref([])
  const refreshOwnDevices = async () => {
    try { ownDevices.value = await friends.ownDevices() }
    catch (e) { console.warn('[messenger] could not read my devices:', asError(e).code || '', asError(e).message) }
  }
  /** @param {string|null|undefined} pubkey */
  const ownOf = (pubkey) => (pubkey && ownDevices.value.find(d => d.pub === splitKey(pubkey).pub)) || null
  /**
   * El chat al que va lo que se escribe en el hilo `key`, para el cable; nada si es un hilo corriente.
   * @param {string} key @returns {{ chat?: { id: string, title: string } }}
   */
  const chatOf = (key) => {
    const { chatId } = splitKey(key)
    return chatId ? { chat: { id: chatId, title: chatTitle(key) } } : {}
  }
  /** El título de un chat: el del último mensaje que lo trajo. @param {string} key */
  const chatTitle = (key) => (threads.value[key] || []).filter(e => e.chat).pop()?.chat || splitKey(key).chatId || ''
  /** El aparato como lo pinta la lista y la conversación: con su nombre del acta. */
  /** @param {import('@dotrino/profile/friends').OwnDevice} d @returns {Peer} */
  const ownAsPeer = (d) => ({ publickey: d.pub, nickname: d.label || d.pub.slice(0, 8), own: true })
  /** Una persona que escribe por un aparato mío, con su propio hilo. @param {string} key @returns {Peer} */
  const chatAsPeer = (key) => ({ publickey: key, nickname: chatTitle(key), own: true, chat: true })

  /**
   * El primer mensaje que estaba sin leer al abrir la conversación activa: ahí empieza el scroll
   * (dueño, 2026-12-04). Se apunta ANTES de marcar el hilo como leído; null si no había ninguno, y
   * entonces la conversación abre en el último.
   * @type {import('vue').Ref<string|null>}
   */
  const firstUnreadId = ref(null)
  // La app abre con la conversación de la última vez: también empieza en su primer no leído.
  if (activePubkey.value) firstUnreadId.value = firstUnreadOf(threads.value[activePubkey.value])
  const activeThread = computed(() => activePubkey.value ? (threads.value[activePubkey.value] || []) : [])
  const activeContact = computed(() => {
    if (!activePubkey.value) return null
    const c = contacts.findByPubkey(activePubkey.value)
    if (c) return c
    const d = ownOf(activePubkey.value)
    if (!d) return null
    return splitKey(activePubkey.value).chatId ? chatAsPeer(activePubkey.value) : ownAsPeer(d)
  })
  /** Mis aparatos con conversación, para la lista. */
  const ownThreads = computed(() => ownDevices.value.filter(d => (threads.value[d.pub] || []).length > 0).map(ownAsPeer))
  /** Las personas que escriben por un aparato mío, para la lista. */
  const chatThreads = computed(() => Object.keys(threads.value)
    .filter(k => splitKey(k).chatId && threads.value[k].length > 0 && ownOf(k)).map(chatAsPeer))
  /** Lo que queda sin leer en los chats de la lista: para el círculo de esta cuenta en la barra. */
  const unreadTotal = computed(() => [...contacts.contacts, ...ownThreads.value, ...chatThreads.value]
    .reduce((n, p) => n + (threads.value[p.publickey] || []).filter(e => e.dir === 'in' && !e._read).length, 0))

  // Carga inicial: pide los hilos al store remoto y, si encontramos un
  // localStorage legacy del messenger viejo, lo migramos una vez.
  const load = async () => {
    const store = await getStore()
    // Si el store remoto no está disponible, NO borramos lo que ya tenemos
    // en memoria (hidratado desde el cache local). Mejor mostrar histórico
    // potencialmente desactualizado que pantalla en blanco.
    if (!store) return
    // Migración one-time desde el localStorage del messenger antiguo
    try {
      const legacy = localStorage.getItem(LEGACY_KEY)
      if (legacy) {
        const oldThreads = JSON.parse(legacy)
        for (const [pk, arr] of Object.entries(oldThreads || {})) {
          if (!Array.isArray(arr)) continue
          for (const entry of arr) await store.appendMessage(pk, entry)
        }
        localStorage.removeItem(LEGACY_KEY)
        console.log('[threads] migrated legacy localStorage to store.dotrino.com')
      }
    } catch (e) { console.warn('legacy migration failed:', e) }

    // Carga el snapshot completo: para messenger es viable porque en general
    // hay pocas conversaciones. Si crece, podemos pasar a lazy-load por hilo.
    const summaries = await store.getThreadSummaries()
    /** @type {Threads} */
    const next = {}
    for (const k of Object.keys(summaries)) {
      if (k.startsWith(FILE_PREFIX)) continue // bytes de archivos: se leen al abrir la conversación
      next[k] = /** @type {ThreadEntry[]} */ (await store.listThread(k))
    }
    // SE FUSIONA, NO SE PISA. Antes esto era `threads.value = next` + guardar: si el
    // remoto contestaba PARCIAL —el vault todavía reconciliando, un hilo que no llegó—
    // el espejo local se sobreescribía con menos de lo que tenía y esos mensajes se
    // perdían para siempre. El guard de «remoto vacío» solo cubría el todo-o-nada.
    threads.value = mergeThreads(threads.value, next)
    saveLocalCache(threads.value)
    refreshOwnDevices()
  }

  // Apend optimista en memoria + escritura asíncrona al store remoto.
  // El UI ve el cambio al instante; si la escritura falla queda log.
  /**
   * @param {string} pubkey
   * @param {Omit<ThreadEntry, 'id'|'ts'> & { id?: string, ts?: number }} entry se le pone id y ts si no los trae
   */
  const append = async (pubkey, entry) => {
    if (!entry.id) entry.id = crypto.randomUUID()
    if (!entry.ts) entry.ts = Date.now()
    if (!threads.value[pubkey]) threads.value[pubkey] = []
    // LA RECEPCIÓN ES ASÍNCRONA (dueño, 2026-12-07): un mensaje nuevo puede llegar antes que uno
    // viejo (un archivo por el buzón tarda más que el texto que salió detrás). Se coloca por su
    // hora de envío, no al final: el chat queda en el orden en que se escribió.
    const list = threads.value[pubkey]
    let at = list.length
    while (at > 0 && (list[at - 1].ts || 0) > entry.ts) at--
    list.splice(at, 0, /** @type {ThreadEntry} */ (entry))
    if (threads.value[pubkey].length > MAX_THREAD) {
      threads.value[pubkey] = threads.value[pubkey].slice(-MAX_THREAD)
    }
    saveLocalCache(threads.value)
    const store = await getStore()
    if (store) {
      try { await store.appendMessage(pubkey, entry) }
      catch (e) { console.warn('store.appendMessage failed:', e) }
    }
  }

  // Actualiza un campo de una entry existente y la persiste de nuevo. Útil
  // para marcar `pending: false` tras DM_ACK.
  /**
   * @param {string} pubkey
   * @param {string} entryId
   * @param {Partial<ThreadEntry>} patch
   */
  const updateEntry = async (pubkey, entryId, patch) => {
    const arr = threads.value[pubkey]
    if (!arr) return
    const e = arr.find(x => x.id === entryId)
    if (!e) return
    Object.assign(e, patch)
    saveLocalCache(threads.value)
    const store = await getStore()
    if (store) { try { await store.appendMessage(pubkey, e) } catch (_) {} }
  }

  /**
   * Marca como leído lo recibido en un hilo. El contador de no leídos se calculaba
   * con `!e._read` y NADIE escribía `_read` nunca, así que la burbuja enseñaba el
   * total de mensajes recibidos y no bajaba jamás.
   * @param {string} pubkey
   */
  const markThreadRead = async (pubkey) => {
    const arr = threads.value[pubkey]
    if (!arr) return
    const unread = arr.filter(e => e.dir === 'in' && !e._read)
    if (!unread.length) return
    for (const e of unread) e._read = true
    saveLocalCache(threads.value)
    tellRead(pubkey, unread.map(e => e.id))
    const store = await getStore()
    if (!store) return
    for (const e of unread) {
      try { await store.appendMessage(pubkey, e) } catch (_) { /* se reintenta al releer */ }
    }
  }

  /**
   * LEÍDO AQUÍ, LEÍDO EN MIS OTROS APARATOS (dueño, 2026-12-24: avisos fantasma). El respaldo de la
   * bóveda compara id y fecha, y leer no cambia ninguno: el teléfono dejaba puesto el aviso de algo ya
   * leído en el PC. Se le dice a cada aparato del acta (`DM_READ`), sin timbrar.
   * @param {string} pubkey el hilo
   * @param {string[]} ids
   */
  const tellRead = (pubkey, ids) => {
    for (const d of ownDevices.value) {
      friends.sendOwn(d.pub, { type: 'DM_READ', to: pubkey, ids: ids.slice(-200) }, { quiet: true })
        .catch((e) => console.warn('[messenger] could not tell my device what was read:', d.label || d.pub.slice(0, 8), asError(e).message))
    }
  }

  /** Lo que leí en otro aparato mío: aquí también queda leído. @param {{ to?: unknown, ids?: unknown }} payload */
  const handleRead = async (payload) => {
    if (typeof payload.to !== 'string' || !Array.isArray(payload.ids)) return
    const ids = new Set(payload.ids.slice(-200))
    const seen = (threads.value[payload.to] || []).filter(e => e.dir === 'in' && !e._read && ids.has(e.id))
    for (const e of seen) await updateEntry(payload.to, e.id, { _read: true })
  }

  /** @param {string|null} pubkey */
  const setActive = (pubkey) => {
    firstUnreadId.value = pubkey ? firstUnreadOf(threads.value[pubkey]) : null
    activePubkey.value = pubkey
    if (pubkey) {
      localStorage.setItem(ACTIVE_KEY, pubkey)
      if (!ownOf(pubkey)) sendHelloTo(pubkey)
      markThreadRead(pubkey).catch(() => {})
      loadFiles(pubkey).then(() => askMissingFiles(pubkey)).catch((e) => console.warn('[messenger] asking for missing files:', asError(e).message))
    } else {
      localStorage.removeItem(ACTIVE_KEY)
    }
  }

  // ------------------------------------------------------------------------
  // Sending: everything sealed, by the most direct road the pillar has
  // ------------------------------------------------------------------------

  /**
   * Seal `payload` to a contact, to every device of their account (@dotrino/profile/friends).
   * @param {string} pubkey
   * @param {object} payload
   * @param {{ quiet?: boolean, queue?: boolean }} [opts]
   */
  const sendToContact = (pubkey, payload, opts) => ownOf(pubkey)
    // A un aparato mío: por pubkey, a su llave del acta (la cola lo guarda si está apagado).
    ? friends.sendOwn(splitKey(pubkey).pub, payload, { quiet: !!opts?.quiet })
    : friends.send(pubkey, payload, opts)

  /** What I send about myself: nickname, version and my profile card (@dotrino/profile/friends). */
  const whoAmI = async () => {
    const id = await getIdentity()
    if (!id) return null
    return friends.me()
  }

  /**
   * @param {string} pubkey
   * @param {string} text
   * @param {string | null} [re] el mensaje al que contesta («Responder», dueño 2026-12-06): viaja como
   *   `re: <mid>`, y la consola del PC que mandó ese mensaje recibe la respuesta tecleada (dotrino-terminal).
   */
  const sendDM = async (pubkey, text, re = null) => {
    const trimmed = sanitizeMessage(text)
    if (!trimmed) return
    if (!contacts.findByPubkey(pubkey) && !ownOf(pubkey)) throw new Error('Unknown contact')

    /** @type {ThreadEntry} */
    const entry = { id: crypto.randomUUID(), dir: 'out', text: trimmed, ts: Date.now(), pending: true, ...(re ? { re } : {}) }
    append(pubkey, entry)
    await deliver({ pubkey, entryId: entry.id, text: trimmed, ts: entry.ts, ...(re ? { re } : {}) })
    copyToOwn(pubkey, { mid: entry.id, text: trimmed, ts: entry.ts, ...(re ? { re } : {}) })
  }

  /**
   * COPIA A MIS OTROS APARATOS de lo que le mando a un amigo (dueño, 2026-12-05: «un mensaje mío
   * no me llegó a mí mismo en otro dispositivo»). Antes solo llegaba dando la vuelta por la
   * bóveda, en la siguiente sincronización del otro aparato. Va sellada a cada aparato del acta,
   * sin timbre: en vivo si está conectado, y si no, en la cola de 24 h. El otro la pone en el
   * chat como mía (`DM_COPY`). A mis propios aparatos no se copia: esa conversación ya es entre ellos.
   * @param {string} pubkey el amigo
   * @param {{ mid: string, text: string, ts: number, file?: ChatFile, re?: string }} msg
   */
  const copyToOwn = (pubkey, msg) => {
    const { pub, chatId } = splitKey(pubkey)
    if (ownOf(pubkey) && !chatId) return
    for (const d of ownDevices.value) {
      if (d.pub === pub) continue // el aparato por el que escribe esa persona ya lo recibió
      friends.sendOwn(d.pub, { type: 'DM_COPY', to: pub, ...msg, ...chatOf(pubkey) }, { quiet: true })
        .catch((e) => console.warn('[messenger] copy to my device failed:', d.label || d.pub.slice(0, 8), asError(e).code || '', asError(e).message))
    }
  }

  /**
   * Manda un archivo TAL CUAL (con `caption` opcional). Si no cabe por el camino de ahora,
   * queda pendiente: `waits: 'online'` hasta que el contacto se conecte, `'direct'` hasta que
   * haya canal directo. Devuelve la entrada.
   * @param {string} pubkey
   * @param {File} file
   * @param {string} [caption]
   * @returns {Promise<ThreadEntry>}
   */
  const sendFile = async (pubkey, file, caption = '') => {
    if (!contacts.findByPubkey(pubkey) && !ownOf(pubkey)) throw new Error('Unknown contact')
    // markRaw: los bytes no se vuelven reactivos al pasar por el outbox.
    const f = markRaw(await readFile(file))
    const text = sanitizeMessage(caption || '')
    /** @type {ThreadEntry} */
    const entry = { id: crypto.randomUUID(), dir: 'out', text, ts: Date.now(), pending: true, file: { name: f.name, mime: f.mime, size: f.size, w: f.w, h: f.h } }
    await saveFile(pubkey, entry.id, f)
    append(pubkey, entry)
    await deliver({ pubkey, entryId: entry.id, text, ts: entry.ts, file: f })
    copyToOwn(pubkey, { mid: entry.id, text, ts: entry.ts, file: f })
    return entry
  }

  /**
   * Lo que el hilo guarda de un archivo; los bytes van aparte. `of` marca uno incompleto.
   * @param {ChatFile} f
   * @returns {import('../types').FileMeta}
   */
  const fileMeta = (f) => ({ name: f.name, mime: f.mime, size: f.size, w: f.w, h: f.h, ...(f.of ? { of: f.of } : {}) })

  /**
   * UN REPETIDO QUE TRAE EL ARCHIVO ENTERO sustituye al que llegó incompleto (quien lo mandó lo
   * reenvió). Uno incompleto no pisa nada.
   * @param {string} pubkey @param {string} id @param {ChatFile} f
   */
  const wholeFileLate = async (pubkey, id, f) => {
    const e = (threads.value[pubkey] || []).find((x) => x.id === id)
    if (!e?.file?.of || f.of) return
    await saveFile(pubkey, id, f)
    await updateEntry(pubkey, id, { file: fileMeta(f) })
  }

  // ---------------------------------------------------------------------------------------------
  // LO QUE NO ESTÁ SE PIDE (dueño, 2026-12-18: «¿por qué no intenta descargar?»). El historial va
  // entre los aparatos de la cuenta por el respaldo de la bóveda, y el respaldo no lleva los bytes:
  // un video que llegó al teléfono era aquí un mensaje con «no está en este aparato» y nada más; el
  // CDN de la cuenta guarda hasta 512 KB, así que un video tampoco está ahí. Ahora el chat abierto
  // pide, por el id del mensaje, a mis otros aparatos (el agente de la PC entre ellos) y, si es el
  // chat de un contacto, a ese contacto: quien tiene los bytes los da (FILE_GIVE) y entran en el
  // mensaje que los esperaba. Una vez cada FILE_ASK_AGAIN_MS por archivo.
  const FILE_ASK_SHOW_MS = 60_000
  const FILE_ASK_AGAIN_MS = 5 * 60_000
  /** @type {Map<string, number>} id → cuándo se pidió */
  const fileAskedAt = new Map()
  /** Los que se están pidiendo ahora: el chat dice «pidiéndolo» en vez de «no está». */
  const askingFiles = ref(/** @type {Record<string, true>} */ ({}))

  /** @param {any} e */
  const wantsFile = (e) => !!e?.file && (!!e.file.of || !files.value[e.id])

  /** @param {string} pubkey */
  const askMissingFiles = async (pubkey) => {
    const now = Date.now()
    const ids = (threads.value[pubkey] || []).filter(wantsFile).map(e => e.id)
      .filter(id => !(now - (fileAskedAt.get(id) || 0) < FILE_ASK_AGAIN_MS))
    if (!ids.length) return
    const toContact = !ownOf(pubkey) && !splitKey(pubkey).chatId
    for (const id of ids) {
      fileAskedAt.set(id, now)
      askingFiles.value = { ...askingFiles.value, [id]: true }
      setTimeout(() => { const { [id]: _, ...rest } = askingFiles.value; askingFiles.value = rest }, FILE_ASK_SHOW_MS)
      const ask = { type: 'FILE_ASK', id }
      for (const d of ownDevices.value) {
        friends.sendOwn(d.pub, ask, { quiet: true }).catch((e) => console.warn('[messenger] file ask to', d.label || d.pub.slice(0, 8), asError(e).message))
      }
      if (toContact) sendToContact(pubkey, ask, { quiet: true }).catch((e) => console.warn('[messenger] file ask to the contact:', asError(e).message))
    }
  }

  /**
   * Alguien pide el archivo del mensaje `id`: si está en uno de los chats `pks` y entero en este
   * aparato, vuelve con `reply`.
   * @param {unknown} id @param {string[]} pks @param {(p: object) => Promise<unknown>} reply
   */
  const giveFile = async (id, pks, reply) => {
    if (typeof id !== 'string' || !id || id.length > 64) return
    const pk = pks.find(p => (threads.value[p] || []).some(e => e.id === id))
    if (!pk) return
    const entry = (threads.value[pk] || []).find(e => e.id === id)
    if (!entry?.file || entry.file.of) return
    await loadFiles(pk)
    const uri = files.value[id]
    if (!uri) return
    const data = fromBase64(uri.slice(uri.indexOf(',') + 1))
    if (!data) return
    try { await reply({ type: 'FILE_GIVE', id, file: { name: entry.file.name, mime: entry.file.mime, size: data.length, data, w: entry.file.w || 0, h: entry.file.h || 0 } }) }
    catch (e) { console.warn('[messenger] could not give the file', id, asError(e).message) }
  }

  /**
   * El archivo de un mensaje que lo esperaba: solo en uno de los chats `pks`, solo si aquí falta.
   * @param {any} payload @param {string[]} pks
   */
  const takeFile = async (payload, pks) => {
    const id = payload?.id
    if (typeof id !== 'string') return
    const f = validIncomingFile(payload.file)
    if (!f || f.of) return
    for (const pk of pks) await loadFiles(pk).catch(() => {})
    const pk = pks.find(p => (threads.value[p] || []).some(e => e.id === id && wantsFile(e)))
    if (!pk) return
    await saveFile(pk, id, f)
    await updateEntry(pk, id, { file: fileMeta(f) })
    const { [id]: _, ...rest } = askingFiles.value; askingFiles.value = rest
  }

  /**
   * Guarda los bytes de un archivo en su hilo aparte (en base64: el almacén guarda JSON).
   * @param {string} pubkey
   * @param {string} id el del mensaje
   * @param {ChatFile} f
   */
  const saveFile = async (pubkey, id, f) => {
    const b64 = toBase64(f.data)
    files.value = { ...files.value, [id]: `data:${f.mime};base64,${b64}` }
    const store = await getStore()
    if (!store) return
    const n = Math.max(1, Math.ceil(b64.length / FILE_PIECE))
    try {
      for (let i = 0; i < n; i++) {
        await store.appendMessage(fileKey(pubkey), {
          id: `${id}#${i}`, msg: id, i, n, ts: Date.now(), mime: f.mime,
          data: b64.slice(i * FILE_PIECE, (i + 1) * FILE_PIECE)
        })
      }
    } catch (e) { console.warn('[messenger] could not store the file:', asError(e).code || '', asError(e).message) }
  }

  /**
   * Lee del almacén los archivos de una conversación (una vez por sesión).
   * @param {string} pubkey
   */
  const loadFiles = async (pubkey) => {
    if (!pubkey || filesLoaded.has(pubkey)) return
    const store = await getStore()
    if (!store) return
    filesLoaded.add(pubkey)
    readingFiles.value = pubkey
    try {
      const list = await store.listThread(fileKey(pubkey))
      /** @type {Map<string, { mime: string, n: number, parts: string[] }>} */
      const byFile = new Map()
      for (const e of list || []) {
        if (!e?.msg || typeof e.data !== 'string' || !e.mime || !Number.isInteger(e.i) || !Number.isInteger(e.n)) continue
        let f = byFile.get(e.msg)
        if (!f) { f = { mime: e.mime, n: e.n, parts: [] }; byFile.set(e.msg, f) }
        f.parts[e.i] = e.data
      }
      const next = { ...files.value }
      for (const [id, f] of byFile) {
        const parts = f.parts.slice(0, f.n)
        // Un archivo al que le falta un trozo (todavía llegando de otro aparato) no se enseña a medias.
        if (parts.length === f.n && parts.every((p) => typeof p === 'string')) next[id] = `data:${f.mime};base64,${parts.join('')}`
      }
      files.value = next
    } catch (e) {
      filesLoaded.delete(pubkey)
      console.warn('[messenger] could not read the files:', asError(e).code || '', asError(e).message)
    } finally {
      if (readingFiles.value === pubkey) readingFiles.value = ''
    }
  }

  /**
   * Por dónde va un contacto ahora: el mejor camino entre sus aparatos conectados.
   * @param {string} pubkey
   */
  const routeOf = (pubkey) => ownOf(pubkey)
    // A mis aparatos se les escribe por llave: el pilar dice por dónde va (directo, TURN o el
    // proxio). Estaba fijo en 'proxy', y con eso el chat avisaba de un tope que no aplicaba.
    ? connection.wsProxyClient.routeToPubkey(splitKey(pubkey).pub)
    : friends.routeOf(pubkey)

  /**
   * Un token que murió (la otra punta se fue) deja de usarse para escribirle.
   * @param {string} token
   */
  const forgetToken = (token) => friends.forgetDevice(token)

  /**
   * EL ✓ LO PONE EL ACUSE DEL OTRO LADO, NO QUE AQUÍ SALIERA. Hasta 0.8.x un mensaje se daba
   * por entregado en cuanto salía de este aparato: si se perdía por el camino (un canal
   * directo medio caído, la otra punta con una versión vieja), aquí se veía ✓ y nadie lo
   * volvía a mandar. Ahora, lo que sale en vivo y no se confirma en ACK_WAIT_MS se manda otra
   * vez por la cola del proxio (por pubkey), que se lo entrega al reconectar; el otro lado
   * descarta el repetido por su id.
   */
  const ACK_WAIT_MS = 10000
  /** @param {OutboxItem} item */
  const awaitAck = (item) => {
    setTimeout(async () => {
      const e = (threads.value[item.pubkey] || []).find(x => x.id === item.entryId)
      if (!e || !e.pending) return
      try {
        await sendToContact(item.pubkey, { type: 'DM', text: item.text, ts: item.ts, mid: item.entryId, ...(item.re ? { re: item.re } : {}), ...chatOf(item.pubkey) }, { queue: true })
      } catch (err) {
        console.warn('[messenger] unacknowledged DM could not be queued, will retry:', asError(err).code || '', asError(err).message)
        if (!outbox.value.some(x => x.entryId === item.entryId)) outbox.value.push(item)
      }
    }, ACK_WAIT_MS)
  }

  /**
   * Sends one outgoing DM; if it cannot leave now, it stays in the outbox.
   * @param {OutboxItem} item
   * @returns {Promise<boolean>} true if it left
   */
  const deliver = async (item) => {
    try {
      // Si va en vivo (el contacto está conectado) hay que vigilar el acuse; si no, ya va a la
      // cola. Si no se sabe por dónde va, se vigila: reencolar de más lo descarta el otro lado.
      const live = !item.file && (await routeOf(item.pubkey).catch(() => 'unknown')) !== 'offline'
      await sendToContact(item.pubkey, { type: 'DM', text: item.text, ts: item.ts, mid: item.entryId, ...(item.file ? { file: item.file } : {}), ...(item.re ? { re: item.re } : {}), ...chatOf(item.pubkey) })
      // Un archivo también se da por entregado con el acuse: va en partes, y si la otra punta
      // se va a mitad, no llega entero aunque aquí todo saliera.
      if (item.file) await updateEntry(item.pubkey, item.entryId, { waits: null })
      if (live) awaitAck(item)
      return true
    } catch (e) {
      console.warn('[messenger] DM could not be sent, will retry:', asError(e).code || '', asError(e).message)
      // No cabe por el camino de ahora: sale cuando el contacto se conecte, o cuando haya
      // canal directo. Se dice en la burbuja, no se queda en un ⌛ mudo.
      if (asError(e).code === 'too-big-for-queue') updateEntry(item.pubkey, item.entryId, { waits: 'online' })
      // `not-paired`: una cuenta sin bóveda tampoco tiene buzón donde dejarlo.
      if (['too-big-for-relay', 'direct-lost', 'needs-direct-or-config', 'not-paired'].includes(asError(e).code || '')) updateEntry(item.pubkey, item.entryId, { waits: 'direct' })
      // La otra punta dijo en su saludo que no entiende bytes (una versión anterior, la app
      // nativa): sale cuando se actualice y vuelva a saludar.
      if (asError(e).code === 'peer-no-binary') updateEntry(item.pubkey, item.entryId, { waits: 'version' })
      if (!outbox.value.some(x => x.entryId === item.entryId)) outbox.value.push(item)
      return false
    }
  }

  const flushOutbox = async () => {
    if (outbox.value.length === 0) return
    const pending = outbox.value
    outbox.value = []
    for (const item of pending) await deliver(item)
  }

  // ---- Greeting between contacts (presence) ------------------------------

  /**
   * Say hello to a contact: by token if they are online, by pubkey (quietly) if not.
   * @param {string} pubkey
   */
  const sendHelloTo = async (pubkey) => {
    try {
      if (ownOf(pubkey)) return
      const me = await whoAmI()
      if (!me) return
      // Una cuenta sin aparatos conocidos (Dotrino antes de escribir) no tiene a quién saludar.
      if (!contacts.recipientsOf(pubkey).length) return
      await sendToContact(pubkey, { type: 'HELLO', ...me }, { quiet: true })
    } catch (e) { console.warn('[messenger] hello failed:', asError(e).code || '', asError(e).message) }
  }

  // Reply to a greeting ONCE per token (anti-storm).
  /**
   * @param {string|null} token
   * @param {string} pubkey
   */
  const greetBack = async (token, pubkey) => {
    if (!token || greetedTokens.has(token)) return
    greetedTokens.add(token)
    await sendHelloTo(pubkey)
  }

  // ---- Contact requests: @dotrino/profile/friends --------------------------------

  /**
   * Ask someone to be a contact (their requests inbox; nobody is a contact until they accept).
   * @param {{ token?: string|null, pubkey: string, alias?: string, card?: import('@dotrino/profile/friends').ProfileCard | null }} o
   */
  const sendContactRequest = ({ token, pubkey, alias, card = null }) => friends.request({ token, pubkey, alias, card })

  // ------------------------------------------------------------------------
  // Inbound
  // ------------------------------------------------------------------------

  /**
   * @param {string|null} fromToken
   * @param {unknown} raw lo que abrió el pilar, sin validar
   * @param {IncomingMeta} [meta]
   */
  const handleIncoming = async (fromToken, raw, meta = {}) => {
    const payload = /** @type {import('../types').WirePayload} */ (raw)
    // Sellado, autenticado, sin bloqueados, y las solicitudes de amistad: @dotrino/profile/friends.
    const r = await friends.receive(fromToken, payload, meta)
    if (!r || r.handled) return
    const who = r.who
    // One of MY devices (the record says so, not the book): its own thread, no friendship.
    if (who.own) {
      if (!ownOf(who.own.pub)) ownDevices.value = [...ownDevices.value.filter(d => d.pub !== who.own?.pub), who.own]
      if (payload.type === 'DM') {
        const chat = payload.chat === undefined ? null : readChat(payload.chat)
        if (payload.chat !== undefined && !chat) { console.warn('[messenger] a chat that could not be read: message dropped'); return }
        const peer = chat ? { publickey: chatKey(who.own.pub, chat.id), nickname: chat.title, own: true, chat: true } : ownAsPeer(who.own)
        return handleDM(null, peer, payload, meta)
      }
      if (payload.type === 'DM_ACK') return handleAck(payload)
      if (payload.type === 'DM_COPY') return handleCopy(payload)
      if (payload.type === 'DM_READ') return handleRead(payload)
      // Un aparato mío pide un archivo que no tiene: de cualquier chat mío.
      const own = who.own
      if (payload.type === 'FILE_ASK') return giveFile(payload.id, Object.keys(threads.value), (p) => friends.sendOwn(own.pub, p, { quiet: true }))
      if (payload.type === 'FILE_GIVE') return takeFile(payload, Object.keys(threads.value))
      return
    }
    // From here on, only contacts. A stranger's message goes nowhere — not to a chat,
    // not to the inbox.
    if (!who.contact) return
    switch (payload.type) {
      case 'HELLO':        return handleHello(fromToken, /** @type {Who & { contact: Peer }} */ (who), payload)
      case 'DM':           return handleDM(fromToken, who.contact, payload, meta)
      case 'DM_ACK':       return handleAck(payload)
      // Un contacto pide solo lo que está en SU chat, y lo que da va solo ahí.
      case 'FILE_ASK':     { const pk = who.contact.publickey; return giveFile(payload.id, [pk], (p) => sendToContact(pk, p, { quiet: true })) }
      case 'FILE_GIVE':    return takeFile(payload, [who.contact.publickey])
      case 'RATING_QUERY': return handleRatingQuery(who.contact, payload)
      case 'RATING_REPLY': return handleRatingReply(payload)
    }
  }

  // LO QUE ESTÁ LLEGANDO (dueño, 2026-12-05: «si está sincronizando algo, no debería aparecer en
  // el chat algo como (...)?»). Un archivo grande llega en partes y el mensaje solo aparece con la
  // última: mientras tanto, el chat de quien lo manda enseña «recibiendo…» con cuánto va.
  // Quién es se resuelve como un mensaje (`friends.authenticate`): un extraño no enseña nada.
  // Y CUANDO YA ESTÁ ENTERO, «abriendo el mensaje…» hasta que aparece (dueño, 2026-12-10: «después
  // de finalizar con la carga la carga desaparece y demora varios segundos en aparecer el mensaje»).
  // Y POR DÓNDE VIENE Y POR QUÉ NO LLEGA (dueño, 2026-12-16: «una burbuja que explique qué pasa con
  // el archivo, por qué no llega o cómo va llegando»): `via` es el camino que el pilar ve, y un fallo
  // se queda en el chat con su motivo. Si quien lo mandó lo reenvía por otro camino (`retrying`), la
  // burbuja lo dice y espera; el reenvío la reemplaza.
  /** @type {import('vue').Ref<Record<string, { id: string, got: number, of: number, via?: string, processing?: boolean, failed?: boolean, code?: string, status?: number, retrying?: boolean, since: number }>>} */
  const incoming = ref({})
  /** Lo que espera un reenvío y no recibe nada en este plazo pasa a «no llegó». */
  const RESEND_WAIT_MS = 120_000
  /** Un «no llegó» se queda en el chat este rato (o hasta que llegue otra cosa de ese chat). */
  const FAILED_SHOW_MS = 10 * 60_000
  /** Lo «abriendo» que no se vuelve mensaje en este plazo se quita (y se dice en la consola). */
  const PROCESSING_MS = 60_000
  /** @param {string} key */
  const dropIncoming = (key) => {
    const { [key]: _gone, ...rest } = incoming.value
    incoming.value = rest
  }
  /** El mensaje que se estaba abriendo en el chat de `pubkey` ya está: la burbuja se va. @param {string} pubkey */
  const landed = (pubkey) => { const x = incoming.value[pubkey]; if (x?.processing || x?.failed) dropIncoming(pubkey) }
  /**
   * CUÁNDO SE MOVIÓ EL CHAT, para el orden de la lista (dueño, 2026-12-10: «los chats se ordenan de
   * acuerdo a la recepción de mensajes»): cuándo LLEGÓ aquí un mensaje (`rx`), no cuándo lo escribió
   * quien lo manda. Lo que está llegando ahora cuenta como ahora.
   * @param {string} pubkey
   */
  const lastActivity = (pubkey) => {
    let at = 0
    for (const e of threads.value[pubkey] || []) at = Math.max(at, e.rx || e.ts || 0)
    return Math.max(at, incoming.value[pubkey]?.since || 0)
  }
  /** @type {Map<string, Promise<string | null>>} el hilo de cada mensaje en partes, resuelto una vez */
  const incomingThread = new Map()
  /**
   * @param {string} fromToken
   * @param {import('@dotrino/proxy-client').IncomingProgress} p
   * @param {any} meta
   */
  const handleIncomingProgress = async (fromToken, p, meta = {}) => {
    let thread = incomingThread.get(p.id)
    if (!thread) {
      thread = friends.authenticate(fromToken, meta).then((who) => {
        if (!who) return null
        if (who.own) return who.own.pub
        return who.contact ? who.contact.publickey : null
      })
      incomingThread.set(p.id, thread)
    }
    const key = await thread
    if (p.failed) {
      incomingThread.delete(p.id)
      if (!key) return
      const failed = { id: p.id, got: p.got, of: p.of, via: p.via, failed: true, code: p.code, status: p.status, retrying: !!p.retrying, since: Date.now() }
      incoming.value = { ...incoming.value, [key]: failed }
      console.warn(`[messenger] a message did not arrive by ${p.via}: ${p.code}${p.status ? ` (${p.status})` : ''}${p.retrying ? ', the sender resends it by another way' : ''}`)
      const still = () => incoming.value[key]?.id === p.id && incoming.value[key]?.failed && incoming.value[key]?.since === failed.since
      if (p.retrying) {
        setTimeout(() => {
          if (!still()) return
          incoming.value = { ...incoming.value, [key]: { ...failed, retrying: false, code: 'resend-timeout', status: undefined, since: Date.now() } }
          console.warn('[messenger] the sender did not resend it')
          setTimeout(() => { if (incoming.value[key]?.code === 'resend-timeout' && incoming.value[key]?.id === p.id) dropIncoming(key) }, FAILED_SHOW_MS)
        }, RESEND_WAIT_MS)
      } else setTimeout(() => { if (still()) dropIncoming(key) }, FAILED_SHOW_MS)
      return
    }
    if (!key) return
    const since = incoming.value[key]?.since || Date.now()
    if (p.done) {
      incomingThread.delete(p.id)
      incoming.value = { ...incoming.value, [key]: { id: p.id, got: p.of, of: p.of, via: p.via, processing: true, since } }
      setTimeout(() => {
        if (incoming.value[key]?.id !== p.id || !incoming.value[key]?.processing) return
        dropIncoming(key)
        console.warn('[messenger] a whole message never showed in its chat')
      }, PROCESSING_MS)
      return
    }
    const prev = incoming.value[key]
    incoming.value = { ...incoming.value, [key]: { id: p.id, got: p.got, of: p.of, via: p.via, ...(p.asking ? { asking: p.asking } : {}), since: prev?.failed ? Date.now() : since } }
  }

  /**
   * ¿YA TENGO ESTE MENSAJE? (`hasMessage` de proxy-client 0.71.0; dueño, 2026-12-13: «se puso a cargar
   * un archivo fantasma que creería era uno que ya descargó»). Quien manda reintenta hasta que se le
   * acusa; lo que ya está aquí no se baja otra vez: se acusa y ya.
   * @param {string} id @param {string} fromToken @param {any} meta
   * @returns {Promise<boolean>}
   */
  const alreadyHave = async (id, fromToken, meta) => {
    const entry = Object.values(threads.value).flat().find((e) => e.id === id)
    if (!entry) return false
    // Uno que llegó incompleto se baja otra vez: la copia nueva puede venir entera.
    if (entry.file?.of) return false
    const who = await friends.authenticate(fromToken, meta)
    const pubkey = who?.own?.pub || who?.contact?.publickey
    if (!pubkey) return false
    // La copia de algo que escribí en otro aparato mío no se acusa: allí «entregado» lo dice el destinatario.
    if (entry.dir === 'out') return true
    try { await sendToContact(pubkey, { type: 'DM_ACK', id }, { quiet: true }) }
    catch (e) { console.warn('[messenger] ack failed:', asError(e).code || '', asError(e).message) }
    return true
  }

  /** Their version (§14): noted, not blocking — talking to a version that does not understand looks like silence. */
  friendHooks.onProfile = (pubkey, payload) => {
    const mismatch = checkPeer(payload?.v)
    if (mismatch) peerCompat.value = { ...peerCompat.value, [pubkey]: mismatch }
    else if (peerCompat.value[pubkey]) {
      const { [pubkey]: _removed, ...rest } = peerCompat.value
      peerCompat.value = rest
    }
  }
  /**
   * @param {string} pubkey
   * @param {import('@dotrino/profile/friends').FriendPayload} payload
   */
  const noteProfile = (pubkey, payload) => friends.noteProfile(pubkey, payload)

  /** A contact kept by a device key moves to its account when that device brings its card; its thread goes with it. */
  /**
   * @param {Who} who
   * @param {import('@dotrino/profile/friends').FriendPayload} payload
   * @returns {Promise<Peer | null>}
   */
  const upgradeToAccount = (who, payload) => friends.upgradeToAccount(who, payload)
  friendHooks.onMoved = (from, to) => moveThread(from, to)

  /**
   * Lleva los mensajes de un hilo a otra clave (el del aparato al de la cuenta).
   * @param {string} from
   * @param {string} to
   */
  const moveThread = async (from, to) => {
    const arr = threads.value[from] || []
    if (!arr.length) return
    threads.value = mergeThreads(threads.value, { [to]: arr })
    const { [from]: _old, ...rest } = threads.value
    threads.value = rest
    if (activePubkey.value === from) setActive(to)
    saveLocalCache(threads.value)
    const store = await getStore()
    if (!store) return
    for (const e of arr) await store.appendMessage(to, e)
    const fs = await store.listThread(fileKey(from)).catch(() => [])
    for (const e of fs || []) await store.appendMessage(fileKey(to), e)
    filesLoaded.delete(to)
  }

  // Lo que el messenger hace cuando @dotrino/profile/friends dice algo: ya sois amigos (sale lo que
  // esperaba) y llegó una solicitud (aviso en pantalla, según las preferencias).
  friendHooks.onFriend = () => { flushOutbox() }
  friendHooks.isVouched = isVouched
  friendHooks.onRequest = (r) => notify('hello', {
    id: 'request-' + r.pubkey,
    fromPubkey: r.pubkey,
    fromNickname: r.nickname || r.pubkey.slice(0, 8),
    text: '',
    ts: Date.now(),
    request: true
  }, r.vouched)

  /**
   * @param {string|null} fromToken
   * @param {Who & { contact: Peer }} who
   * @param {import('../types').HelloPayload} payload
   */
  const handleHello = async (fromToken, who, payload) => {
    // Lo que llega va sin validar (types.d.ts): friends mira cada campo antes de usarlo.
    const fp = /** @type {import('@dotrino/profile/friends').FriendPayload} */ (payload)
    await noteProfile(who.contact.publickey, fp)
    // Con `who.contact` puesto, friends devuelve ese contacto o el de su cuenta: null sería un fallo suyo.
    const contact = await upgradeToAccount(who, fp)
    if (!contact) throw new Error('friends.upgradeToAccount returned no contact for a known contact')
    /** @type {{ lastToken: string|null, nickname?: string }} */
    const patch = { lastToken: fromToken }
    if (!contact.nickname && payload.nickname) patch.nickname = sanitizeNickname(payload.nickname)
    await contacts.updateContact(contact.publickey, patch)
    // Sin token (llegó por la cola) no hay conexión que apuntar; markOnline tampoco lo haría.
    if (fromToken) contacts.markOnline(contact.publickey, fromToken)
    flushOutbox()
    greetBack(fromToken, contact.publickey)
  }

  /**
   * @param {string|null} fromToken
   * @param {Peer} contact
   * @param {import('../types').DmPayload} payload
   * @param {IncomingMeta} [meta]
   */
  const handleDM = async (fromToken, contact, payload, meta = {}) => {
    if (typeof payload.text !== 'string') return
    const cleanText = sanitizeMessage(payload.text)
    // Un archivo que no pasa la validación se descarta entero: el texto solo sería un pie
    // sin lo que acompaña.
    const file = payload.file === undefined ? null : validIncomingFile(payload.file)
    if (payload.file !== undefined && !file) {
      console.warn('[messenger] an incoming file was not valid: dropped')
      return
    }
    const mid = typeof payload.mid === 'string' ? payload.mid : crypto.randomUUID()
    const ts = Number(payload.ts) || Date.now()
    const pubkey = contact.publickey
    const re = typeof payload.re === 'string' && payload.re && payload.re.length <= 64 ? payload.re : null
    // De dónde viene (una consola de mi PC, `ctx.title`): se enseña encima de la burbuja.
    const from = typeof payload.ctx?.title === 'string' ? payload.ctx.title.replace(/[\u0000-\u001f\u007f]/g, '').trim().slice(0, 80) : ''
    // Nace leído si su conversación está abierta y la ventana a la vista: si no,
    // el contador subiría con el mensaje delante de los ojos del usuario.
    const read = activePubkey.value === pubkey &&
      (typeof document === 'undefined' || document.visibilityState === 'visible')
    // El mismo mensaje puede llegar dos veces (cola offline + en vivo): una vez basta.
    if (!(threads.value[pubkey] || []).some(e => e.id === mid)) {
      if (file) await saveFile(pubkey, mid, file)
      append(pubkey, { id: mid, dir: 'in', rx: Date.now(), text: cleanText, ts, queued: !!meta.queued, queuedAt: meta.queuedAt || null, ...(file ? { file: fileMeta(file) } : {}), ...(re ? { re } : {}), ...(from ? { from } : {}), ...(contact.chat ? { chat: contact.nickname } : {}), ...(read ? { _read: true } : {}) })
      if (file) landed(pubkey)
      notify('message', {
        id: mid,
        fromPubkey: pubkey,
        fromNickname: contact.nickname || pubkey.slice(0, 8),
        text: cleanText,
        file: file ? file.name : null,
        ts
      })
    } else if (file) { await wholeFileLate(pubkey, mid, file); landed(pubkey) }
    if (fromToken) contacts.markOnline(pubkey, fromToken)
    try { await sendToContact(pubkey, { type: 'DM_ACK', id: mid }, { quiet: true }) }
    catch (e) { console.warn('[messenger] ack failed:', asError(e).code || '', asError(e).message) }
  }

  /**
   * Lo que mandé desde otro aparato mío a un amigo (`copyToOwn`): entra en su chat como mío y
   * ya entregado. Solo si es un amigo de mi libro; lo repetido (cola + en vivo, o lo que trajo
   * la bóveda) entra una vez.
   * @param {import('../types').DmCopyPayload} payload
   */
  const handleCopy = async (payload) => {
    const to = typeof payload.to === 'string' ? payload.to : ''
    // A una persona que escribe por un aparato mío: su hilo, si ese aparato es de mi acta.
    const chat = payload.chat === undefined ? null : readChat(payload.chat)
    if (payload.chat !== undefined && !chat) return
    const contact = chat
      ? (ownOf(to) ? { publickey: chatKey(to, chat.id) } : null)
      : (to ? contacts.findByPubkey(to) : null)
    const re = typeof payload.re === 'string' && payload.re && payload.re.length <= 64 ? payload.re : null
    if (!contact || typeof payload.text !== 'string' || typeof payload.mid !== 'string') return
    const file = payload.file === undefined ? null : validIncomingFile(payload.file)
    if (payload.file !== undefined && !file) {
      console.warn('[messenger] a copied file was not valid: dropped')
      return
    }
    const pubkey = contact.publickey
    if ((threads.value[pubkey] || []).some(e => e.id === payload.mid)) { if (file) { await wholeFileLate(pubkey, payload.mid, file); landed(pubkey) }; return }
    if (file) await saveFile(pubkey, payload.mid, file)
    append(pubkey, { id: payload.mid, dir: 'out', rx: Date.now(), text: sanitizeMessage(payload.text), ts: Number(payload.ts) || Date.now(), ...(file ? { file: fileMeta(file) } : {}), ...(re ? { re } : {}), ...(chat ? { chat: chat.title } : {}) })
    if (file) landed(pubkey)
  }

  /** @param {import('../types').DmAckPayload} payload */
  const handleAck = async (payload) => {
    if (typeof payload.id !== 'string') return
    for (const [pk, arr] of Object.entries(threads.value)) {
      const e = arr.find(x => x.id === payload.id)
      if (e) { await updateEntry(pk, payload.id, { pending: false }); return }
    }
  }

  // ---- Ratings -----------------------------------------------------------
  //
  // Preguntan «¿qué sabes de FULANO?» y contestan con calificaciones: lo más delicado
  // que manda el messenger después del propio texto. Van sellados como todo lo demás.

  /** @param {string} subjectPubkey */
  const askRatingsAbout = async (subjectPubkey) => {
    const queryId = crypto.randomUUID()
    for (const c of contacts.contacts) {
      if (c.publickey === subjectPubkey) continue
      if (!contacts.tokenFor(c.publickey)) continue
      await sendToContact(c.publickey, { type: 'RATING_QUERY', queryId, subject: subjectPubkey })
        .catch(e => console.warn('askRatingsAbout:', asError(e).message || e))
    }
  }

  /**
   * @param {Peer} contact
   * @param {import('../types').RatingQueryPayload} payload
   */
  const handleRatingQuery = async (contact, payload) => {
    if (typeof payload.subject !== 'string' || typeof payload.queryId !== 'string') return
    const id = await getIdentity()
    if (!id) return
    try {
      await id.recordQuery(contact.publickey, payload.subject)
      const { mine, endorsements } = await id.getRatingsForSubject(payload.subject)
      await sendToContact(contact.publickey, {
        type: 'RATING_REPLY', queryId: payload.queryId, subject: payload.subject, mine, endorsements
      })
    } catch (e) { console.warn('handleRatingQuery:', e) }
  }

  /** @param {import('../types').RatingReplyPayload} data */
  const handleRatingReply = async (data) => {
    if (typeof data.subject !== 'string') return
    const id = await getIdentity()
    if (!id) return
    try {
      if (data.mine) await id.mergeEndorsements(data.subject, [data.mine])
      if (Array.isArray(data.endorsements) && data.endorsements.length) {
        await id.mergeEndorsements(data.subject, data.endorsements)
      }
      contacts.refreshPeers()
    } catch (e) { console.warn('handleRatingReply:', e) }
  }

  // Carga asíncrona — el UI verá hilos aparecer cuando el store responda.
  // Además, nos suscribimos a `onSync`: el store puede arrancar bloqueado
  // (sin passphrase) y los hilos cifrados solo aparecen tras unlock + sync.
  // Sin esto, al refrescar la página los mensajes no se ven porque `load`
  // corre antes de que el vault esté desbloqueado.
  // Una recarga a la vez: la sincronización avisa tanda a tanda (@dotrino/store ≥ 0.15), y cada
  // aviso que llega mientras otra corre deja UNA más para después, no una por aviso.
  /** @type {Promise<void> | null} */
  let loading = null
  let again = false
  const reload = () => {
    if (loading) { again = true; return loading }
    loading = load().catch(e => console.warn('threads.load failed:', e)).finally(() => {
      loading = null
      if (again) { again = false; reload() }
    })
    return loading
  }

  /** Chats cuya bóveda ya no tiene nada más viejo. */
  const olderDone = new Set()
  /**
   * LOS MENSAJES ANTERIORES, A PEDIDO (scroll arriba): la sincronización solo baja los 200 más
   * nuevos de cada chat. Baja otra tanda de la bóveda, y los trozos de sus archivos. Devuelve si
   * quedan más. Sin bóveda no hay nada más que bajar.
   * @param {string} pubkey
   * @returns {Promise<boolean>}
   */
  const loadOlder = async (pubkey) => {
    if (!pubkey || olderDone.has(pubkey)) return false
    const store = await getStore()
    if (!store || store.vault.state === 'off') return false
    const r = await store.vaultLoadOlder(pubkey, 200)
    store.vaultLoadOlder(fileKey(pubkey), 60)
      .then((f) => { if (f.loaded) { filesLoaded.delete(pubkey); return loadFiles(pubkey) } })
      .catch((e) => console.warn('[messenger] older files could not be loaded:', asError(e).code || '', asError(e).message))
    if (r.loaded) {
      const list = /** @type {ThreadEntry[]} */ (await store.listThread(pubkey))
      threads.value = mergeThreads(threads.value, { [pubkey]: list })
      saveLocalCache(threads.value)
    }
    if (!r.more) olderDone.add(pubkey)
    return r.more
  }
  /** @param {string} pubkey */
  const hasOlder = (pubkey) => !olderDone.has(pubkey)
  reload()
  ;(async () => {
    const store = await getStore()
    if (!store?.onSync) return
    // El evento es { kind, status } (@dotrino/store SyncEvent). Antes se leía un `type`
    // que no existe, así que esto nunca recargaba.
    store.onSync((ev) => {
      const s = ev?.status
      if (s === 'unlocked' || s === 'synced' || s === 'connected') {
        reload()
      }
    })
  })()

  // Con el respaldo por partes (@dotrino/store ≥ 0.11) las lecturas son LOCALES: lo que
  // se escribió en otro aparato ya no aparece solo al leer, llega por este evento. Sin
  // esto, un mensaje mandado desde el móvil no se vería aquí hasta recargar la página.
  onVaultChanged((changed) => {
    reload()
    // Trozos de archivo que llegaron: el chat abierto los vuelve a leer.
    for (const k of changed) {
      if (!k.startsWith(FILE_PREFIX)) continue
      const pk = k.slice(FILE_PREFIX.length)
      filesLoaded.delete(pk)
      if (pk === activePubkey.value) loadFiles(pk).catch(() => {})
    }
  })

  // ---- Requests inbox: @dotrino/profile/friends -----------------------------------

  /** Accept a request: now we are contacts on both sides. No message enters any chat. */
  /** @param {string} pubkey */
  const acceptRequest = async (pubkey) => {
    await friends.accept(pubkey)
    await contacts.refresh()
  }

  /** Dismiss an incoming request, or cancel one I sent. The other side is not told. */
  /**
   * @param {string} pubkey
   * @param {'in'|'out'} [dir]
   */
  const dismissRequest = (pubkey, dir = 'in') => friends.dismiss(pubkey, dir)

  // Y lo que se ve al abrir la app queda leído, como al entrar en la conversación.
  if (activePubkey.value) markThreadRead(activePubkey.value).catch(() => {})

  // AL VOLVER A LA APP con una conversación abierta (dueño, 2026-12-18: «¿qué pasa con el
  // indicador de mensajes nuevos?»). Lo que llegó con la ventana escondida entraba sin leer y se
  // quedaba así: el contador seguía subido con el chat delante y la barra «Nuevos» no aparecía.
  // Ahora la barra se pone delante de lo que llegó mientras no mirabas, y queda leído.
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', () => {
      const pk = activePubkey.value
      if (document.visibilityState !== 'visible' || !pk) return
      askMissingFiles(pk).catch((e) => console.warn('[messenger] asking for missing files:', asError(e).message))
      const first = firstUnreadOf(threads.value[pk])
      if (!first) return
      firstUnreadId.value = first
      markThreadRead(pk).catch(() => {})
    })
  }

  return {
    threads, unreadTotal, activePubkey, activeThread, firstUnreadId, activeContact, outbox, lastIncomingDM, peerCompat,
    ownDevices, ownThreads, chatThreads, ownOf, refreshOwnDevices,
    files, readingFiles, askingFiles, askMissingFiles, loadFiles, loadOlder, hasOlder, routeOf, forgetToken,
    setActive, sendDM, sendFile, flushOutbox, markThreadRead,
    handleIncoming, incoming, lastActivity, handleIncomingProgress, alreadyHave, sendHelloTo, sendContactRequest,
    askRatingsAbout, load,
    requests, acceptRequest, dismissRequest
  }
})
