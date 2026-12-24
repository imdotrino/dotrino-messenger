/**
 * QUÉ ENSEÑAR CUANDO SUENA EL TIMBRE Y LA VENTANA ESTÁ ESCONDIDA. El service worker no puede abrir la
 * marca (la llave vive en el iframe de identidad): se la pasa a la ventana con un puerto y espera 3 s.
 * Se contesta `{ show: null }` (nada), `{ show: {…} }` (eso) o `{}` (el aviso genérico).
 */
import { t } from '../i18n'
import { getFriends } from './friends'

/**
 * @param {string} sealed
 * @returns {Promise<{ show?: { title: string, body: string } | null }>}
 */
export async function ringNotice (sealed) {
  const reading = await getFriends().readRing(sealed)
  switch (reading.kind) {
    case 'silent':
    case 'seen': return { show: null }
    case 'request': return { show: { title: 'Dotrino', body: t.value.native.pushRequest } }
    case 'message': {
      // Lo que ya está leído aquí no se vuelve a avisar.
      const { useThreadsStore } = await import('../stores/threadsStore.js')
      const read = Object.values(useThreadsStore().threads).some((list) => list.some((e) => e.id === reading.message && e._read))
      return read ? { show: null } : { show: { title: reading.name || 'Dotrino', body: t.value.incoming.newMessage } }
    }
    default: return {}
  }
}
