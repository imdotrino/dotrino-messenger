// Formas de datos del messenger. Solo tipos: no hay código que importar.

import type { SignedRating } from '@dotrino/identity'

/** Descripción de un archivo de un mensaje (los bytes van aparte, en `file:<contacto>`). */
export interface FileMeta {
  name: string
  mime: string
  size: number
  w: number
  h: number
  /** ARCHIVO INCOMPLETO: el tamaño que dijo quien lo mandó, cuando llegaron menos bytes (`size`) */
  of?: number
}

/** Un archivo con sus bytes, listo para mandar o recién llegado. */
export interface ChatFile extends FileMeta {
  data: Uint8Array
}

/** Por qué un mensaje todavía no salió: el contacto conectado, canal directo o que se actualice. */
export type Waits = 'online' | 'direct' | 'version'

/** Una entrada del hilo de un contacto (en memoria, en el espejo local y en el almacén). */
export interface ThreadEntry {
  id: string
  dir: 'in' | 'out'
  text: string
  ts: number
  /** cuándo llegó a este aparato (lo recibido): la lista se ordena por esto */
  rx?: number
  /** enviado, sin acuse todavía */
  pending?: boolean
  file?: FileMeta
  waits?: Waits | null
  /** llegó por la cola offline del proxio */
  queued?: boolean
  queuedAt?: number | null
  _read?: boolean
  /** el mensaje al que contesta («Responder») */
  re?: string
  /** de dónde viene: el título de una consola de mi PC */
  from?: string
  /** el título del chat, en los hilos de una persona que escribe por un aparato mío (utils/chat.js) */
  chat?: string
}

/** Hilos por pubkey del contacto. */
export type Threads = Record<string, ThreadEntry[]>

/** Un DM que todavía no salió (o que espera su acuse). */
export interface OutboxItem {
  pubkey: string
  entryId: string
  text: string
  ts: number
  file?: ChatFile
  re?: string
}

/** El aviso centrado de un mensaje o una solicitud que acaba de llegar. */
export interface IncomingNotice {
  id: string
  fromPubkey: string
  fromNickname: string
  text: string
  ts: number
  /** nombre del archivo, si el mensaje traía uno */
  file?: string | null
  request?: boolean
}

/** Un registro de la libreta (`@dotrino/profile/friends`), con lo que añade el messenger. */
export type Peer = import('@dotrino/profile/friends').Peer & {
  endorsements?: SignedRating[]
  /** un aparato de MI cuenta (el acta lo dice), no un amigo */
  own?: boolean
  /** el chat de una persona que escribe por un aparato mío (el agente de WhatsApp) */
  chat?: boolean
  firstSeen?: number
}

/** Lo que dice la reputación de alguien (computeDerivedRating). */
export interface DerivedRating {
  value: number | null
  source: 'mine' | 'derived' | null
  count: number
}

// --- Lo que llega por el cable, SIN validar: cada manejador comprueba lo que usa. ---

export interface HelloPayload { type: 'HELLO', nickname?: unknown, v?: unknown, card?: unknown }
export interface DmPayload { type: 'DM', text?: unknown, ts?: unknown, mid?: unknown, file?: unknown, re?: unknown, ctx?: { title?: unknown }, chat?: unknown }
export interface DmAckPayload { type: 'DM_ACK', id?: unknown }
export interface RatingQueryPayload { type: 'RATING_QUERY', queryId?: unknown, subject?: unknown }
export interface RatingReplyPayload { type: 'RATING_REPLY', queryId?: unknown, subject?: unknown, mine?: SignedRating | null, endorsements?: unknown }
/** Lo que mandé a un amigo desde otro aparato mío: entra en su chat como mío. */
export interface DmCopyPayload { type: 'DM_COPY', to?: unknown, mid?: unknown, text?: unknown, ts?: unknown, file?: unknown, re?: unknown, chat?: unknown }
/** Lo que leí en otro aparato mío: `to` es el hilo e `ids` sus mensajes. */
export interface DmReadPayload { type: 'DM_READ', to?: unknown, ids?: unknown }
/** Pedir el archivo de un mensaje a otro aparato (o al contacto de ese chat), y su respuesta. */
export interface FileAskPayload { type: 'FILE_ASK'; id: string }
export interface FileGivePayload { type: 'FILE_GIVE'; id: string; file: unknown }

export type WirePayload = HelloPayload | DmPayload | DmAckPayload | DmCopyPayload | DmReadPayload |RatingQueryPayload | RatingReplyPayload | FileAskPayload | FileGivePayload

/** Lo que el pilar del transporte dice de un mensaje entrante. */
export interface IncomingMeta {
  sealed?: boolean
  queued?: boolean
  queuedAt?: number | null
  [k: string]: unknown
}

/** Estado del almacén, para enseñarlo. */
export interface StoreStatus {
  open: boolean
  error: { code: string, message: string } | null
  vault: { state: string, [k: string]: unknown }
}
