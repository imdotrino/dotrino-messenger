import { test, expect } from '@playwright/test'

/**
 * Los chats de WhatsApp en la pantalla: un hilo por persona dentro de un aparato mío, en su
 * sección, con su nombre, y sin confundirse con el hilo del propio aparato. El viaje del mensaje
 * (sellado, acta, proxio) lo prueba dotrino-test (`npm run smoke:whatsapp`).
 *
 *   SITE_URL=http://localhost:4173 npx playwright test tests/chats.spec.js
 */
const SITE = process.env.SITE_URL || 'https://messenger.dotrino.com'

test('each person who writes through the WhatsApp agent has a chat', async ({ page }) => {
  await page.addInitScript(() => {
    for (const id of ['profile', 'token', 'add', 'share', 'contacts', 'compose']) localStorage.setItem(`messenger.tutorial:seen:${id}`, '1')
  })
  await page.goto(SITE, { waitUntil: 'domcontentloaded' })
  const nick = page.getByTestId('nickname-input')
  await nick.waitFor({ timeout: 45_000 })
  await nick.fill('Dueño')
  await page.getByTestId('nickname-submit').click()
  await page.getByTestId('my-code').waitFor({ timeout: 45_000 })
  await page.evaluate(() => {
    const pinia = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia
    const store = pinia._s.get('threads')
    const pub = 'agent-public-key'
    store.ownDevices = [{ pub, encPub: 'x', label: 'whatsapp' }]
    const at = Date.now()
    store.threads = {
      ...store.threads,
      [pub + '#wa:1']: [
        { id: 'a', dir: 'in', rx: at, ts: at, text: 'Hola, ¿qué es Dotrino?', chat: 'Ana · +593990000001' },
        { id: 'b', dir: 'in', rx: at + 1, ts: at + 1, text: 'Soy el asistente', from: '🤖 Asistente', chat: 'Ana · +593990000001' }
      ],
      [pub + '#wa:2']: [{ id: 'c', dir: 'in', rx: at + 2, ts: at + 2, text: 'Buenas', chat: 'Luis · +593990000002' }]
    }
  })
  await expect(page.getByTestId('chats-title')).toBeVisible()
  await expect(page.getByTestId('chat-item')).toHaveCount(2)
  await expect(page.getByTestId('own-device-item')).toHaveCount(0)
  // Sin leer: el círculo con el número en cada chat, y el de ESTA cuenta en el selector.
  const row = (name) => page.getByTestId('chat-item').filter({ hasText: name })
  await expect(row('Ana').locator('.unread')).toHaveText('2')
  await expect(row('Luis').locator('.unread')).toHaveText('1')
  await page.getByTestId('my-profile').click()
  await expect(page.getByTestId('profile-waiting')).toBeVisible()
  await expect(page.getByTestId('wait-dot')).toBeHidden()   // en el avatar, solo lo de OTRA cuenta
  if (process.env.SHOT) await page.screenshot({ path: process.env.SHOT.replace('.png', '-menu.png') })
  await page.getByTestId('my-profile').click()
  await row('Ana').click()
  await expect(page.getByText('🤖 Asistente')).toBeVisible()
  await expect(page.getByTestId('composer-input')).toBeEnabled()
  if (process.env.SHOT) await page.screenshot({ path: process.env.SHOT })
})
