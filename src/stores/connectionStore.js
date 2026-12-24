import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { getWebSocketProxyClient, identitySealing, memoryCdnStore } from '@dotrino/proxy-client'
import { getIdentity } from '../services/identity'
import { key as accountKey } from '../services/account'
import { sanitizeNickname } from '../utils/sanitize'
import { getFriends, nickname as friendsNickname } from '../services/friends'

export const useConnectionStore = defineStore('connection', () => {
  // Esta app es `messenger`: en el teléfono la llave es de todas las apps de Dotrino, y el
  // proxio necesita saber a cuál despertar y a cuál darle su cola (websocket-proxy ≥ 1.4.0).
  const wsProxyClient = getWebSocketProxyClient({ app: 'messenger' })
  // El CDN de la cuenta en esta pestaña: en memoria y con tope (32 MB), porque vive en el navegador.
  const cdnStore = memoryCdnStore({ maxBytes: 32 * 1024 * 1024 })

  /** @type {import('vue').Ref<string|null>} */
  const token = ref(null)
  const isConnected = ref(false)
  /** @type {import('vue').Ref<string|null>} */
  const connectionError = ref(null)
  // Proxios conocidos del ecosistema (federados entre sí). El usuario elige su
  // "home"; la federación entrega los mensajes aunque el contacto esté en otro.
  // La lista se DESCUBRE del directorio de nodos (https://dotrino.com/nodes.json)
  // con cache + fallback hardcodeado. Base para round-robin/health-check a futuro.
  const DEFAULT_PROXIES = ['wss://proxy.dotrino.com', 'wss://proxy2.dotrino.com']
  const DIRECTORY_URL = 'https://dotrino.com/nodes.json'
  const loadCachedProxies = () => {
    try { const c = JSON.parse(localStorage.getItem('messenger_proxies') || 'null'); return Array.isArray(c) && c.length ? c : DEFAULT_PROXIES }
    catch { return DEFAULT_PROXIES }
  }
  const KNOWN_PROXIES = ref(loadCachedProxies())
  const DEFAULT_PROXY = import.meta.env.VITE_WS_URL || KNOWN_PROXIES.value[0]
  const wsUrl = ref(localStorage.getItem('messenger_proxy_url') || DEFAULT_PROXY)

  // Descubrimiento: baja el directorio y mergea los proxios (∪ con los defaults).
  const loadNodeDirectory = async () => {
    try {
      const ctrl = new AbortController(); const t = setTimeout(() => ctrl.abort(), 4000)
      const r = await fetch(DIRECTORY_URL, { cache: 'no-cache', signal: ctrl.signal }).finally(() => clearTimeout(t))
      if (!r.ok) return
      const dir = await r.json()
      const urls = /** @type {unknown[]} */ (dir.proxies || []).map(p => p && /** @type {{ url?: unknown }} */ (p).url).filter(/** @returns {u is string} */ (u) => typeof u === 'string' && /^wss?:\/\//.test(u))
      if (!urls.length) return
      const merged = Array.from(new Set([...urls, ...DEFAULT_PROXIES]))
      KNOWN_PROXIES.value = merged
      localStorage.setItem('messenger_proxies', JSON.stringify(merged))
    } catch (_) { /* sin red / CORS → queda el cache/fallback */ }
  }
  // El apodo es DE LA CUENTA, no del navegador: va namespaceado por el perfil activo
  // (ver services/account.js). Guardarlo suelto era lo que hacía que, al cambiar de
  // cuenta, la app siguiera enseñando el nombre de la anterior.
  const NICK_KEY = accountKey('messenger_nickname')
  const nickname = ref(sanitizeNickname(localStorage.getItem(NICK_KEY) || ''))
  // El apodo que @dotrino/profile/friends manda en las solicitudes es este mismo.
  friendsNickname.value = nickname.value
  const nicknameSet = computed(() => nickname.value.trim().length > 0)

  // Self-presence channel name is derived from my own pubkey, so contacts can
  // resolve {pubkey -> token} by listing the channel `presence_<pubkey-hash>`.
  /** @type {import('vue').Ref<string|null>} */
  const presenceChannel = ref(null)

  let handlersSetup = false

  /**
   * @param {string} name
   * @param {{ writeToVault?: boolean }} [opts] `writeToVault: false` no lo guarda en la bóveda
   */
  const setNickname = (name, opts = {}) => {
    nickname.value = sanitizeNickname((name || '').trim())
    friendsNickname.value = nickname.value
    localStorage.setItem(NICK_KEY, nickname.value)
    // También guardarlo en la vault, así viaja con `id.exportIdentity()`. Si el
    // caller pasa `{ writeToVault: false }` saltamos esto para no contaminarla.
    if (nickname.value && opts.writeToVault !== false) {
      getIdentity().then(id => id?.setMyNickname?.(nickname.value)).catch(() => {})
    }
  }

  /** @type {import('vue').Ref<string|null>} */
  const myPublickey = ref(null)
  // Sube cada vez que el camino hacia alguien puede haber cambiado (canal directo abierto o
  // cerrado, un aparato que se fue). La conversación lo mira para volver a preguntar.
  const routeTick = ref(0)
  // ¿Tiene el perfil buzón? Con buzón, lo grande sale aunque no haya canal directo (el pilar lo
  // sube sellado al bucket del perfil), así que la conversación no enseña tope.
  const profileMailbox = ref(false)
  const queuedDelivered = ref(0)

  // QUÉ SE ESTÁ HACIENDO MIENTRAS SE PONE AL DÍA (dueño, 2026-12-08: «abro la notificación y no
  // hay nada […] que haya un mensaje que diga que está reconectando, buscando mensajes»).
  // - sin conexión: «Conectando…» la primera vez, «Reconectando…» después;
  // - conectado: «Buscando mensajes…» hasta que el proxio contesta `identified`, que manda DESPUÉS
  //   de entregar la cola offline (dotrino-proxy, handleIdentifyMessage), y QUIET_MS más sin que
  //   llegue nada: lo que llegó en la cola todavía se está abriendo en la bóveda;
  // - si conectar o identificarse falla, se dice (`failed`) y se ofrece reintentar.
  // Si empieza a llegar un archivo, manda el «Recibiendo un archivo… N %» del chat.
  const QUIET_MS = 2000
  const everOnline = ref(false)
  const fetching = ref(false)
  const connectFailed = ref(false)
  let awaitingIdentify = false
  /** @type {ReturnType<typeof setTimeout> | undefined} */
  let quietTimer
  const settleSoon = () => {
    clearTimeout(quietTimer)
    quietTimer = setTimeout(() => { fetching.value = false }, QUIET_MS)
  }
  const stopFetching = () => { clearTimeout(quietTimer); fetching.value = false; awaitingIdentify = false }
  /** @type {import('vue').ComputedRef<'failed'|'connecting'|'reconnecting'|'fetching'|null>} */
  const syncState = computed(() => {
    if (connectFailed.value) return 'failed'
    if (!isConnected.value) return everOnline.value ? 'reconnecting' : 'connecting'
    return fetching.value ? 'fetching' : null
  })

  const connect = async () => {
    try {
      connectionError.value = null
      connectFailed.value = false
      await ready  // directorio + auto-selección del mejor nodo (si no hay home fijo)
      // TODO VA SELLADO (CONVENCIONES §4.1): el proxio no cifra lo que enruta. La llave
      // privada de cifrado vive en la bóveda, así que sellar y abrir se le delegan a ella
      // (`identitySealing`). Sin identidad no hay con qué sellar, y NO se habla en claro:
      // se para y se dice.
      // La bóveda es un iframe y a veces tarda en contestar al arrancar (5 s de tope por
      // intento): se insiste unas veces antes de decir que no está.
      let id = null
      for (let i = 0; i < 4 && !id; i++) id = await getIdentity()
      if (!id) throw Object.assign(new Error('identity vault unreachable: nothing can be sealed'), { code: 'no-identity' })
      wsProxyClient.updateConfig({
        url: wsUrl.value,
        requireSealed: true,
        myEncPub: await id.getEncryptionPubkey(),
        sealing: identitySealing(id, { app: 'messenger' }),
        // EL CDN DE LA CUENTA (proxy-client docs/cdn-de-la-cuenta.md): al identificarse, el pilar
        // pregunta a mis otros aparatos (la terminal, la bóveda) qué guardan para mí y baja lo
        // que no me llegó. Los aparatos son los del acta, como en «Tus aparatos».
        accountMembers: () => getFriends().ownDevices(),
        // Y este messenger GUARDA, mientras está abierto, lo que recibe también para mis otros
        // aparatos (y lo que les manda): dos messenger abiertos son CDN el uno del otro.
        cdnStore,
        // Lo que ya está aquí no se baja otra vez cuando quien lo mandó lo reenvía.
        hasMessage: (id, from, meta) => import('./threadsStore.js').then(m => m.useThreadsStore().alreadyHave(id, from, meta))
      })
      if (!handlersSetup) { setupHandlers(); handlersSetup = true }
      const assigned = await wsProxyClient.connect()
      if (assigned && !token.value) token.value = assigned
      isConnected.value = true
      // La cita es lo que se le enseña a otra persona; se pide al conectar y se
      // renueva sola antes de caducar.
      refreshPairingCode().catch(() => {})
      // Identificarse con la pubkey del vault para activar la cola offline.
      identifyWithVault().catch(e => console.warn('identify failed:', e))
    } catch (e) {
      connectionError.value = e instanceof Error ? e.message : String(e)
      isConnected.value = false
      connectFailed.value = true
      console.error('Connection error:', e)
    }
  }

  const identifyWithVault = async () => {
    const id = await getIdentity()
    if (!id || !token.value) return
    // El vault entrega la pubkey en `me` durante el `ready` postMessage; no
    // hay un método getPublicKey() en la API.
    const publickey = id.me?.publickey
    if (!publickey) {
      console.warn('[cc-conn] vault me.publickey missing - skipping identify')
      return
    }
    // Fijar myPublickey ANTES de identify: el proxy drena la cola offline
    // (frames `message`) ANTES de responder `identified`, así que esos mensajes
    // llegan a handleDM mientras identify() aún no resolvió. Si myPublickey
    // siguiera en null, decrypt() usaría la wrap key equivocada y los mensajes
    // offline se descartarían silenciosamente ("decrypt failed").
    myPublickey.value = publickey
    // "Una identidad": si estás emparejado con tu vault, presenta el cert → el proxy
    // también te entrega los mensajes dirigidos a tu maestra M (todos tus dispositivos =
    // una sola identidad). Sin pairing, cert=null e identify se comporta igual que hoy.
    let cert = null
    // El acta solo va si trae su credencial de ruta (`route`, sin nombres): con ella el pilar manda
    // la ruta en vez del papel. Un acta sin ruta viajaría ENTERA y legible, así que no se pasa.
    let acta = null
    try {
      const paper = await id.getVaultCert?.()
      cert = paper?.cert || null
      acta = paper?.acta?.route ? paper.acta : null
    } catch (_) {}
    // El sobre lo arma el pilar (`identifyAs`), que le pone el destinatario.
    // EL TRANSPORTE DEL PERFIL (docs/transporte-del-perfil.md de proxy-client): el TURN y el buzón
    // salen del cajón `transport` de la bóveda, por el iframe. Sin permiso o sin configurar, el
    // pilar lo dice con su código y lo grande solo va por canal directo.
    wsProxyClient.setTransport(id.transport)
    id.vaultTransport('status').then((s) => { profileMailbox.value = !!s?.mailbox }).catch(() => { profileMailbox.value = false })
    clearTimeout(quietTimer)
    fetching.value = true
    awaitingIdentify = true
    let result
    try {
      result = await wsProxyClient.identifyAs({ publickey, sign: (d) => id.signData(d), cert, acta })
    } catch (e) {
      stopFetching()
      connectFailed.value = true
      throw e
    }
    awaitingIdentify = false
    everOnline.value = true
    connectFailed.value = false
    settleSoon()
    queuedDelivered.value = result?.queued_delivered || 0
    // Si el usuario activó notificaciones, re-registrar la push subscription
    // (los endpoints pueden rotar). Silencioso si no optó o falta permiso.
    import('../services/notifications.js')
      .then(m => m.ensurePushSubscribed())
      .catch(() => {})
    return result
  }

  const disconnect = () => {
    wsProxyClient.disconnect()
    isConnected.value = false
    token.value = null
  }

  // Cambiar de proxio (home): reconecta y re-identifica. Como los proxios están
  // federados, seguís alcanzando a contactos en otros nodos. `persist`: guardar
  // como tu home (selección manual) o solo temporal (failover automático).
  /**
   * @param {string} url
   * @param {{ persist?: boolean }} [opts]
   */
  const setProxyUrl = async (url, { persist = true } = {}) => {
    const u = (url || '').trim()
    if (!/^wss?:\/\//.test(u) || u === wsUrl.value) return
    wsUrl.value = u
    if (persist) localStorage.setItem('messenger_proxy_url', u)
    disconnect()
    await connect()
  }

  // Health-check de un proxio (HTTP /health del mismo host).
  /**
   * @param {string} wssUrl
   * @returns {Promise<boolean>}
   */
  const healthCheck = async (wssUrl) => {
    try {
      const httpUrl = wssUrl.replace(/^ws/, 'http').replace(/\/+$/, '') + '/health'
      const ctrl = new AbortController(); const t = setTimeout(() => ctrl.abort(), 4000)
      const r = await fetch(httpUrl, { signal: ctrl.signal, cache: 'no-store' }).finally(() => clearTimeout(t))
      return r.ok
    } catch (_) { return false }
  }

  // --- Reputación LOCAL de nodos (automática, SIN prompts al usuario) ---
  // El cliente recuerda por nodo su latencia y los fallos recientes (failover
  // desde él). La selección/failover prefiere los confiables y evita los que
  // fallaron recién (con decaimiento). Todo derivado del comportamiento medido;
  // el usuario no califica nada. (Evolución: compartir atestaciones firmadas vía
  // el registro de reputación, ponderadas por web-of-trust.)
  const NODE_STATS_KEY = 'messenger_node_stats'
  const FAIL_WINDOW_MS = 30 * 60 * 1000
  /** @type {Record<string, { failCount?: number, lastFailTs?: number, latencyMs?: number }>} */
  let nodeStats = (() => { try { return JSON.parse(localStorage.getItem(NODE_STATS_KEY) || '{}') } catch { return {} } })()
  const saveStats = () => { try { localStorage.setItem(NODE_STATS_KEY, JSON.stringify(nodeStats)) } catch (_) {} }
  /** @param {string} url */
  const recordFail = (url) => { const s = nodeStats[url] || {}; s.failCount = (s.failCount || 0) + 1; s.lastFailTs = Date.now(); nodeStats[url] = s; saveStats() }
  /** @param {string} url */
  const recordOk = (url) => { const s = nodeStats[url]; if (s && s.failCount) { s.failCount = 0; delete s.lastFailTs; saveStats() } }
  /**
   * @param {string} url
   * @returns {number} ms-equivalente
   */
  const penalty = (url) => {
    const s = nodeStats[url]
    if (!s || !s.lastFailTs) return 0
    const age = Date.now() - s.lastFailTs
    if (age >= FAIL_WINDOW_MS) return 0
    return (5000 + (s.failCount || 1) * 5000) * (1 - age / FAIL_WINDOW_MS) // ms-equivalente, decae
  }

  // Pinguea una lista y devuelve los SANOS ordenados por score (latencia +
  // penalización por fallo reciente). Registra la latencia medida.
  /**
   * @param {string[]} urls
   * @returns {Promise<string[]>}
   */
  const rankHealthy = async (urls) => {
    const res = await Promise.all(urls.map(async (url) => {
      const start = (performance?.now?.() ?? Date.now())
      const ok = await healthCheck(url)
      const ms = (performance?.now?.() ?? Date.now()) - start
      if (ok) { const s = nodeStats[url] || {}; s.latencyMs = Math.round(ms); nodeStats[url] = s }
      return { url, ok, ms }
    }))
    saveStats()
    return res.filter(r => r.ok).sort((a, b) => (a.ms + penalty(a.url)) - (b.ms + penalty(b.url))).map(r => r.url)
  }

  // Auto-failover: el proxio actual nos falló → lo penalizamos y saltamos al
  // mejor nodo sano (reputación local + latencia), temporal.
  let failingOver = false
  const attemptFailover = async () => {
    if (failingOver) return
    failingOver = true
    try {
      recordFail(wsUrl.value)
      const ranked = await rankHealthy(KNOWN_PROXIES.value.filter(u => u !== wsUrl.value))
      if (ranked.length) { console.warn('[cc-conn] failover →', ranked[0]); await setProxyUrl(ranked[0], { persist: false }); return }
      console.warn('[cc-conn] no healthy alternative proxy; retrying in 10s')
      setTimeout(() => { if (!isConnected.value) connect().catch(() => {}) }, 10000)
    } finally { failingOver = false }
  }

  // Elige el mejor proxio (reputación local + latencia). null si ninguno sano.
  const pickBestProxy = async () => { const ranked = await rankHealthy(KNOWN_PROXIES.value); return ranked[0] || null }

  // Init coordinado: baja el directorio y, si NO elegiste un home explícito,
  // auto-selecciona el nodo más rápido (temporal, se re-evalúa cada arranque).
  // `connect()` espera esto para usar el proxio elegido.
  const ready = (async () => {
    await loadNodeDirectory()
    if (!localStorage.getItem('messenger_proxy_url')) {
      const best = await pickBestProxy()
      if (best) { wsUrl.value = best; console.log('[cc-conn] auto-selected:', best) }
    }
  })()

  // Lo único que sale de aquí va SELLADO. Por token (lo único que sube a WebRTC) o por
  // pubkey (cola offline de 24 h). La llave del otro la averigua y verifica el pilar si
  // no se la damos.
  /**
   * @param {string} token
   * @param {unknown} payload
   * @param {Parameters<typeof wsProxyClient.sendSealedTo>[2]} [opts]
   */
  const sendSealedTo = (token, payload, opts = {}) => wsProxyClient.sendSealedTo(token, payload, opts)
  /**
   * @param {string} pubkey
   * @param {unknown} payload
   * @param {{ peerEncPub?: string, quiet?: boolean }} [opts]
   */
  const sendSealed = (pubkey, payload, { peerEncPub, quiet } = {}) =>
    wsProxyClient.sendSealed([pubkey], payload, { app: 'messenger', ...(peerEncPub ? { peerEncPub } : {}), ...(quiet ? { quiet: true } : {}) })
  /**
   * La llave de cifrado de una identidad, VERIFICADA contra su firma. Lanza con `code`.
   * @param {string} pubkey
   */
  const encPubOf = (pubkey) => wsProxyClient.encPubOf(pubkey)
  /**
   * De quién es este token, según su saludo del transporte (no autentica).
   * @param {string} token
   */
  const pubkeyOfToken = (token) => wsProxyClient.pubkeyOfToken(token)

  // ── El código corto que se comparte ("pásame tu pin") ──────────────────
  //
  // El identificador de la conexión es una INSTANCIA larga que no se puede dictar ni teclear.
  // Lo que se comparte es una CITA de 6 caracteres que caduca en minutos: la pide, la renueva y
  // la canjea @dotrino/profile/friends. Aquí queda su espejo reactivo para la barra.
  const friends = getFriends()
  const pairingCode = ref(friends.code)
  friends.onChange(() => { pairingCode.value = friends.code })
  const refreshPairingCode = () => friends.refreshCode()

  /**
   * Canjea la cita de otra persona.
   * @returns {Promise<{ok:boolean, instance?:string, publickey?:string, reason?:'offline'|'invalid'|'own'}>}
   */
  /** @param {string} code */
  const redeemPairingCode = (code) => friends.redeemCode(code)

  /**
   * De quién es este token (lo pregunta el pilar con el saludo del transporte).
   * @param {string} token
   * @param {number} [ms]
   */
  const whoIs = (token, ms = 10000) => wsProxyClient.whoIs(token, ms)

  /** @param {string|null} name */
  const setPresenceChannel = (name) => { presenceChannel.value = name }

  const setupHandlers = () => {
    wsProxyClient.on('token', (t) => { token.value = t })
    wsProxyClient.on('connect', () => {
      isConnected.value = true
      connectionError.value = null
      connectFailed.value = false
      recordOk(wsUrl.value)  // el nodo respondió → limpiar su penalización
      // Al (RE)conectar: (1) re-identificarse —activa la cola offline propia y la
      // reachability por pubkey; sin esto, tras un blip de WS dejabas de recibir—;
      // (2) reenviar el outbox: DMs que fallaron con el WS caído. Para un destinatario
      // offline, flushOutbox sale por pubkey → cola offline del proxy. Sin este flush,
      // un envío hecho con el WS caído quedaba atascado hasta que el peer mandara un
      // HELLO (requería ambos online a la vez), nunca llegaba a la cola offline.
      identifyWithVault().catch(e => console.warn('identify on (re)connect:', e))
      import('./threadsStore.js').then(m => m.useThreadsStore().flushOutbox()).catch(() => {})
    })
    wsProxyClient.on('disconnect', () => { isConnected.value = false; token.value = null; stopFetching() })
    wsProxyClient.on('error', (err) => {
      connectionError.value = err.error || err.message || 'Unknown error'
      console.error('WS error:', err)
    })
    wsProxyClient.on('message', (fromToken, payload, meta) => {
      if (fetching.value && !awaitingIdentify) settleSoon()
      import('./threadsStore.js').then(m => m.useThreadsStore().handleIncoming(fromToken, payload, meta || {})).catch(() => {})
    })
    wsProxyClient.on('incoming', (fromToken, progress, meta) => {
      if (fetching.value) stopFetching()
      import('./threadsStore.js').then(m => m.useThreadsStore().handleIncomingProgress(fromToken, progress, meta || {})).catch(() => {})
    })
    wsProxyClient.on('peer_disconnected', (peerToken) => {
      import('./contactsStore.js').then(m => m.useContactsStore().markOffline(peerToken)).catch(() => {})
      import('./threadsStore.js').then(m => m.useThreadsStore().forgetToken(peerToken)).catch(() => {})
      routeTick.value++
    })
    // El camino cambió (se abrió o se cerró el canal directo): la conversación lo enseña, y
    // lo que esperaba canal directo por ser grande puede salir ahora.
    wsProxyClient.on('webrtc_open', () => {
      routeTick.value++
      import('./threadsStore.js').then(m => m.useThreadsStore().flushOutbox()).catch(() => {})
    })
    wsProxyClient.on('webrtc_close', () => { routeTick.value++ })
    // El pilar mandó a un token que ya no existe (la otra punta reinició la app) y lo reenvió
    // por su pubkey: ese token se olvida, o los siguientes mensajes volverían a ir ahí.
    wsProxyClient.on('token_gone', (peerToken) => {
      import('./contactsStore.js').then(m => m.useContactsStore().markOffline(peerToken)).catch(() => {})
      import('./threadsStore.js').then(m => m.useThreadsStore().forgetToken(peerToken)).catch(() => {})
      routeTick.value++
    })
    // El client se rindió de reconectar al proxio actual → intentar otro nodo.
    wsProxyClient.on('reconnect_failed', () => { attemptFailover() })
  }

  // El botón del aviso de `failed`: sin conexión se vuelve a conectar; conectado pero sin
  // identificarse (la cola offline no baja sin eso), se vuelve a identificar.
  const retry = () => isConnected.value
    ? identifyWithVault().catch(e => console.warn('identify retry failed:', e))
    : connect()

  return {
    syncState, retry,
    token, pairingCode, refreshPairingCode, redeemPairingCode,
    isConnected, connectionError, wsUrl, nickname, nicknameSet, presenceChannel,
    myPublickey, queuedDelivered, routeTick, profileMailbox,
    connect, disconnect, sendSealedTo, sendSealed, encPubOf, pubkeyOfToken, whoIs, setNickname, setPresenceChannel, wsProxyClient,
    KNOWN_PROXIES, setProxyUrl,
    identifyWithVault
  }
})
