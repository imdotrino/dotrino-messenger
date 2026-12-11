/**
 * UN HILO POR PERSONA EN UN APARATO MÍO (dueño, 2026-12-11: «mejor que se cree un chat»). El agente
 * de WhatsApp es un aparato de la cuenta que habla por muchas personas: cada mensaje suyo dice de
 * cuál es (`chat: { id, title }`, @dotrino/remote-agent ≥ 0.56.0) y va a su propio hilo.
 *
 * La clave del hilo es `<llave del aparato>#<id del chat>`. La llave es un JWK o base64url, sin
 * «#»; el id puede llevarlo, así que se corta por el PRIMERO.
 */
const SEP = '#'

/** @param {string} pub @param {string} chatId */
export const chatKey = (pub, chatId) => pub + SEP + chatId

/** @param {string} key @returns {{ pub: string, chatId: string | null }} */
export const splitKey = (key) => {
  const i = key.indexOf(SEP)
  return i < 0 ? { pub: key, chatId: null } : { pub: key.slice(0, i), chatId: key.slice(i + 1) }
}

/** El `chat` de un mensaje, validado; null si no se entiende. @param {unknown} raw @returns {{ id: string, title: string } | null} */
export const readChat = (raw) => {
  const c = /** @type {{ id?: unknown, title?: unknown } | null} */ (raw)
  if (!c || typeof c !== 'object' || typeof c.id !== 'string' || !/^[\x21-\x7e]{1,64}$/.test(c.id)) return null
  const title = typeof c.title === 'string' ? c.title.replace(/[\u0000-\u001f\u007f]/g, '').trim().slice(0, 80) : ''
  return { id: c.id, title: title || c.id }
}
