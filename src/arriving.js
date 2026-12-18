// El texto de lo que está llegando a un chat (threadsStore.incoming): por dónde viene, cómo va, y
// si no llega, por qué (dueño, 2026-12-16: «una burbuja que explique qué pasa con el archivo, por
// qué no llega o cómo va llegando»). Lo usan la conversación (largo) y la lista (corto).

/**
 * @param {any} tr  t.transfer
 * @param {{ code?: string, status?: number }} x
 */
function why (tr, x) {
  if (x.code === 'mailbox-fetch-failed') {
    if (x.status === 404 || x.status === 410) return tr.why.gone
    if (x.status) return tr.why.status.replace('{status}', String(x.status))
    return tr.why['mailbox-failed']
  }
  return tr.why[x.code || ''] || tr.why.other.replace('{code}', x.code || '?')
}

/**
 * @param {any} t  el diccionario del idioma (t.value)
 * @param {{ got: number, of: number, via?: string, processing?: boolean, failed?: boolean, retrying?: boolean, code?: string, status?: number, asking?: number }} x
 * @param {'long' | 'short'} size
 */
export function arrivingText (t, x, size) {
  const tr = t.transfer
  const via = (x.via && tr.via[x.via]) || ''
  const pct = String(Math.floor((x.got || 0) * 100 / (x.of || 1)))
  const fill = (/** @type {string} */ s) => s.replace('{n}', String(x.asking || 0)).replace('{via}', via).replace('{pct}', pct).replace('{why}', why(tr, x)).replace(/\s+([:…,.])/g, '$1').replace(/\s{2,}/g, ' ')
  if (x.processing) return size === 'long' ? t.conv.processing : t.list.processing
  if (x.failed) {
    if (x.retrying) return fill(size === 'long' ? tr.retrying : tr.retryingShort)
    return fill(size === 'long' ? tr.failed : tr.failedShort)
  }
  // Dejaron de llegar partes y se piden las que faltan (proxy-client 0.82.0).
  if (x.asking) return fill(size === 'long' ? tr.asking : tr.askingShort)
  return fill(size === 'long' ? tr.coming : tr.comingShort)
}
