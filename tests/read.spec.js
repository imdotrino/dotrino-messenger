import { test, expect } from '@playwright/test'

/**
 * LEÍDO EN UN APARATO, LEÍDO EN LOS DEMÁS (dueño, 2026-12-24: avisos fantasma). Aquí, lo que hace el
 * messenger con `DM_READ`: a quién se lo manda, sin timbrar, y que solo valga de un aparato mío. Quién
 * escribió lo decide `@dotrino/profile/friends`, que aquí se sustituye; el proxio está cortado.
 *
 * Contra el servidor de DESARROLLO: importa el módulo de la app para sustituirlo.
 *   npx vite --port 4179 & SITE_URL=http://localhost:4179 npx playwright test tests/read.spec.js
 */
const SITE = process.env.SITE_URL || ''

test('what is read on one of my devices is read on the others, and nobody else can say so', async ({ page }) => {
  test.skip(!/^http:\/\/localhost/.test(SITE), 'needs the development server')
  await page.routeWebSocket(/.*proxy.*dotrino\.com.*/, () => {})
  await page.goto(SITE, { waitUntil: 'domcontentloaded' })
  await page.waitForFunction(() => document.querySelector('#app')?.__vue_app__?.config.globalProperties.$pinia?._s.get('threads'), null, { timeout: 45_000 })
  const r = await page.evaluate(async () => {
    const friends = (await import('/src/services/friends.js')).getFriends()
    const sent = []
    friends.sendOwn = async (pub, payload, opts) => { sent.push({ pub, payload, opts }) }
    const store = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('threads')
    const pc = { pub: 'pc-key', encPub: 'x', label: 'PC' }
    store.ownDevices = [pc]
    store.threads = { ana: [
      { id: 'm1', dir: 'in', ts: 1, text: 'uno' }, { id: 'm2', dir: 'in', ts: 2, text: 'dos' }, { id: 'o1', dir: 'out', ts: 3, text: 'mío' }
    ] }
    const read = () => store.threads.ana.filter(e => e._read).map(e => e.id)
    const payload = { type: 'DM_READ', to: 'ana', ids: ['m1'] }
    const out = {}
    friends.receive = async () => ({ handled: false, who: { pubkey: 'ana', contact: { publickey: 'ana', nickname: 'Ana' } } })
    await store.handleIncoming('T1', payload)
    out.fromContact = read()
    friends.receive = async () => ({ handled: false, who: { pubkey: pc.pub, own: pc } })
    await store.handleIncoming('T2', payload)
    out.fromMyPc = read()
    out.toldBack = sent.length
    await store.markThreadRead('ana')
    out.here = read()
    out.sent = JSON.parse(JSON.stringify(sent))
    return out
  })
  expect(r.fromContact).toEqual([])
  expect(r.fromMyPc).toEqual(['m1'])
  expect(r.toldBack).toBe(0)   // lo que me dicen no se rebota
  expect(r.here).toEqual(['m1', 'm2'])
  expect(r.sent).toEqual([{ pub: 'pc-key', payload: { type: 'DM_READ', to: 'ana', ids: ['m2'] }, opts: { quiet: true } }])
})
