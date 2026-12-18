<script setup>
import { ref, nextTick, watch, computed, onUnmounted } from 'vue'
import { arrivingText } from '../arriving.js'
import { useThreadsStore } from '../stores/threadsStore'
import { useContactsStore } from '../stores/contactsStore'
import { t, locale } from '../i18n'
import { useConnectionStore } from '../stores/connectionStore'
import { INLINE_IMAGE, INLINE_AUDIO, INLINE_VIDEO, LIMITS, fitsRoute, humanSize, downloadFile, blobUrlOf, canShareFiles, shareFile } from '../utils/file'
import ImageViewer from './ImageViewer.vue'
import { asError } from '../utils/errors'

/** @typedef {import('../utils/file').Route} Route */
/** @typedef {import('../types').ThreadEntry} ThreadEntry */


const threads = useThreadsStore()
const contacts = useContactsStore()
const connection = useConnectionStore()
const emit = defineEmits(['back', 'rate'])

const text = ref('')
/** @type {import('vue').Ref<HTMLElement|null>} */
const scroller = ref(null)
/** @type {import('vue').Ref<HTMLInputElement|null>} */
const fileInput = ref(null)
const sendingFile = ref(false)
const fileError = ref('')
// Aviso de tope: el archivo no cabe por el camino de ahora y va a esperar (no es un error).
const fileNotice = ref('')
// La foto que se abre a pantalla completa (data URI), o null.
/** @type {import('vue').Ref<string|null>} */
/** La imagen abierta a pantalla completa. @type {import('vue').Ref<{ src: string, name: string, mime: string } | null>} */
const viewing = ref(null)
const sharable = canShareFiles()
const shareError = ref('')
/** @param {ThreadEntry} item */
const share = async (item) => {
  shareError.value = ''
  const data = threads.files[item.id]
  if (!data || !item.file) return
  try { await shareFile(data, item.file.name, item.file.mime) } catch (e) { shareError.value = t.value.conv.shareFailed; console.warn('[messenger] share failed:', asError(e).message) }
}


const c = computed(() => threads.activeContact)
// Un aparato mío (el acta lo dice): sin calificación, sin presencia y sin «sin aparatos».
const own = computed(() => !!c.value?.own)
const online = computed(() => c.value && !own.value && contacts.isOnline(c.value.publickey))
const rating = computed(() => c.value && !own.value ? contacts.ratingFor(c.value.publickey) : null)
const rate = () => { if (c.value && !own.value) emit('rate', c.value.publickey) }
// Versión de la otra punta (§14). No bloquea nada: se enseña aquí, pegado a la
// conversación, porque es donde la incompatibilidad se nota como «no me contesta».
const compat = computed(() => c.value ? (threads.peerCompat[c.value.publickey] || '') : '')
// Una cuenta de la que aún no se conoce ningún aparato (Dotrino antes de escribir): no hay
// a quién mandarle nada. El campo se ve, apagado, con el motivo.
const noDevices = computed(() => {
  contacts.ratingTick
  return !!c.value && !own.value && contacts.recipientsOf(c.value.publickey).length === 0
})

// POR DÓNDE VA ESTE CONTACTO AHORA, y con qué tope (dueño, 2026-10-15). Se vuelve a
// preguntar al cambiar de contacto, cuando el pilar avisa de un cambio de camino, al
// conectarse o irse el contacto, y cada pocos segundos por si el canal pasó a ir por relevo.
/** @type {import('vue').Ref<Route>} */
const route = ref('offline')
const refreshRoute = async () => {
  const pk = c.value?.publickey
  if (!pk) return
  const r = await threads.routeOf(pk).catch(() => 'offline')
  // El pilar lo declara como string; sus valores son los de Route.
  if (c.value?.publickey === pk) route.value = /** @type {Route} */ (r)
}
watch(() => [c.value?.publickey, connection.routeTick, online.value, connection.isConnected], refreshRoute, { immediate: true })
const routeTimer = setInterval(refreshRoute, 5000)
onUnmounted(() => clearInterval(routeTimer))
const routeLimit = computed(() => {
  const max = connection.profileMailbox ? null : LIMITS[route.value]
  return max == null ? t.value.conv.route.noLimit : t.value.conv.route.upTo.replace('{size}', humanSize(max))
})

/** @param {number|null} val */
const stars = (val) => {
  if (val == null) return ''
  const full = Math.round(val)
  return '★'.repeat(full) + '☆'.repeat(5 - full)
}

// «Responder» (dueño, 2026-12-06): lo siguiente que se mande dice a qué mensaje contesta (`re`).
/** @type {import('vue').Ref<ThreadEntry | null>} */
const replyTo = ref(null)
watch(() => threads.activePubkey, () => { replyTo.value = null })
/** @param {ThreadEntry | undefined | null} m un mensaje en una línea: su texto, o el nombre de su archivo */
const snippet = (m) => m ? (m.text || (m.file ? '📎 ' + m.file.name : '')) : ''
/** @param {string | undefined} id */
const quoted = (id) => id ? threads.activeThread.find((m) => m.id === id) : undefined

const send = async () => {
  const v = text.value
  if (!v.trim()) return
  text.value = ''
  const re = replyTo.value?.id || null
  replyTo.value = null
  // El campo solo se ve con una conversación abierta.
  await threads.sendDM(/** @type {NonNullable<typeof c.value>} */ (c.value).publickey, v, re)
  scrollDown()
}

const pickFile = () => { fileError.value = ''; fileNotice.value = ''; fileInput.value?.click() }

// El archivo sale TAL CUAL; el texto escrito va como pie. Si no cabe por el camino de ahora,
// se dice antes de mandarlo, con el tope de ese camino, y queda esperando al que le sirve.
/** @param {Event} ev */
const onFilePicked = async (ev) => {
  const input = /** @type {HTMLInputElement} */ (ev.target)
  const file = input.files?.[0]
  input.value = ''
  if (file) await sendPickedFile(file)
}

// Pegar una imagen (o cualquier archivo) en el cuadro de texto la manda igual que el clip.
// Si lo pegado es solo texto, el navegador lo pega como siempre.
/** @param {ClipboardEvent} ev */
const onPaste = async (ev) => {
  const file = ev.clipboardData?.files?.[0]
  if (!file) return
  ev.preventDefault()
  if (noDevices.value || sendingFile.value) return
  await sendPickedFile(file)
}

/** @param {File} file */
const sendPickedFile = async (file) => {
  if (!c.value) return
  sendingFile.value = true
  fileError.value = ''
  fileNotice.value = ''
  await refreshRoute()
  if (!connection.profileMailbox && !fitsRoute(file.size, route.value)) {
    const n = t.value.conv.notice
    fileNotice.value = (route.value === 'proxy' ? n.proxy : n.offline)
      .replace('{size}', humanSize(file.size))
      .replace('{limit}', humanSize(/** @type {number} */ (LIMITS[route.value])))
  }
  try {
    await threads.sendFile(c.value.publickey, file, text.value)
    text.value = ''
    scrollDown()
  } catch (e) {
    console.warn('[messenger] file not sent:', asError(e).code || '', asError(e).message)
    fileError.value = t.value.conv.fileError
  } finally {
    sendingFile.value = false
  }
}

/** @param {ThreadEntry} item */
// Un archivo incompleto no se pinta ni se reproduce: sale como archivo, con el aviso.
const isInline = (item) => !item.file?.of && INLINE_IMAGE.test(item.file?.mime || '')
/**
 * El tamaño de una foto en la burbuja, sacado del ancho y alto que trae el mensaje: la caja existe
 * antes de que la foto se lea del almacén y no cambia al aparecer (si cambiara, empujaría el scroll).
 * Sin medidas (mensajes viejos), la foto toma su tamaño al cargar.
 * @param {ThreadEntry} item
 */
const photoBox = (item) => {
  const w = Number(item.file?.w) || 0
  const h = Number(item.file?.h) || 0
  if (!w || !h) return undefined
  return { aspectRatio: `${w} / ${h}`, width: `min(280px, 60vw, ${Math.round(320 * w / h)}px, ${w}px)` }
}
/** Una foto que todavía se está leyendo del almacén y de la que ya se sabe el tamaño. @param {ThreadEntry} item */
const photoComing = (item) => isInline(item) && !threads.files[item.id] && !!photoBox(item) && threads.readingFiles === threads.activePubkey
/** @param {ThreadEntry} item @returns {'audio'|'video'|null} */
const mediaKind = (item) => item.file?.of ? null : INLINE_AUDIO.test(item.file?.mime || '') ? 'audio' : INLINE_VIDEO.test(item.file?.mime || '') ? 'video' : null

// Las URL de los audios y vídeos de esta conversación, una por mensaje; se liberan al cambiar
// de conversación y al salir.
/** @type {Map<string, string>} */
const mediaUrls = new Map()
/** @param {ThreadEntry} item */
const mediaSrc = (item) => {
  const data = threads.files[item.id]
  if (!data) return null
  let u = mediaUrls.get(item.id)
  if (!u) {
    try { u = blobUrlOf(data) } catch (e) { console.warn('[messenger] could not open the media:', asError(e).message); return null }
    mediaUrls.set(item.id, u)
  }
  return u
}
const freeMedia = () => { for (const u of mediaUrls.values()) URL.revokeObjectURL(u); mediaUrls.clear() }
watch(() => threads.activePubkey, freeMedia)
onUnmounted(freeMedia)
/** @param {string} mime */
const fileIcon = (mime) => /^image\//.test(mime) ? '🖼' : /^video\//.test(mime) ? '🎞' : /^audio\//.test(mime) ? '🎵' : /pdf$/.test(mime) ? '📕' : '📄'

// Lo que está llegando en partes de este chat (threadsStore.incoming): «recibiendo… 40 %».
const arriving = computed(() => (c.value ? threads.incoming[c.value.publickey] : null) || null)
watch(() => !!arriving.value, (on) => { if (on) scrollDown() })

const scrollDown = () => nextTick(() => {
  if (scroller.value) scroller.value.scrollTop = scroller.value.scrollHeight
})

/**
 * Al abrir una conversación, el scroll empieza en el primer mensaje sin leer; si estaba todo leído,
 * en el último (dueño, 2026-12-04).
 */
// COLOCADO HASTA QUE EL USUARIO MUEVA EL SCROLL (dueño, 2026-12-05: «al refrescar sigue sin
// scrolear hasta el fondo»). Al refrescar el hilo llega a tandas (almacén, luego la bóveda) y las
// fotos cambian de alto al decodificarse: un solo colocado al abrir queda corto. Mientras el
// usuario no toque el scroll, cada cambio vuelve a colocar; la rueda, un toque o una tecla lo sueltan.
let pinned = false
const unpin = () => { pinned = false }
/** @param {Event} ev */
const onMediaLoaded = (ev) => {
  const tag = /** @type {Element} */ (ev.target)?.tagName
  if (pinned && (tag === 'IMG' || tag === 'VIDEO' || tag === 'AUDIO')) scrollToStart()
}

const scrollToStart = () => nextTick(() => {
  const box = scroller.value
  if (!box) return
  const el = threads.firstUnreadId ? box.querySelector('.new-sep') : null
  if (!el) { box.scrollTop = box.scrollHeight; return }
  box.scrollTop += el.getBoundingClientRect().top - box.getBoundingClientRect().top - 8
})

// MENSAJES ANTERIORES (dueño, 2026-12-05): de cada chat se sincronizan los 200 más nuevos; cuando
// ya se ven todos los del aparato se piden los siguientes a la bóveda. Salen con el botón «Mostrar
// más» de arriba, no solos al subir (dueño, 2026-12-08: «solo debe mostrar unos 30 mensajes y los
// otros aparecen si presiono un botón "Mostrar más" en el tope»), y el scroll se queda donde estaba.
const loadingOlder = ref(false)
const canShowMore = computed(() => {
  const pk = threads.activePubkey
  const n = threads.activeThread.length
  // Un chat más corto que una ventana no tiene nada guardado más atrás: no se ofrece.
  return !!pk && (n > shown.value || (n >= WINDOW && threads.hasOlder(pk)))
})
const showMore = async () => {
  const box = scroller.value
  const pk = threads.activePubkey
  if (!box || !pk || loadingOlder.value) return
  pinned = false
  const local = threads.activeThread.length > shown.value
  if (!local && !threads.hasOlder(pk)) return
  loadingOlder.value = true
  const before = box.scrollHeight
  try {
    shown.value += WINDOW
    if (!local) await threads.loadOlder(pk)
  } catch (e) {
    console.warn('[messenger] older messages could not be loaded:', /** @type {any} */ (e)?.code || '', /** @type {any} */ (e)?.message || e)
  } finally {
    loadingOlder.value = false
    await nextTick()
    if (threads.activePubkey === pk && scroller.value) scroller.value.scrollTop += scroller.value.scrollHeight - before
  }
}

// VENTANA DE MENSAJES (dueño, 2026-12-07, y 30 desde el 2026-12-08): se pintan los últimos
// `shown`; «Mostrar más» suma 30, y cuando ya están todos los del aparato los pide a la bóveda.
// Va ANTES de los `watch` con `immediate` que la usan: declarada después, abrir con un chat ya
// activo lanzaba «Cannot access before initialization» y ni se cargaban sus archivos.
const WINDOW = 30
const shown = ref(WINDOW)

// Cuándo se abrió la conversación: solo lo que llega DESPUÉS baja el scroll al último. Lo que
// aparece al cargar el hilo (el almacén responde después de abrir) no es nuevo y no mueve nada.
let openedAt = 0
watch(() => threads.activeThread.length, (n, before) => {
  const last = threads.activeThread[n - 1]
  // Lo que llega nuevo agranda la ventana: si no, el de arriba se saldría y empujaría lo que lees.
  if (before && n > before && last && last.ts >= openedAt) shown.value += n - before
  if (n > (before || 0) && last && last.ts >= openedAt) scrollDown()
  else if (!before || pinned) scrollToStart()
})
watch(() => threads.activePubkey, (pk) => {
  if (!pk) return
  openedAt = Date.now()
  pinned = true
  // La ventana arranca en los últimos 30, o desde el primero sin leer si está más atrás.
  const all = threads.activeThread
  const unread = threads.firstUnreadId ? all.findIndex((m) => m.id === threads.firstUnreadId) : -1
  shown.value = Math.max(WINDOW, unread >= 0 ? all.length - unread + 5 : 0)
  scrollToStart()
  // Los audios y vídeos cambian de alto al cargar: se vuelve a colocar con ellos ya puestos.
  threads.loadFiles(pk).then(() => { if (threads.activePubkey === pk) scrollToStart() }).catch(() => {})
}, { immediate: true })

// AL VOLVER A LA APP la barra «Nuevos» se pone delante de lo que llegó sin mirar: la ventana la
// incluye y el scroll va a ella, como al abrir.
watch(() => threads.firstUnreadId, (id) => {
  if (!id || !threads.activePubkey) return
  const all = threads.activeThread
  const at = all.findIndex((m) => m.id === id)
  if (at >= 0) shown.value = Math.max(shown.value, all.length - at + 5)
  scrollToStart()
})

// Los separadores de día son texto visible: siguen el idioma de la app.
/** @param {number} ts */
const fmtTime = (ts) => new Date(ts).toLocaleTimeString(locale.value, { hour: '2-digit', minute: '2-digit' })
/** @param {number} ts */
const fmtDay = (ts) => {
  const d = new Date(ts)
  const now = new Date()
  if (d.toDateString() === now.toDateString()) return t.value.conv.today
  const yest = new Date(now); yest.setDate(now.getDate() - 1)
  if (d.toDateString() === yest.toDateString()) return t.value.conv.yesterday
  return d.toLocaleDateString(locale.value, { day: '2-digit', month: 'short', year: 'numeric' })
}

// Group messages by day for the separators.
const visible = computed(() => {
  const all = threads.activeThread
  return all.length > shown.value ? all.slice(all.length - shown.value) : all
})

const grouped = computed(() => {
  /** @type {Array<{ kind: 'sep', ts: number, key: string } | { kind: 'new', key: string } | ({ kind: 'msg', key?: undefined } & ThreadEntry)>} */
  const out = []
  /** @type {string|null} */
  let lastDay = null
  for (const m of visible.value) {
    const day = new Date(m.ts).toDateString()
    if (day !== lastDay) {
      out.push({ kind: 'sep', ts: m.ts, key: 'sep-' + day })
      lastDay = day
    }
    // El separador «Nuevos», delante del primero que estaba sin leer al abrir.
    if (m.id === threads.firstUnreadId) out.push({ kind: 'new', key: 'new' })
    out.push({ kind: 'msg', ...m })
  }
  return out
})
</script>

<template>
  <div class="conv" v-if="c">
    <header class="head">
      <button class="back" @click="emit('back')" :title="t.conv.back">←</button>
      <div v-if="own" class="avatar-wrap device" data-testid="own-device-avatar" aria-hidden="true">{{ c.chat ? '👤' : '💻' }}</div>
      <div v-else class="avatar-wrap" @click="rate" :title="t.conv.rate">
        <img class="avatar" :src="contacts.avatarFor(c.publickey, { size: 76 })" alt="" />
        <span v-if="online" class="online-dot"></span>
      </div>
      <div class="who">
        <div class="row">
          <strong class="name">{{ c.nickname }}</strong>
          <span
            v-if="rating && rating.value != null"
            :class="['stars', rating.source]"
            @click="rate"
            :title="rating.source === 'mine' ? t.list.ratingMine : t.list.ratingDerived"
          >{{ stars(rating.value) }}</span>
        </div>
        <div class="sub">
          <span v-if="own" class="status-text" data-testid="own-device-status">{{ c.chat ? t.conv.chat : t.conv.ownDevice }}</span>
          <span v-else :class="['status-text', online ? 'on' : 'off']">
            {{ online ? t.conv.online : t.conv.offline }}
          </span>
          <span
            :class="['route', 'route-' + route]" data-testid="route" :data-route="route"
            :title="t.conv.route[route].label + ' · ' + routeLimit"
          >
            <span class="route-icon" aria-hidden="true">{{ t.conv.route[route].icon }}</span>
            {{ t.conv.route[route].label }} · {{ routeLimit }}
          </span>
        </div>
      </div>
      <button v-if="!own" class="rate-btn" data-testid="rate-contact" @click="rate" :title="t.conv.rate">★</button>
    </header>

    <div v-if="compat" class="compat-note" role="status">{{ t.conv.compat[compat] }}</div>

    <div
      class="messages" ref="scroller"
      @wheel.passive="unpin" @touchstart.passive="unpin" @keydown="unpin" @mousedown="unpin"
      @load.capture="onMediaLoaded" @loadedmetadata.capture="onMediaLoaded"
    >
      <div v-if="loadingOlder" class="older" data-testid="loading-older">{{ t.conv.loadingOlder }}</div>
      <div v-else-if="canShowMore" class="older"><button class="btn secondary show-more" data-testid="show-more" @click="showMore">{{ t.conv.showMore }}</button></div>
      <div v-if="threads.activeThread.length === 0" class="empty">
        <div class="empty-content">
          <p class="big">{{ t.conv.emptyBig }}</p>
          <p class="small">{{ t.conv.emptySmall }}</p>
        </div>
      </div>
      <template v-else>
        <div v-for="item in grouped" :key="item.kind === 'msg' ? item.id : item.key">
          <div v-if="item.kind === 'sep'" class="day-sep">
            <span>{{ fmtDay(item.ts) }}</span>
          </div>
          <div v-else-if="item.kind === 'new'" class="new-sep" data-testid="new-sep">
            <span>{{ t.conv.newMessages }}</span>
          </div>
          <div v-else :class="['msg', item.dir]" :data-testid="'msg-' + item.dir" :data-mid="item.id">
            <div class="bubble">
              <div v-if="item.from" class="from" data-testid="msg-from">{{ item.from }}</div>
              <div v-if="item.re && quoted(item.re)" class="quote" data-testid="msg-quote">↩ {{ snippet(quoted(item.re)) }}</div>
              <template v-if="item.file">
                <div v-if="photoComing(item)" class="photo photo-coming" :style="photoBox(item)" data-testid="msg-image-coming" aria-hidden="true"></div>
                <template v-else-if="isInline(item) && threads.files[item.id]">
                  <button
                    type="button" :class="['photo', { sized: photoBox(item) }]" data-testid="msg-image"
                    :style="photoBox(item)" :aria-label="item.file.name"
                    @click="viewing = { src: threads.files[item.id], name: item.file.name, mime: item.file.mime }"
                  >
                    <img :src="threads.files[item.id]" :width="item.file.w || undefined" :height="item.file.h || undefined" alt="" />
                  </button>
                </template>
                <template v-else-if="mediaKind(item) && mediaSrc(item)">
                  <audio
                    v-if="mediaKind(item) === 'audio'" class="media audio" data-testid="msg-audio"
                    :src="mediaSrc(item) || undefined" controls preload="metadata" :aria-label="item.file.name"
                  ></audio>
                  <video
                    v-else class="media video" data-testid="msg-video"
                    :src="mediaSrc(item) || undefined" controls playsinline preload="metadata"
                    :width="item.file.w || undefined" :height="item.file.h || undefined" :aria-label="item.file.name"
                  ></video>
                  <div class="media-actions">
                    <button
                      type="button" class="file-dl" data-testid="msg-media-share" :disabled="!sharable"
                      :title="sharable ? t.conv.share : t.conv.shareUnavailable" :aria-label="t.conv.share" @click="share(item)"
                    >⇪</button>
                    <button
                      type="button" class="file-dl" data-testid="msg-media-download"
                      :title="t.conv.download" :aria-label="t.conv.download"
                      @click="downloadFile(threads.files[item.id], item.file.name)"
                    >⬇</button>
                  </div>
                </template>
                <div v-if="!photoComing(item) && (!isInline(item) || !threads.files[item.id])" class="file-chip" data-testid="msg-file">
                  <span class="file-icon" aria-hidden="true">{{ fileIcon(item.file.mime) }}</span>
                  <span class="file-meta">
                    <span class="file-name" data-testid="msg-file-name">{{ item.file.name }}</span>
                    <span class="file-size">{{ humanSize(item.file.size || 0) }}</span>
                    <span v-if="item.file.of" class="file-warn" data-testid="msg-file-incomplete">
                      {{ t.conv.fileIncomplete.replace('{got}', humanSize(item.file.size || 0)).replace('{of}', humanSize(item.file.of)) }}
                    </span>
                    <span v-else-if="!threads.files[item.id] && threads.askingFiles[item.id]" class="file-warn" data-testid="msg-file-asking">
                      {{ t.conv.fileAsking }}
                    </span>
                    <span v-else-if="!threads.files[item.id] && threads.readingFiles !== threads.activePubkey" class="file-warn" data-testid="msg-file-missing">
                      {{ t.conv.fileMissing }}
                    </span>
                  </span>
                  <button
                    type="button" class="file-dl" data-testid="msg-file-share"
                    :disabled="!threads.files[item.id] || !sharable"
                    :title="!threads.files[item.id] ? t.conv.fileMissing : sharable ? t.conv.share : t.conv.shareUnavailable"
                    :aria-label="t.conv.share"
                    @click="share(item)"
                  >⇪</button>
                  <button
                    type="button" class="file-dl" data-testid="msg-file-download"
                    :disabled="!threads.files[item.id]"
                    :title="threads.files[item.id] ? t.conv.download : t.conv.fileMissing"
                    :aria-label="t.conv.download"
                    @click="downloadFile(threads.files[item.id], item.file.name)"
                  >⬇</button>
                </div>
              </template>
              <div v-if="item.text" class="text" data-testid="msg-text">{{ item.text }}</div>
              <div v-if="item.waits && item.pending" class="waits" data-testid="msg-waits" :data-waits="item.waits">{{ t.conv.waits[item.waits] }}</div>
              <div class="meta">
                <span class="time">{{ fmtTime(item.ts) }}</span>
                <span v-if="item.dir === 'out'" class="check">{{ item.pending ? '⌛' : '✓' }}</span>
                <button
                  v-if="item.dir === 'in'" type="button" class="reply" data-testid="msg-reply"
                  :title="t.conv.reply" :aria-label="t.conv.reply"
                  @click="replyTo = item"
                >↩ {{ t.conv.reply }}</button>
              </div>
            </div>
          </div>
        </div>
      </template>
      <div v-if="arriving" class="msg in" :data-testid="arriving.processing ? 'msg-processing' : arriving.failed ? (arriving.retrying ? 'msg-arriving-retry' : 'msg-arriving-failed') : 'msg-arriving'">
        <div class="bubble arriving" :class="{ 'arriving-failed': arriving.failed && !arriving.retrying }">
          <span v-if="!arriving.failed || arriving.retrying" class="dots" aria-hidden="true"><i></i><i></i><i></i></span>
          {{ arrivingText(t, arriving, 'long') }}
        </div>
      </div>
    </div>

    <p v-if="noDevices" class="no-devices" role="status" data-testid="no-devices">{{ t.conv.noDevices }}</p>
    <p v-if="fileNotice" class="file-notice" role="status" data-testid="file-notice">{{ fileNotice }}</p>
    <p v-if="shareError" class="file-notice" role="status" data-testid="share-error">{{ shareError }}</p>
    <p v-if="fileError" class="image-error" role="alert" data-testid="file-error">{{ fileError }}</p>
    <div v-if="replyTo" class="reply-bar" data-testid="reply-bar">
      <span class="reply-text">↩ {{ t.conv.replyingTo }}: {{ snippet(replyTo) }}</span>
      <button type="button" class="reply-cancel" data-testid="reply-cancel" :aria-label="t.conv.cancelReply" :title="t.conv.cancelReply" @click="replyTo = null">✕</button>
    </div>
    <form class="composer" @submit.prevent="send">
      <input ref="fileInput" type="file" hidden data-testid="file-input" @change="onFilePicked" />
      <button
        type="button" class="clip" data-testid="attach-file"
        :disabled="noDevices || sendingFile"
        :title="t.conv.attach + ' · ' + routeLimit" :aria-label="t.conv.attach"
        @click="pickFile"
      >{{ sendingFile ? '⌛' : '📎' }}</button>
      <textarea
        v-model="text"
        :disabled="noDevices"
        rows="1"
        :placeholder="t.conv.placeholder"
        data-testid="composer-input"
        @keydown.enter.exact.prevent="send"
        @paste="onPaste"
      />
      <button class="send" data-testid="send-message" :disabled="noDevices || !text.trim()" type="submit" :title="t.conv.send">
        <span>➤</span>
      </button>
    </form>

    <ImageViewer v-if="viewing" :src="viewing.src" :name="viewing.name" :mime="viewing.mime" @close="viewing = null" />
  </div>
</template>

<style scoped>
.media { display: block; max-width: 100%; border-radius: 10px; margin-bottom: 6px; }
.media.audio { width: min(320px, 70vw); }
.media.video { max-height: 60vh; background: #000; }
.avatar-wrap.device {
  width: 38px; height: 38px; border-radius: 50%;
  display: flex; align-items: center; justify-content: center;
  font-size: 20px; background: var(--bg-3);
}
.no-devices {
  margin: 0;
  padding: 10px 20px;
  font-size: 13px;
  color: var(--muted);
  background: var(--bg-2);
  border-top: 1px solid var(--border);
}
.conv { display: flex; flex-direction: column; flex: 1; min-height: 0; background: var(--bg-1); }

/* ----- Header ----- */
.head {
  display: flex; align-items: center; gap: 12px;
  padding: 12px 20px;
  background: var(--bg-2);
  border-bottom: 1px solid var(--border);
}
.back {
  background: transparent; border: 0;
  color: var(--text); font-size: 22px;
  cursor: pointer;
  padding: 4px 8px;
  border-radius: 8px;
  transition: background 150ms ease-out;
}
.back:hover { background: var(--bg-3); }
@media (min-width: 701px) { .back { display: none; } }

.avatar-wrap { position: relative; flex-shrink: 0; cursor: pointer; }
.avatar-wrap:hover .avatar { filter: brightness(1.1); }
.avatar {
  width: 38px; height: 38px;
  border-radius: 50%;
  display: block;
  background: var(--bg-4);
}
.compat-note {
  padding: 8px 16px;
  background: var(--bg-3);
  border-bottom: 1px solid var(--border);
  color: var(--muted);
  font-size: 12.5px;
  line-height: 1.45;
}
.online-dot {
  position: absolute;
  right: -1px; bottom: -1px;
  width: 11px; height: 11px;
  border-radius: 50%;
  background: var(--online);
  border: 2px solid var(--bg-2);
}

.who { flex: 1; min-width: 0; }
.row { display: flex; align-items: center; gap: 8px; }
.name {
  font-family: var(--font-headline);
  font-size: 16px;
  font-weight: 600;
  color: var(--text);
}
.stars { font-size: 13px; cursor: pointer; letter-spacing: 1px; }
.stars.mine    { color: var(--gold); }
.stars.derived { color: var(--derived); }

.sub {
  display: flex; flex-wrap: wrap; gap: 2px 8px; align-items: center;
  font-size: 12px;
  margin-top: 1px;
}
.status-text { white-space: nowrap; }
.status-text.on  { color: var(--online); font-weight: 500; }
.status-text.off { color: var(--muted); font-style: italic; }
.rate-btn {
  background: transparent;
  color: var(--gold);
  border: 0;
  font-size: 22px;
  cursor: pointer;
  padding: 4px 8px;
  border-radius: 8px;
  transition: background 150ms ease-out;
}
.rate-btn:hover { background: var(--bg-3); }

/* ----- Messages ----- */
.messages {
  flex: 1; overflow-y: auto;
  padding: 24px;
  display: flex; flex-direction: column;
  gap: 4px;
}
.empty {
  flex: 1; display: flex; align-items: center; justify-content: center;
}
.empty-content { text-align: center; color: var(--muted); }
.empty-content .big { margin: 0 0 4px; font-family: var(--font-headline); font-size: 16px; color: var(--text); }
.empty-content .small { margin: 0; font-size: 14px; }

.day-sep {
  display: flex; align-items: center; justify-content: center;
  margin: 16px 0 8px;
}
.day-sep span {
  font-size: 11px;
  color: var(--muted);
  background: var(--bg-3);
  padding: 4px 12px;
  border-radius: 999px;
  font-weight: 500;
  text-transform: uppercase;
  letter-spacing: 0.05em;
}

.file-warn { display: block; font-size: 12px; font-weight: 600; }
.new-sep {
  display: flex; align-items: center; gap: 10px;
  margin: 16px 0 8px;
  color: var(--dt-accent);
  font-size: 11px; font-weight: 600; text-transform: uppercase; letter-spacing: 0.05em;
}
.new-sep::before, .new-sep::after { content: ''; flex: 1; border-top: 1px solid var(--dt-accent); }

.msg { display: flex; }
.msg.out { justify-content: flex-end; }
.bubble {
  max-width: 65%;
  padding: 10px 14px;
  border-radius: 14px;
  background: var(--dt-surface);
  color: var(--text);
  border: 1px solid var(--border);
  box-shadow: 0 1px 1px color-mix(in srgb, var(--dt-accent) 4%, transparent);
  position: relative;
  line-height: 1.45;
}
.msg.in .bubble  { border-bottom-left-radius: 4px; }
.msg.out .bubble {
  background: var(--accent);
  color: var(--on-accent);
  border: 0;
  border-bottom-right-radius: 4px;
  box-shadow: 0 1px 2px color-mix(in srgb, var(--dt-accent) 25%, transparent);
}
.text {
  white-space: pre-wrap;
  word-wrap: break-word;
  font-size: 14.5px;
}
.meta {
  display: flex; gap: 6px; align-items: center;
  justify-content: flex-end;
  font-size: 11px;
  margin-top: 4px;
  opacity: 0.75;
}
.msg.out .meta { color: color-mix(in srgb, var(--dt-accent-ink) 85%, transparent); }
.msg.in  .meta { color: var(--muted); }
.check { font-size: 12px; }
.from { font-size: 12px; font-weight: 700; color: var(--dt-accent); margin-bottom: 2px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.msg.out .from { color: inherit; }
.quote { font-size: 12.5px; opacity: 0.8; margin-bottom: 4px; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.reply { background: none; border: 0; padding: 0 0 0 8px; font: inherit; color: var(--dt-accent); cursor: pointer; }
.reply-bar { display: flex; align-items: center; gap: 8px; padding: 6px 12px 6px 16px; font-size: 13px; color: var(--muted); background: var(--bg-2); border-top: 1px solid var(--border); }
.reply-text { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.reply-cancel { background: none; border: 0; font-size: 16px; color: var(--muted); cursor: pointer; padding: 4px 8px; }

/* ----- Fotos ----- */
.photo {
  display: block; padding: 0; border: 0; background: none; cursor: zoom-in;
  margin: -2px -4px 4px; border-radius: 12px; overflow: hidden;
}
.photo img {
  display: block; max-width: min(280px, 60vw); max-height: 320px;
  width: auto; height: auto; object-fit: cover;
}
.photo.sized img { width: 100%; height: 100%; max-width: none; max-height: none; }
.photo-coming { background: color-mix(in srgb, currentColor 12%, transparent); cursor: default; }
.older { text-align: center; font-size: 12px; color: var(--muted); padding: 6px 0; }
.arriving { color: var(--muted); font-style: italic; display: flex; align-items: center; gap: 8px; }
.arriving-failed { color: var(--dt-on-surface, inherit); font-style: normal; }
.dots { display: inline-flex; gap: 3px; }
.dots i { width: 6px; height: 6px; border-radius: 50%; background: currentColor; opacity: .3; animation: dot 1.2s infinite; }
.dots i:nth-child(2) { animation-delay: .2s; }
.dots i:nth-child(3) { animation-delay: .4s; }
@keyframes dot { 0%, 60%, 100% { opacity: .3; } 30% { opacity: 1; } }
.photo-missing { font-size: 13px; opacity: 0.7; padding: 4px 0; }
.waits { font-size: 11px; opacity: 0.8; margin-top: 2px; }
.file-chip {
  display: flex; align-items: center; gap: 10px; min-width: 200px; max-width: min(320px, 70vw);
  padding: 6px 4px 8px;
}
.file-icon { font-size: 26px; }
.file-meta { display: flex; flex-direction: column; min-width: 0; flex: 1; }
.file-name { font-weight: 600; font-size: 13.5px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.file-size { font-size: 11.5px; opacity: 0.75; }
.file-dl {
  width: 34px; height: 34px; border-radius: 50%; border: 1px solid currentColor;
  background: transparent; color: inherit; cursor: pointer; flex-shrink: 0;
}
.file-dl:disabled { opacity: 0.35; cursor: not-allowed; }
.file-notice { margin: 0; padding: 8px 20px; font-size: 12px; color: var(--muted); }
.route {
  display: inline-flex; align-items: center; gap: 4px;
  padding: 1px 8px; border-radius: 999px; font-size: 11px;
  border: 1px solid var(--border); color: var(--muted); white-space: nowrap;
}
.route-direct, .route-socket, .route-turn, .route-webrtc { color: var(--dt-accent); border-color: color-mix(in srgb, var(--dt-accent) 45%, transparent); }
.route-icon { font-size: 12px; }
@media (max-width: 700px) {
  .route { margin-left: 0; max-width: 100%; overflow: hidden; text-overflow: ellipsis; }
}
.image-error { margin: 0; padding: 8px 20px; font-size: 12px; color: var(--dt-danger, #b3261e); }
.clip:disabled { opacity: 0.4; cursor: not-allowed; }
.media-actions { display: flex; gap: 8px; justify-content: flex-end; padding: 6px 2px 2px; }

/* ----- Composer ----- */
.composer {
  display: flex; gap: 10px; align-items: flex-end;
  padding: 14px 20px;
  padding-bottom: calc(14px + env(safe-area-inset-bottom, 0px));
  background: var(--bg-2);
  border-top: 1px solid var(--border);
  flex-shrink: 0;
}
@media (max-width: 700px) {
  .composer { padding: 12px 14px; padding-bottom: calc(14px + env(safe-area-inset-bottom, 0px)); }
  .composer textarea {
    min-height: 48px;
    padding: 13px 18px;
    font-size: 16px; /* evita zoom en iOS al enfocar */
  }
  .clip { width: 44px; height: 44px; font-size: 22px; }
  .send { width: 48px; height: 48px; font-size: 16px; }
}
.clip {
  background: transparent;
  border: 0;
  font-size: 20px;
  color: var(--muted);
  cursor: pointer;
  width: 38px; height: 38px;
  border-radius: 50%;
  transition: background 150ms ease-out, color 150ms ease-out;
}
.clip:hover { background: var(--bg-3); color: var(--text); }
.composer textarea {
  flex: 1;
  resize: none;
  min-height: 38px;
  max-height: 120px;
  padding: 9px 16px;
  border-radius: 999px;
  background: var(--dt-surface);
  border: 1px solid var(--border);
  font-size: 14.5px;
  line-height: 1.4;
}
.send {
  width: 40px; height: 40px;
  border-radius: 50%;
  border: 0;
  background: var(--accent);
  color: var(--on-accent);
  cursor: pointer;
  font-size: 14px;
  display: inline-flex; align-items: center; justify-content: center;
  flex-shrink: 0;
  transition: background 150ms ease-out, transform 100ms ease-out;
  box-shadow: 0 1px 3px color-mix(in srgb, var(--dt-accent) 25%, transparent);
}
.send:hover:not(:disabled) { background: var(--accent-2); }
.send:active:not(:disabled) { transform: scale(0.95); }
.send:disabled { opacity: 0.4; cursor: not-allowed; }
.send span { display: inline-block; transform: translateX(1px); }
</style>
