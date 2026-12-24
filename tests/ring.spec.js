import { test, expect, chromium } from '@playwright/test'

/**
 * LA MARCA DEL TIMBRE (dueño, 2026-12-24: avisos fantasma), de punta a punta: un mensaje sale con su
 * marca, los acuses y la aceptación de un amigo salen sin timbrar, y la ventana que el service worker
 * pregunta contesta qué enseñar.
 *
 *   SITE_URL=http://localhost:4187 npx playwright test tests/ring.spec.js
 */
const SITE = process.env.SITE_URL || 'https://messenger.dotrino.com'
const WAIT = 45_000
const runTag = Math.random().toString(36).slice(2, 6).toUpperCase()

async function open (friend) {
  const page = await friend.context.newPage()
  page.on('websocket', (ws) => ws.on('framesent', ({ payload }) => {
    if (typeof payload !== 'string') return
    let m
    try { m = JSON.parse(payload) } catch { return }
    // Lo efímero (el saludo del transporte) no se encola ni timbra.
    if (m.to_publickey && !m.ephemeral) friend.sent.push(m)
  }))
  await page.goto(SITE, { waitUntil: 'domcontentloaded' })
  friend.page = page
}

async function enter (browser, nickname) {
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } })
  await context.addInitScript(() => {
    for (const id of ['profile', 'token', 'add', 'share', 'contacts', 'compose']) {
      try { localStorage.setItem(`messenger.tutorial:seen:${id}`, '1') } catch (_) {}
    }
  })
  // El mismo proxio en cada apertura: la cola no sigue a quien cambia de nodo (es del proxio, no de la marca).
  await context.addInitScript(() => { try { localStorage.setItem('messenger_proxy_url', 'wss://proxy.dotrino.com') } catch (_) {} })
  const friend = { context, sent: [], page: null }
  await open(friend)
  await friend.page.getByTestId('nickname-input').fill(nickname)
  await friend.page.getByTestId('nickname-submit').click()
  return friend
}

/** Lo que hace el service worker con la ventana escondida: pregunta por un puerto. */
const askWindow = (page, sealed) => page.evaluate((sealed) => new Promise((resolve, reject) => {
  const { port1, port2 } = new MessageChannel()
  port1.onmessage = (e) => resolve(e.data)
  setTimeout(() => reject(new Error('the window did not answer in 3 s')), 3000)
  navigator.serviceWorker.dispatchEvent(new MessageEvent('message', { data: { type: 'cc-push-ring', payload: { sealed } }, ports: [port2] }))
}), sealed)

test('el mensaje lleva marca, y ni el acuse ni aceptar un amigo timbran', async () => {
  test.setTimeout(240_000)
  const browser = await chromium.launch()
  const ana = await enter(browser, `Ana${runTag}`)
  const beto = await enter(browser, `Beto${runTag}`)
  try {
    const chip = ana.page.getByTestId('my-code')
    await expect.poll(async () => (await chip.textContent()).trim(), { timeout: WAIT }).toMatch(/^[1-9ACDEFHJKMNOPQRTUVWXY]{6}$/)
    await beto.page.getByTestId('add-contact').click()
    await beto.page.getByTestId('code-input').fill((await chip.textContent()).trim())
    await beto.page.getByTestId('send-hello').click()
    const accept = ana.page.getByTestId('accept-request').first()
    await accept.waitFor({ timeout: WAIT })

    // Quien pidió la amistad cierra la app antes de que se la acepten.
    await beto.page.close()
    ana.sent.length = 0
    await accept.click()
    await expect(ana.page.getByTestId('contact-item')).toHaveCount(1, { timeout: WAIT })
    await expect.poll(() => ana.sent.length, { timeout: WAIT }).toBeGreaterThan(0)
    await ana.page.waitForTimeout(3000)
    expect(ana.sent.filter((m) => !m.quiet), 'accepting rings nobody').toEqual([])
    expect(ana.sent.filter((m) => m.ring)).toEqual([])
    await ana.page.close()

    // Al abrir la app la ve.
    await open(beto)
    await expect(beto.page.getByTestId('contact-item')).toContainText(`Ana${runTag}`, { timeout: WAIT })

    // Un mensaje a Ana, que está desconectada: sale con marca.
    await beto.page.getByTestId('contact-item').first().click()
    beto.sent.length = 0
    const text = `marked ${runTag}`
    await beto.page.getByTestId('composer-input').fill(text)
    await beto.page.getByTestId('send-message').click()
    await expect.poll(() => beto.sent.filter((m) => m.ring).length, { timeout: WAIT }).toBeGreaterThan(0)
    const marked = beto.sent.find((m) => m.ring)
    expect(marked.quiet).toBeFalsy()
    const sealed = JSON.stringify(marked.ring)

    // Con Beto fuera, el acuse de Ana sale por su llave, hacia la cola: el caso que timbraba.
    await beto.page.waitForTimeout(3000)
    await beto.page.close()

    // Ana abre la app sin abrir el chat: la ventana dice de quién es; el acuse no timbra.
    ana.sent.length = 0
    await open(ana)
    await expect(ana.page.getByTestId('contact-item')).toHaveCount(1, { timeout: WAIT })
    await expect.poll(() => ana.sent.length, { timeout: WAIT }).toBeGreaterThan(0)
    await expect.poll(async () => askWindow(ana.page, sealed), { timeout: WAIT })
      .toEqual({ show: { title: `Beto${runTag}`, body: 'Mensaje nuevo' } })
    await ana.page.getByTestId('contact-item').first().click()
    await expect(ana.page.getByTestId('msg-in').filter({ hasText: text })).toBeVisible({ timeout: WAIT })
    // Ya leído: no se vuelve a avisar. Una marca que no se abre da el aviso genérico.
    await expect.poll(async () => askWindow(ana.page, sealed), { timeout: WAIT }).toEqual({ show: null })
    expect(await askWindow(ana.page, '{"wrap":{},"envelope":{}}')).toEqual({})
    await ana.page.waitForTimeout(3000)
    expect(ana.sent.filter((m) => !m.quiet), 'acks and syncing ring nobody').toEqual([])
  } finally {
    await browser.close()
  }
})
