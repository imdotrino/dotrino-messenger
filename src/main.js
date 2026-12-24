import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { registerSW } from 'virtual:pwa-register'
import '@dotrino/theme/theme.css'
import './style.css'
import App from './App.vue'
// <dotrino-support> ya NO se importa aquí: lo trae <dotrino-topbar> (§5), que es
// el dueño de la moneda. Así la app no fija su versión.
import '@dotrino/install'
import '@dotrino/tutorial'
import { createBackNav } from '@dotrino/nav'
import { resolveAccount } from './services/account'
import { noteRingFor, takeAccountFromHash } from './services/otherAccount'

// Navegación "volver" unificada del ecosistema (botón físico de Android / gesto
// de iOS / atrás del navegador / chevron del header → cierra modal o conversación,
// y si no hay nada → dotrino.com).
createBackNav()

// Diagnóstico: imprime contexto al arrancar. Útil para entender si estamos
// en secure context, qué origen tenemos, quién es el top-level, etc.
try {
  let topOrigin = null
  let topAccessible = false
  try { topOrigin = /** @type {Window} */ (window.top).location.origin; topAccessible = true }
  catch (_) { topOrigin = '(cross-origin, blocked)' }
  console.log('[cc-messenger] context', {
    origin: location.origin,
    href: location.href,
    isSecureContext: window.isSecureContext,
    inIframe: window !== window.top,
    topOrigin,
    topAccessible,
    parentOrigin: window.parent !== window ? '(cross-origin)' : location.origin,
    cryptoRandomUUID: typeof crypto?.randomUUID === 'function',
    cryptoSubtle: !!crypto?.subtle,
    userAgent: navigator.userAgent
  })
} catch (e) { console.warn('[cc-messenger] context log failed', e) }

// DE QUÉ CUENTA ES ESTO, ANTES DE PINTAR NADA. Los stores leen su estado local al
// construirse, y ese estado cuelga de la cuenta activa (services/account.js). Si se
// montara primero, cada store abriría el cajón equivocado —el de la cuenta anterior—
// y después ya no hay forma de deshacerlo sin recargar.
const ringAccount = takeAccountFromHash()
resolveAccount()
  .then(() => { noteRingFor(ringAccount).catch((e) => console.warn('[cc-messenger] ring account:', e?.message || e)) })
  .catch((e) => { console.warn('[cc-messenger] could not resolve the active account:', e?.message || e) })
  .finally(() => {
    const app = createApp(App)
    app.use(createPinia())
    app.mount('#app')
  })

// Una pestaña que se queda abierta días (la tablet) no vuelve a cargar la página: sin mirar
// cada rato si hay versión nueva, se queda con la vieja para siempre, y una versión vieja
// puede no entender lo que le mandan. Se mira cada 30 min y al volver a la pestaña.
registerSW({
  immediate: true,
  onRegisteredSW (_url, reg) {
    if (!reg) return
    const check = () => { reg.update().catch((e) => console.error('[cc-messenger] sw update:', e)) }
    setInterval(check, 30 * 60_000)
    document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') check() })
  },
})

// Web Push: el SW (dotrino-push-sw.js, inyectado en el SW de Workbox vía
// workbox.importScripts) hace postMessage('cc-push-ring') al recibir el timbre.
// Si la app está abierta, re-identificamos para drenar la cola cifrada del proxy.
if (typeof navigator !== 'undefined' && 'serviceWorker' in navigator) {
  navigator.serviceWorker.addEventListener('message', (ev) => {
    const type = ev.data?.type
    if (type !== 'cc-push-ring' && type !== 'cc-push-click') return
    // Con puerto: el service worker pregunta qué enseñar y espera la respuesta.
    const port = type === 'cc-push-ring' ? ev.ports[0] : null
    const generic = (/** @type {unknown} */ e) => { console.warn('[cc-messenger] ring notice:', /** @type {Error} */ (e)?.message || e); port?.postMessage({}) }
    // ¿Es de esta cuenta? Si es de otra de este navegador, se dice; su cola no se baja desde aquí.
    noteRingFor(type === 'cc-push-ring' ? ev.data.payload?.account : ev.data.account)
      .then(async (other) => {
        // La marca de otra cuenta no se puede abrir con esta: aviso genérico.
        if (port) {
          if (other) port.postMessage({})
          else import('./services/ringNotice.js').then((n) => n.ringNotice(ev.data.payload.sealed)).then((a) => port.postMessage(a), generic)
        }
        if (other || type !== 'cc-push-ring') return
        const m = await import('./stores/connectionStore.js')
        await m.useConnectionStore().identifyWithVault()
      })
      .catch((e) => console.warn('[cc-messenger] ring:', e?.message || e))
  })
}
