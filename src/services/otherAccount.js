/**
 * MENSAJES PARA OTRA CUENTA DE ESTE NAVEGADOR.
 *
 * El aviso dice de qué cuenta es (`account`, el id local del perfil que se dio al suscribirse). Si
 * no es la que está abierta, aquí se ENSEÑA y se ofrece cambiar; no se cambia sola: en el navegador
 * la cuenta activa es la misma para todas las apps de Dotrino, y la de las demás no la mueve un
 * aviso del messenger (dueño, 2026-12-11: «ojo con la separación de perfiles por servicios»). En
 * iOS y Android sí se abre directamente, porque ahí la abre solo el messenger.
 */
import { ref } from 'vue'
import { waitingAccounts, setAccountWaiting } from '@dotrino/proxy-client'
import { getIdentity } from './identity'
import { accountId } from './account'

/** La cuenta con mensajes esperando, si no es esta. @type {import('vue').Ref<{ id: string, name: string }|null>} */
export const waitingAccount = ref(null)

/**
 * LAS CUENTAS CON ALGO SIN LEER, para el círculo del selector de la barra (dueño, 2026-12-11). Las
 * apunta el timbre (el service worker, aunque no haya ventana) y cada cuenta al dejarla; aquí se
 * leen, y la abierta dice lo suyo. @type {import('vue').Ref<string[]>}
 */
export const waiting = ref([])

export async function refreshWaiting () { waiting.value = await waitingAccounts() }

/** ¿Le queda algo sin leer a la cuenta abierta? @param {boolean} unread */
export async function noteMine (unread) {
  const me = accountId()
  if (!me) return
  await setAccountWaiting(me, unread)
  await refreshWaiting()
}

/**
 * Apunta que hay algo para `id`. Devuelve true si es de OTRA cuenta de este navegador.
 * @param {string|null|undefined} id
 * @returns {Promise<boolean>}
 */
export async function noteRingFor (id) {
  if (!id || id === accountId()) return false
  const identity = await getIdentity()
  const entry = (await identity?.listProfiles?.())?.find((p) => p.id === id)
  if (!entry) return true   // una cuenta que este navegador ya no tiene: no hay nada que ofrecer
  await setAccountWaiting(id, true)
  await refreshWaiting()
  waitingAccount.value = { id, name: entry.name || id }
  return true
}

/** Lo pide la persona: se cambia de cuenta (en todo el navegador) y la app arranca con ella. */
export async function openWaitingAccount () {
  const w = waitingAccount.value
  if (!w) return
  const identity = await getIdentity()
  if (!identity) throw new Error('identity vault not available')
  await identity.switchProfile(w.id)
  location.reload()
}

/** `#account=<id>`: con lo que el aviso abre la app cuando no había ninguna ventana. */
export function takeAccountFromHash () {
  const m = (location.hash || '').match(/^#account=([A-Za-z0-9_-]{1,64})$/)
  if (!m) return null
  history.replaceState(history.state, '', location.pathname + location.search)
  return m[1]
}
