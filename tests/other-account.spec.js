import { test, expect, chromium } from '@playwright/test'

/**
 * EL AVISO DE OTRA CUENTA (dueño, 2026-12-11). Un navegador con dos cuentas recibe un aviso de la
 * que NO está abierta: el messenger lo dice con su nombre y ofrece cambiar. Si es de la abierta, o
 * de una que este navegador no tiene, no enseña nada. Y no cambia de cuenta por su cuenta.
 *
 *   SITE_URL=http://localhost:4173 npx playwright test tests/other-account.spec.js
 */
const SITE = process.env.SITE_URL || 'https://messenger.dotrino.com'
const OTHER = { id: 'pdeadbee', name: 'La otra', pubkey: '{"kty":"EC"}' }

const open = async (page, hash = '') => {
  await page.goto('about:blank')
  await page.goto(SITE + '/' + hash)
  await expect.poll(() => page.evaluate(() => localStorage.getItem('messenger_account_v1')), { timeout: 45_000 }).toBeTruthy()
  return page.evaluate(() => localStorage.getItem('messenger_account_v1'))
}
const vault = (page) => page.frames().find((f) => f.url().startsWith('https://id.dotrino.com'))
const ring = (page, account) => page.evaluate((a) => navigator.serviceWorker.dispatchEvent(
  new MessageEvent('message', { data: { type: 'cc-push-ring', payload: { type: 'ring', account: a } } })), account)

test('un aviso de otra cuenta se dice, y la cuenta abierta no cambia sola', async () => {
  test.setTimeout(120_000)
  const browser = await chromium.launch()
  const page = await (await browser.newContext()).newPage()
  const mine = await open(page)
  await page.getByTestId('nickname-input').fill('Ana')
  await page.getByTestId('nickname-submit').click()
  await page.getByTestId('my-code').waitFor({ timeout: 45_000 })
  await vault(page).evaluate((o) => {
    const k = 'dotrino.identity.profiles'
    localStorage.setItem(k, JSON.stringify([...JSON.parse(localStorage.getItem(k)), o]))
  }, OTHER)
  const note = page.getByTestId('other-account-note')

  await ring(page, mine)
  await ring(page, 'pffffffff')
  await page.waitForTimeout(1500)
  await expect(note).toHaveCount(0)

  await ring(page, OTHER.id)
  await expect(note).toContainText(OTHER.name)
  // EL CÍRCULO (dueño, 2026-12-11): en el avatar y en ESA cuenta del selector, no en la abierta.
  const dot = page.getByTestId('wait-dot')
  await expect(dot).toBeVisible()
  const menu = async () => {
    await page.getByTestId('my-profile').click()
    await expect(page.locator(`[data-profile="${OTHER.id}"]`).getByTestId('profile-waiting')).toBeVisible()
    await expect(page.locator(`[data-profile="${mine}"]`).getByTestId('profile-waiting')).toBeHidden()
  }
  await menu()
  if (process.env.SHOT) await page.screenshot({ path: process.env.SHOT.replace('.png', '-other.png') })
  // Sigue ahí al volver a abrir, sin ningún aviso nuevo.
  await open(page)
  await expect(dot).toBeVisible({ timeout: 45_000 })
  await menu()
  expect(await vault(page).evaluate(() => localStorage.getItem('dotrino.identity.current'))).toBe(mine)

  // Abierta desde el aviso, sin ninguna ventana antes: lo mismo, y el enlace se limpia.
  expect(await open(page, '#account=' + OTHER.id)).toBe(mine)
  await expect(note).toContainText(OTHER.name, { timeout: 45_000 })
  expect(new URL(page.url()).hash).toBe('')
  await browser.close()
})
