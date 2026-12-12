<script setup>
import { onMounted, ref, shallowRef, computed, watch, watchEffect } from 'vue'
import { useConnectionStore } from './stores/connectionStore'
import { useContactsStore } from './stores/contactsStore'
import { useThreadsStore } from './stores/threadsStore'
import NicknameModal from './components/NicknameModal.vue'
import ContactList from './components/ContactList.vue'
import RequestsInbox from './components/RequestsInbox.vue'
import Conversation from './components/Conversation.vue'
import AddContactModal from './components/AddContactModal.vue'
import RatingModal from './components/RatingModal.vue'
import { startAppTutorial } from './lib/tutorial'
import IncomingNotification from './components/IncomingNotification.vue'
import '@dotrino/notifications'
// Barra superior estándar del ecosistema (§5): marca + volver + acciones +
// perfil + moneda de support en UN componente. El messenger ya no re-arma el
// header a mano ni fija la versión de support/profile: viajan dentro del topbar.
import '@dotrino/topbar'
import { getNotifications, notifSoundEnabled } from './services/notifications'
import { getIdentity } from './services/identity'
import { getReputation } from './services/reputation'
import { isDisplayed, markDisplayed } from './services/displayedMessages'
import { waitingAccount, openWaitingAccount, waiting, refreshWaiting, noteMine } from './services/otherAccount'
import { changed as accountChanged, accountId, forgetAccount } from './services/account'
import { storeStatus, vaultSyncNow, getStore } from './services/store'
import { useBackLayer } from '@dotrino/nav/vue'
import { t, lang, setLang } from './i18n'
import { asError } from './utils/errors'

const booting = ref(true)

// Idioma (§9): la fuente de verdad es el toggle ES/EN del <dotrino-topbar>, que lo
// persiste en localStorage 'dotrino.lang'. Nosotros solo replicamos su elección en
// el copy de la app (i18n.js arranca con el mismo criterio) y se la pasamos a los
// componentes compartidos que aceptan `lang`.
/** @param {CustomEvent<{ lang?: string }>} e */
const onLangChange = (e) => setLang(e.detail?.lang)

// El antiguo HelpTip ad-hoc (un solo coach-mark sobre el token) fue reemplazado
// por el tutorial guiado compartido (@dotrino/tutorial); su
// mensaje del token vive ahora en el paso 'token' de src/lib/tutorial.js.

const connection = useConnectionStore()
const contacts = useContactsStore()
const threads = useThreadsStore()

// El botón del aviso del almacén: vuelve a intentarlo y, si tampoco se puede, lo dice.
const retryStore = async () => {
  try {
    await vaultSyncNow()
  } catch (e) {
    console.error('[messenger] the vault backup could not catch up:', asError(e).code || '', asError(e).message)
  }
}
const showAdd = ref(false)
// Enlace entrante `#add=CÓDIGO`: es el QR de otra persona, escaneado con la cámara
// del sistema en vez de con la de la app. Se lee ANTES de tocar el hash (el
// tutorial mira si la visita venía limpia) y se limpia la barra en cuanto se usa,
// para que recargar no vuelva a disparar el mismo emparejamiento con un código ya
// quemado. El código va en el #fragment, que nunca llega al servidor.
const readIncomingCode = () => {
  const m = (location.hash || '').match(/[#&]add=([^&]+)/i)
  return m ? decodeURIComponent(m[1]).toUpperCase().slice(0, 8) : ''
}
let incomingCode = readIncomingCode()
const pendingCode = ref('')
/**
 * Enlace entrante `#to=<llave>&nick=<apodo>`: escribirle a alguien de quien se tiene la
 * llave pero no un código. Lo pone el correo de feedback.dotrino.com para que la cuenta de
 * Dotrino conteste a quien pidió algo. La llave va en base64url y en el #fragment.
 */
const readIncomingPeer = () => {
  const h = location.hash || ''
  const m = h.match(/[#&]to=([^&]+)/i)
  if (!m) return null
  try {
    const b64 = m[1].replace(/-/g, '+').replace(/_/g, '/')
    const pubkey = new TextDecoder().decode(Uint8Array.from(atob(b64), (ch) => ch.charCodeAt(0)))
    JSON.parse(pubkey)
    const n = h.match(/[#&]nick=([^&]+)/i)
    // Su tarjeta de perfil, si el enlace la trae: la verifica el vault al usarla.
    const c = h.match(/[#&]card=([^&]+)/i)
    let card = null
    if (c) {
      try {
        card = JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(c[1].replace(/-/g, '+').replace(/_/g, '/')), (ch) => ch.charCodeAt(0))))
      } catch (e) { console.warn('[messenger] the #card= in the link is not readable:', asError(e).message) }
    }
    return { pubkey, nickname: n ? decodeURIComponent(n[1]).slice(0, 40) : '', card }
  } catch (e) {
    console.warn('[messenger] the #to= link does not carry a valid key:', asError(e).message)
    return null
  }
}
let incomingPeer = readIncomingPeer()
/** @type {import('vue').Ref<ReturnType<typeof readIncomingPeer>>} */
const pendingPeer = ref(null)
/**
 * Abre "añadir contacto" con el código del enlace ya escrito. Se llama en los dos
 * caminos por los que se llega a tener cuenta: la visita normal y la de quien
 * acaba de crearse el apodo — al recién llegado es a quien MÁS le duele perder el
 * código con el que venía.
 */
const useIncomingCode = () => {
  const peer = incomingPeer || readIncomingPeer()
  const code = peer ? '' : (incomingCode || readIncomingCode())
  if (!peer && !code) return
  incomingCode = ''
  incomingPeer = null
  pendingCode.value = code
  pendingPeer.value = peer
  showAdd.value = true
  try { history.replaceState(null, '', location.pathname + location.search) } catch (_) {}
}
// La app ya abierta también recibe enlaces: el manifiesto pide `focus-existing`, y
// en Android el enlace del QR cae en la ventana que ya está corriendo. Sin esto,
// ahí no pasaba nada — la dirección cambiaba y la app ni se enteraba.
if (typeof window !== 'undefined') {
  window.addEventListener('hashchange', () => {
    if (connection.nicknameSet) useIncomingCode()
  })
}
const showNotif = ref(false)
/** @type {import('vue').Ref<string|null>} */
const ratingFor = ref(null)

/* ----- Qué cuenta es esta -----
 * Cambiar de cuenta no es reactivo en el ecosistema (multi-perfil: la app recarga y
 * arranca con la nueva), así que lo único que hace falta aquí es DECIRLO. Antes no se
 * decía: la app aparecía con el nombre de la cuenta anterior, otro avatar, sin
 * contactos y sin chats, y no había forma de saber que estabas en otra cuenta.
 */
/** @type {import('vue').Ref<''|'switched'|'removed'|'unpaired'>} */
const accountNotice = ref(accountChanged() ? 'switched' : '')
const closeAccountNotice = () => { accountNotice.value = '' }

/**
 * El vault avisa de lo que le pasa a esta cuenta. Los dos que importan aquí:
 * `revoked`/`account-removed` (a este aparato lo echaron y su cuenta se borró, con
 * aviso FIRMADO) y `unpaired` (se soltó la bóveda a propósito). El primero deja
 * huérfano el espejo local; el segundo NO borra nada, solo se avisa.
 */
/** @param {import('@dotrino/identity').Identity} id */
const listenToVault = (id) => {
  try {
    id.onVault?.((ev) => {
      const phase = ev?.phase
      if (phase === 'account-removed' || phase === 'revoked') {
        const ida = ev?.removed || accountId()
        forgetAccount(ida)
        accountNotice.value = 'removed'
      } else if (phase === 'unpaired') {
        accountNotice.value = 'unpaired'
      }
    })
  } catch (_) { /* cliente viejo sin eventos de vault */ }
}

// Lo que se enseña acá es el CÓDIGO de emparejamiento (6 caracteres, un solo uso,
// caduca a los minutos y se renueva solo). NO la instancia: son 34 caracteres, es
// la dirección de ruteo del proxio y no hay forma de dictarla. Tocarlo abre «Añadir
// contacto» en la pestaña «Mi código», con el QR y el botón de copiar.
const addTab = ref('add')
const openMyCode = () => { addTab.value = 'mine'; showAdd.value = true }

// Panel de notificaciones = Web Component compartido <dotrino-notifications>.
/** @param {unknown} el la referencia del template (null al desmontar) */
const bindNotif = (el) => { if (el) /** @type {import('@dotrino/notifications').DotrinoNotifications} */ (el).controller = getNotifications() }

// Cantidad de solicitudes pendientes — para el badge de la campana.
const requestCount = computed(() => threads.requests.incoming.length)

// Pitido corto (WebAudio, sin assets) al notificar, si el usuario lo dejó on.
const playBeep = () => {
  if (!notifSoundEnabled()) return
  try {
    // webkitAudioContext: Safari viejo, que no lo trae con su nombre estándar.
    const Ctx = window.AudioContext || /** @type {Window & { webkitAudioContext?: typeof AudioContext }} */ (window).webkitAudioContext
    if (!Ctx) return
    const ctx = new Ctx()
    const o = ctx.createOscillator(); const g = ctx.createGain()
    o.type = 'sine'; o.frequency.value = 880
    o.connect(g); g.connect(ctx.destination)
    g.gain.setValueAtTime(0.0001, ctx.currentTime)
    g.gain.exponentialRampToValueAtTime(0.18, ctx.currentTime + 0.01)
    g.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + 0.25)
    o.start(); o.stop(ctx.currentTime + 0.26)
    o.onended = () => { try { ctx.close() } catch (_) {} }
  } catch (_) { /* autoplay bloqueado hasta interacción: ignorar */ }
}

// Notificación centrada de DM entrante. Solo se enseña la primera vez que se ve
// un DM nuevo: lo ya mostrado queda anotado (services/displayedMessages).
/** @type {import('vue').Ref<import('./types').IncomingNotice|null>} */
const incomingNotification = ref(null)
/** @param {string} id */
const onIncomingDone = (id) => {
  if (incomingNotification.value?.id === id) incomingNotification.value = null
}
watch(() => threads.lastIncomingDM, async (dm) => {
  if (!dm?.id) return
  const wasNew = await markDisplayed(dm.id)
  if (!wasNew) return  // ya se mostró antes
  incomingNotification.value = dm
  playBeep()
})
// En mobile, si ya hay conversación restaurada del refresh, abrimos directo
// el panel de chat; si no, mostramos la lista de contactos.
const showSidebarMobile = ref(!threads.activePubkey)

onMounted(async () => {
  // Bootstrap: fuerza el getIdentity() inicial antes de decidir si mostramos el
  // NicknameModal. Si la vault tiene me.nickname, tomamos ese nick automáticamente.
  try {
    const id = await getIdentity()
    console.log('[cc-app] boot id.me=', id?.me, 'connection.nickname=', connection.nickname)
    if (id) {
      // Pilares para el botón/modal de perfil del topbar (§6.1).
      identityInst.value = id
      reputationInst.value = await getReputation()
      listenToVault(id)
      const vaultNick = id.me?.nickname
      if (vaultNick && vaultNick !== connection.nickname) {
        // El vault es la fuente de verdad: si trae nickname y difiere del
        // local (incluido un placeholder pegado de sesiones previas), lo
        // aplicamos.
        console.log('[cc-app] boot: applying nickname from vault →', vaultNick)
        connection.setNickname(vaultNick)
      } else if (!vaultNick && connection.nicknameSet) {
        // El apodo local sí es de ESTA cuenta: su clave va namespaceada por el
        // perfil activo (services/account.js). Antes no lo estaba, y esta misma
        // línea le escribía a una cuenta recién nacida el nombre de la anterior
        // —dejando dos cuentas con el mismo nombre y distinta llave—, que es de
        // donde salía el «el perfil no era coherente».
        console.log('[cc-app] boot: backfilling vault.me.nickname from this account →', connection.nickname)
        await id.setMyNickname(connection.nickname).catch(e => console.warn('backfill failed', e))
      }
    }
  } catch (e) { console.warn('[cc-app] boot identity failed:', e) }
  booting.value = false
  if (connection.nicknameSet) {
    await connection.connect()
    await contacts.refreshPeers()
    setTimeout(announceToKnown, 500)
  }
  maybeStartTutorial()
  // Después del tutorial (que se salta solo cuando hay enlace entrante).
  if (connection.nicknameSet) useIncomingCode()
})

// Avisamos a todos los contactos: si están conectados les llega ya, si no queda en cola
// (sin tocar su timbre: la presencia puede esperar). Su saludo de respuesta marcará
// presencia (markOnline) y la UI deja de decir "offline".
const announceToKnown = async () => {
  for (const c of contacts.contacts) {
    threads.sendHelloTo(c.publickey)
  }
}

/** @param {string} nick */
const handleNicknameSet = async (nick) => {
  connection.setNickname(nick)
  await connection.connect()
  await contacts.refreshPeers()
  setTimeout(announceToKnown, 500)
  maybeStartTutorial()
  useIncomingCode()
}

/** @param {string} pubkey */
const onSelectContact = (pubkey) => {
  threads.setActive(pubkey)
  showSidebarMobile.value = false
}

const backToList = () => { showSidebarMobile.value = true; threads.setActive(null) }
/** @param {string} pubkey */
const openRating = (pubkey) => { ratingFor.value = pubkey }

/* ----- Topbar estándar (§5) + "Mi perfil" (§6.1) -----
 * El topbar es DUEÑO del modal "Mi perfil": le pasamos los pilares que la app ya
 * maneja (identity + reputation) por propiedad JS y él abre <dotrino-profile
 * mode="self"> solo, con el avatar del perfil activo en el botón. */
/** @type {import('vue').Ref<import('@dotrino/topbar').DotrinoTopbar|null>} */
const topbarRef = ref(null)
// shallowRef: la instancia de Identity no puede ir envuelta en el Proxy reactivo de un
// ref() (el puente con el iframe hace postMessage y un Proxy no se puede clonar).
/** @type {import('vue').ShallowRef<import('@dotrino/identity').Identity|null>} */
const identityInst = shallowRef(null)
/** @type {import('vue').ShallowRef<import('@dotrino/reputation').VaultReputation|null>} */
const reputationInst = shallowRef(null)

watchEffect(() => {
  const tb = topbarRef.value
  if (!tb) return
  tb.identity = identityInst.value ?? null
  tb.reputation = reputationInst.value ?? null
})

// EL CÍRCULO DE CADA CUENTA en el selector (topbar ≥ 0.20): lo de las otras lo apuntó el timbre, y
// lo de esta lo dice la lista. Se vuelve a decir con cada timbre, que apunta también la abierta.
watchEffect(() => { if (topbarRef.value) topbarRef.value.waiting = waiting.value })
const sayMine = () => { noteMine(threads.unreadTotal > 0 || requestCount.value > 0).catch((e) => console.warn('[messenger] waiting accounts:', e)) }
watch([() => threads.unreadTotal, requestCount], sayMine)
onMounted(() => {
  refreshWaiting().then(sayMine, (e) => console.warn('[messenger] waiting accounts:', e))
  navigator.serviceWorker?.addEventListener('message', (ev) => { if (ev.data?.type === 'cc-push-ring') sayMine() })
})

// El estado del respaldo en la bóveda, a la vista en el botón de perfil (topbar ≥ 0.13).
watchEffect(() => {
  const tb = topbarRef.value
  if (!tb || !identityInst.value) return
  getStore().then((store) => { tb.store = store }).catch((e) => console.error('[messenger] topbar store:', e))
})

// Al pulsar "Mi perfil" refrescamos igual que hacía el modal propio: pedimos a los
// contactos sus calificaciones sobre mí (protocolo del messenger) y recargamos
// peers. NO cancelamos el evento: el modal lo abre el topbar.
const onProfileOpen = () => {
  const pk = identityInst.value?.me?.publickey
  if (!pk) return
  contacts.refreshPeers()
  threads.askRatingsAbout(pk)
}

// Volver unificado (@dotrino/nav): el botón físico de Android /
// gesto de iOS / atrás del navegador / chevron del header cierra el modal abierto
// o la conversación activa (vuelve a la lista) antes de salir hacia dotrino.com.
// (El modal "Mi perfil" ya lo integra el propio topbar con el mismo controlador.)
useBackLayer(showAdd)
useBackLayer(showNotif)
useBackLayer(ratingFor, { onClose: () => { ratingFor.value = null } })
// La conversación abierta es una "vista": volver regresa a la lista de contactos.
const convoOpen = computed(() => !!threads.activePubkey)
useBackLayer(convoOpen, { onClose: backToList })

// Tutorial guiado (una sola vez por dispositivo). Solo con apodo y en visita
// "limpia" (sin enlace entrante).
const maybeStartTutorial = () => {
  if ((location.hash || '').replace(/^#/, '')) return
  if (!connection.nicknameSet) return
  startAppTutorial({
    lang: () => lang.value,
    openAdd: (b) => { showAdd.value = b },
    setSidebarMobile: (b) => { showSidebarMobile.value = b },
    hasContact: () => contacts.contacts.length > 0,
    openConvo: () => { const c = contacts.contacts[0]; if (c) onSelectContact(c.publickey) },
  })
}
</script>

<template>
  <!-- La barra va en TODA pantalla, también al arrancar y en la de elegir apodo (§5,
       §6.1): sin ella no se ve de qué cuenta es lo que vas a crear o abrir. -->
  <div class="app">
    <!-- Barra superior estándar del ecosistema (§5). Trae marca, volver, botón de
         perfil (§6.1) y la moneda de support (§6); nuestras acciones propias
         (instalar, chip de estado, campana) van por el slot "end".
         El toggle ES/EN vive aquí (§9): el topbar lo pinta, lo persiste en
         localStorage 'dotrino.lang' y nos avisa con 'dotrino-lang'.
         `:lang.attr` (no `:lang`) a propósito: `lang` es propiedad estándar de
         HTMLElement, así que Vue la asignaría como PROPIEDAD y el atributo nunca
         llegaría; el topbar resolvería el idioma por navigator.language y podría
         quedar en inglés (y <html lang>) con la app en español. El modificador
         .attr fuerza setAttribute. -->
    <dotrino-topbar
      ref="topbarRef"
      class="topbar"
      brand="Dotrino"
      icon="/icons/icon-192.png"
      brand-href="./"
      :lang.attr="lang"
      profile theme
      support-href="https://ko-fi.com/dotrino"
      support-repo="imdotrino/dotrino-messenger"
      support-discord="https://discord.gg/D648uq7cth"
      @dotrino-profile="onProfileOpen"
      @dotrino-lang="onLangChange"
    >
      <div v-if="!booting && connection.nicknameSet" class="status" slot="end">
        <dotrino-install class="cc-install" :lang.attr="lang"></dotrino-install>
        <div class="me">
          <span :class="['dot', connection.isConnected ? 'on' : 'off']"></span>
          <span class="who">@{{ connection.nickname }}</span>
          <button
            v-if="connection.pairingCode"
            class="tok"
            data-testid="my-code"
            :title="t.topbar.copyCode"
            @click="openMyCode"
          >{{ connection.pairingCode }}</button>
        </div>
        <button class="bell-btn" data-testid="bell" @click="showNotif = true" :title="t.topbar.bell">
          🔔
          <span v-if="requestCount" class="bell-badge">{{ requestCount }}</span>
        </button>
      </div>
    </dotrino-topbar>

    <!-- Boot: esperamos al getIdentity() inicial antes de decidir qué pintar. -->
    <div v-if="booting" class="login-cta"><div class="login-card"><p>{{ t.boot.loading }}</p></div></div>

    <NicknameModal v-else-if="!connection.nicknameSet" @set="handleNicknameSet" />

    <template v-else>

    <!-- Qué cuenta es esta. Se dice, no se disimula: el contenido de la app (nombre,
         avatar, contactos, chats) es de la cuenta activa, y si cambió hay que poder
         entender por qué está todo distinto. -->
    <div v-if="accountNotice" class="account-note" role="status">
      <span>{{ t.account[accountNotice] }}</span>
      <button class="account-x" @click="closeAccountNotice" :aria-label="t.account.close">×</button>
    </div>

    <!-- Hay mensajes para OTRA cuenta de este navegador: se dice y se ofrece abrirla. -->
    <div v-if="waitingAccount" class="account-note" role="status" data-testid="other-account-note">
      <span>{{ t.account.waiting.replace('{name}', waitingAccount.name) }}</span>
      <button class="btn" data-testid="open-other-account" @click="openWaitingAccount">{{ t.account.open }}</button>
      <button class="account-x" @click="waitingAccount = null" :aria-label="t.account.close">×</button>
    </div>

    <!-- Qué hace la app mientras se pone al día (conectando, buscando mensajes). Al abrirla desde
         un aviso, sin esto no se ve nada hasta que llega el primer mensaje. Es el estado normal:
         no va en rojo. Si conectar falla, se dice y se puede reintentar. -->
    <div v-if="connection.syncState" class="account-note" role="status" data-testid="sync-note" :data-state="connection.syncState">
      <span>{{ t.sync[connection.syncState] }}</span>
      <button v-if="connection.syncState === 'failed'" class="btn" @click="connection.retry()">{{ t.store.retry }}</button>
    </div>

    <!-- Sin almacén no hay historial, y el respaldo en tu bóveda puede quedarse caído:
         se dice, en vez de seguir como si nada. -->
    <div v-if="storeStatus.error || storeStatus.vault.state === 'error'" class="account-note" role="status" data-testid="store-note">
      <span>{{ storeStatus.error ? t.store.unreachable : t.store.vaultError }}</span>
      <button class="btn" @click="retryStore">{{ t.store.retry }}</button>
    </div>

    <main class="layout" :class="{ 'show-side': showSidebarMobile }">
      <aside class="sidebar">
        <div class="side-head">
          <h3>{{ t.sidebar.title }}</h3>
          <button class="add-btn" @click="showAdd = true" :title="t.sidebar.add" data-testid="add-contact">+</button>
        </div>
        <RequestsInbox />
        <ContactList @select="onSelectContact" @rate="openRating" />
      </aside>

      <section class="main-pane">
        <Conversation
          v-if="threads.activePubkey"
          @back="backToList"
          @rate="openRating"
        />
        <div v-else class="empty">
          <div class="empty-card">
            <img class="empty-mark" src="/icon.svg" alt="" />
            <h4>{{ t.empty.title }}</h4>
            <p>{{ t.empty.before }} <strong>+</strong> {{ t.empty.after }}</p>
          </div>
        </div>
      </section>
    </main>

    <AddContactModal v-if="showAdd" :code="pendingCode" :peer="pendingPeer" :initial-tab="addTab" @close="showAdd = false; pendingCode = ''; pendingPeer = null; addTab = 'add'" />
    <RatingModal v-if="ratingFor" :pubkey="ratingFor" @close="ratingFor = null" />
    <dotrino-notifications v-if="showNotif" :ref="bindNotif" modal :lang.attr="lang" @cc-notif-close="showNotif = false"></dotrino-notifications>

    <IncomingNotification :dm="incomingNotification" @done="onIncomingDone" />
    </template>
  </div>
</template>

<style scoped>
.app {
  display: flex; flex-direction: column;
  height: 100vh;
  height: 100svh;
  height: 100dvh;
  min-height: 0;
  overflow: hidden;
}

.login-cta {
  display: flex; align-items: center; justify-content: center;
  flex: 1; min-height: 0;
  padding: 24px;
  background: var(--bg-1);
}
.login-card {
  background: var(--bg-2);
  border: 1px solid var(--border);
  border-radius: 16px;
  padding: 28px 24px;
  text-align: center;
  max-width: 340px;
}
.login-card h2 { margin: 0 0 8px; font-family: var(--font-headline); font-size: 20px; }
.login-card p { margin: 0 0 18px; color: var(--muted); font-size: 14px; line-height: 1.5; }
.login-card .btn { width: 100%; }

/* Topbar estándar (@dotrino/topbar): solo lo tematizamos con los tokens
   «Cool & Cozy» de la app; el layout, la marca, el volver, el perfil y la moneda
   los pone el componente. */
.topbar {
  display: block;
  flex-shrink: 0;
  --dotrino-topbar-pad: 12px 20px;
}
.topbar::part(brand-icon) { width: 36px; height: 36px; border-radius: 0; object-fit: contain; }
.topbar::part(brand-name) { font-family: var(--font-brand); font-weight: 700; font-size: 17px; }
/* Botón de perfil: mismo ghost circular que el resto de controles de la barra. */
.topbar::part(profile) { background: var(--bg-4); border-color: var(--border); color: var(--text); }

.account-note {
  display: flex; align-items: center; gap: 12px;
  padding: 10px 20px;
  background: var(--bg-3);
  border-bottom: 1px solid var(--border);
  color: var(--text);
  font-size: 13px;
  line-height: 1.45;
  flex-shrink: 0;
}
.account-note span { flex: 1; }
.account-x {
  background: none; border: 0; cursor: pointer;
  color: var(--muted); font-size: 18px; line-height: 1;
  padding: 0 4px;
}
.account-x:hover { color: var(--text); }

.status { display: flex; gap: 12px; align-items: center; }

.me {
  display: flex; align-items: center; gap: 8px;
  padding: 6px 10px;
  background: var(--bg-3);
  border-radius: 999px;
  font-size: 13px;
}
.dot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; }
.dot.on  { background: var(--online); box-shadow: 0 0 0 2px color-mix(in srgb, var(--dt-ok) 18%, transparent); }
.dot.off { background: var(--accent); opacity: 0.6; }
.who { color: var(--text); font-weight: 500; }
.tok {
  background: var(--bg-1);
  padding: 2px 8px;
  border-radius: 6px;
  font-family: var(--font-mono);
  font-size: 12px;
  letter-spacing: 1px;
  color: var(--text);
  border: 1px solid var(--border);
  cursor: pointer;
}
.tok:hover { border-color: var(--accent); }

/* Botón "Instalar App" unificado (Web Component @dotrino/install).
   Reusa el estilo del antiguo .install-btn: ghost con borde y acento de messenger. */
.cc-install {
  --cc-install-color: var(--accent);
  --cc-install-accent: var(--accent);
  --cc-install-bg-hover: color-mix(in srgb, var(--dt-accent) 8%, transparent);
  --cc-install-radius: 8px;
  --cc-install-font-size: 13px;
}
.cc-install::part(button) {
  background: transparent;
  border: 1px solid var(--accent);
  padding: 6px 12px;
  font-weight: 500;
  transition: background 150ms ease-out;
}

.bell-btn {
  position: relative;
  width: 36px; height: 36px;
  border-radius: 50%;
  background: var(--bg-4); color: var(--text);
  border: 1px solid var(--border);
  cursor: pointer; font-size: 16px;
  display: inline-flex; align-items: center; justify-content: center;
  transition: transform 150ms ease-out, border-color 150ms ease-out;
}
.bell-btn:hover { border-color: var(--accent); transform: translateY(-1px); }
.bell-badge {
  position: absolute; top: -4px; right: -4px;
  min-width: 18px; height: 18px; padding: 0 5px;
  border-radius: 999px; background: var(--accent); color: var(--on-accent);
  font-size: 11px; font-weight: 700; line-height: 18px;
}

.layout { flex: 1; display: flex; min-height: 0; }
.sidebar {
  width: 320px;
  max-width: 35%;
  background: var(--bg-2);
  border-right: 1px solid var(--border);
  display: flex; flex-direction: column;
}
.side-head {
  display: flex; justify-content: space-between; align-items: center;
  padding: 16px 20px;
  border-bottom: 1px solid var(--border);
}
.side-head h3 {
  margin: 0;
  font-family: var(--font-headline);
  font-size: 16px;
  font-weight: 600;
  color: var(--text);
}
.add-btn {
  background: var(--accent); color: var(--on-accent);
  border: 0;
  width: 32px; height: 32px;
  border-radius: 50%;
  font-size: 18px;
  font-weight: 700;
  cursor: pointer;
  transition: background 150ms ease-out, transform 100ms ease-out;
  box-shadow: 0 1px 3px color-mix(in srgb, var(--dt-accent) 25%, transparent);
}
.add-btn:hover { background: var(--accent-2); }
.add-btn:active { transform: translateY(1px); }

.main-pane {
  flex: 1;
  display: flex; flex-direction: column;
  min-width: 0;
  background: var(--bg-1);
}
.empty {
  flex: 1;
  display: flex; align-items: center; justify-content: center;
  padding: 32px;
}
.empty-card {
  text-align: center;
  max-width: 380px;
  padding: 32px;
  background: var(--bg-2);
  border-radius: var(--radius);
  border: 1px solid var(--border);
}
.empty-mark {
  display: block;
  width: 56px; height: 56px;
  margin: 0 auto 16px;
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
}
.empty-card h4 {
  margin: 0 0 8px;
  font-family: var(--font-headline);
  font-size: 18px;
  font-weight: 600;
}
.empty-card p {
  margin: 0;
  color: var(--muted);
  font-size: 14px;
  line-height: 1.5;
}

@media (max-width: 700px) {
  .sidebar { max-width: 100%; width: 100%; }
  .layout { position: relative; }
  .layout .sidebar  { display: none; }
  .layout .main-pane { display: flex; }
  .layout.show-side .sidebar  { display: flex; }
  .layout.show-side .main-pane { display: none; }
  .topbar { --dotrino-topbar-pad: 10px 14px; }
  .topbar::part(brand-name) { display: none; }
  .me { padding: 4px 8px; gap: 6px; font-size: 12px; }
  .me .tok { font-size: 11px; padding: 2px 6px; }
}
</style>
