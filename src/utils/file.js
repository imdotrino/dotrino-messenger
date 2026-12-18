// Un archivo para mandar por el chat: foto, PDF, lo que sea. VA TAL CUAL: el contenido del
// usuario no se toca (dueño, 2026-10-15). Ni se reduce, ni se recomprime, ni se le quitan
// los metadatos: lo que lleve dentro es decisión de quien lo manda.
//
// El tamaño lo resuelve el transporte (`@dotrino/proxy-client` ≥ 0.34.0), que lo parte y
// tiene un tope por camino. Aquí solo se traducen esos topes a bytes de archivo para
// decírselos a la persona ANTES de intentarlo.
//
// Y VIAJA COMO BYTES (`@dotrino/proxy-client` ≥ 0.35.0): `data` es un `Uint8Array`, y el
// pilar lo manda sin base64. Antes ocupaba 1,78 veces el archivo en el cable. El base64 solo
// queda para guardarlo en el almacén, que guarda JSON.
import { QUEUE_MAX_BYTES, RELAY_MAX_BYTES } from '@dotrino/proxy-client'

/**
 * @param {Uint8Array} bytes
 * @returns {string} base64 estándar
 */
export const toBase64 = (bytes) => {
  let s = ''
  for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode.apply(null, /** @type {number[]} */ (/** @type {unknown} */ (bytes.subarray(i, i + 0x8000))))
  return btoa(s)
}

/**
 * @param {string} b64 base64 estándar
 * @returns {Uint8Array | null} null si no es base64
 */
export const fromBase64 = (b64) => {
  let bin
  try { bin = atob(b64) } catch { return null }
  const out = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i)
  return out
}

/** Lo que se pinta dentro del chat: mapa de bits. Nada de SVG, que es un documento con scripts. */
export const INLINE_IMAGE = /^image\/(png|jpeg|gif|webp|avif|bmp)$/

/**
 * Lo que se reproduce dentro del chat (dueño, 2026-12-04: vistas previas de audio y vídeo). Un
 * `<audio>`/`<video>` no ejecuta nada de lo que lleva el archivo; si el navegador no sabe abrir
 * el formato, el reproductor lo dice y queda el botón de descargar.
 */
export const INLINE_AUDIO = /^audio\/[a-z0-9.+-]+$/
export const INLINE_VIDEO = /^video\/[a-z0-9.+-]+$/

/**
 * Un data URI como URL de un Blob: el reproductor puede ir a cualquier punto sin tener todo el
 * base64 en un atributo. Quien la pide la libera (`URL.revokeObjectURL`).
 * @param {string} dataUri
 * @returns {string}
 */
export function blobUrlOf (dataUri) {
  const comma = dataUri.indexOf(',')
  const mime = dataUri.slice(5, dataUri.indexOf(';'))
  const bin = atob(dataUri.slice(comma + 1))
  const bytes = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
  return URL.createObjectURL(new Blob([bytes], { type: mime }))
}

// Lo que va alrededor del archivo en el mensaje (nombre, tipo, pie de foto), para comparar con
// los topes del pilar, que se miden sobre el mensaje entero.
const AROUND = 4096

/** Por dónde va un contacto (lo que dice `routeOf` del pilar). */
/** @typedef {'socket'|'direct'|'turn'|'webrtc'|'proxy'|'offline'} Route */

/**
 * El tope, en bytes de archivo, de cada camino. `null` = sin tope.
 * @type {Record<Route, number|null>}
 */
export const LIMITS = {
  socket: null,
  direct: null,
  turn: null,
  webrtc: null,
  proxy: RELAY_MAX_BYTES - AROUND,
  offline: QUEUE_MAX_BYTES - AROUND
}

/**
 * ¿Cabe un archivo de `bytes` por este camino? Un camino que no está en LIMITS no tiene tope.
 * @param {number} bytes
 * @param {string} route
 * @returns {boolean}
 */
export const fitsRoute = (bytes, route) => {
  const max = LIMITS[/** @type {Route} */ (route)]
  return max == null || bytes <= max
}

/**
 * Un nombre que se puede enseñar y usar para guardar: sin rutas ni caracteres de control.
 * @param {unknown} name
 * @returns {string}
 */
export function cleanName (name) {
  const base = String(name || '').split(/[\\/]/).pop() || ''
  // eslint-disable-next-line no-control-regex
  const n = base.replace(/[\u0000-\u001f\u007f]/g, '').trim().slice(0, 200)
  return n || 'archivo'
}

/**
 * @param {number} bytes
 * @returns {string}
 */
export const humanSize = (bytes) => {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`
  return `${(bytes / 1048576).toFixed(bytes < 10 * 1048576 ? 1 : 0)} MB`
}

/**
 * @param {File} file
 * @returns {Promise<import('../types').ChatFile>}
 */
export async function readFile (file) {
  const bytes = new Uint8Array(await file.arrayBuffer())
  const mime = file.type || 'application/octet-stream'
  // Las medidas solo sirven para reservar el hueco de una foto. Leerlas no cambia nada.
  let w = 0
  let h = 0
  if (INLINE_IMAGE.test(mime)) {
    try { const bmp = await createImageBitmap(file); w = bmp.width; h = bmp.height; bmp.close?.() } catch (_) { /* sin medidas */ }
  }
  return { name: cleanName(file.name), mime, size: bytes.length, data: bytes, w, h }
}

/**
 * Lo que llega de otro lado: el archivo, o null si no es válido.
 * @param {unknown} raw
 * @returns {import('../types').ChatFile|null}
 */
export function validIncomingFile (raw) {
  if (!raw || typeof raw !== 'object') return null
  const f = /** @type {{ data?: unknown, mime?: unknown, name?: unknown, size?: unknown, w?: unknown, h?: unknown }} */ ({ ...raw })
  // Las apps nativas mandan los bytes en base64 (su transporte habla JSON): se aceptan igual.
  if (typeof f.data === 'string') f.data = fromBase64(f.data)
  if (!(f.data instanceof Uint8Array) || f.data.length === 0) return null
  const mime = typeof f.mime === 'string' && /^[a-z0-9.+-]+\/[a-z0-9.+-]+$/i.test(f.mime) ? f.mime.toLowerCase() : 'application/octet-stream'
  // ARCHIVO INCOMPLETO (dueño, 2026-12-18: «llegan archivos que no se abren, si están incompletos
  // debería mostrarlo»). Quien manda dice cuántos bytes tiene (`size`); si llegaron otros, se guarda
  // lo que llegó y el chat lo dice. Sin `size` (un emisor viejo) no hay con qué comparar.
  const declared = Number.isSafeInteger(f.size) && Number(f.size) > 0 ? Number(f.size) : 0
  return {
    name: cleanName(f.name),
    mime,
    size: f.data.length,
    data: f.data,
    w: Number(f.w) || 0,
    h: Number(f.h) || 0,
    ...(declared && declared !== f.data.length ? { of: declared } : {})
  }
}

/**
 * Un archivo recibido (data URI) como `File`, para compartirlo.
 * @param {string} dataUri
 * @param {string} name
 * @param {string} mime
 */
export function fileOf (dataUri, name, mime) {
  const bin = atob(dataUri.slice(dataUri.indexOf(',') + 1))
  const bytes = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
  return new File([bytes], cleanName(name), { type: mime || 'application/octet-stream' })
}

/** Si este navegador puede pasarle un archivo a otra app (Web Share con archivos). */
export function canShareFiles () {
  if (typeof navigator === 'undefined' || typeof navigator.canShare !== 'function') return false
  try { return navigator.canShare({ files: [new File([new Uint8Array(1)], 'a.txt', { type: 'text/plain' })] }) } catch { return false }
}

/**
 * Le pasa el archivo a otra app con el diálogo de compartir del sistema. Si la persona lo cierra
 * sin elegir (`AbortError`), no es un fallo.
 * @param {string} dataUri
 * @param {string} name
 * @param {string} mime
 */
export async function shareFile (dataUri, name, mime) {
  try { await navigator.share({ files: [fileOf(dataUri, name, mime)] }) }
  catch (e) { if (/** @type {Error} */ (e).name !== 'AbortError') throw e }
}

/**
 * Guardar un archivo recibido. Se descarga SIEMPRE como binario, nunca se abre aquí: un HTML
 * o un SVG abierto dentro de la app correría con sus permisos.
 * @param {string} dataUri
 * @param {string} name
 */
export function downloadFile (dataUri, name) {
  const b64 = dataUri.slice(dataUri.indexOf(',') + 1)
  const bin = atob(b64)
  const bytes = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
  const url = URL.createObjectURL(new Blob([bytes], { type: 'application/octet-stream' }))
  const a = document.createElement('a')
  a.href = url
  a.download = cleanName(name)
  document.body.appendChild(a)
  a.click()
  a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 30000)
}
