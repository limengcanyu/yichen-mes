// 工单弹窗/抽屉打磨截图：工序任务抽屉（顶/底）+ 齐套检查（若有可下达单）
// 仓库根执行 node e2e/ui-wo-shots.mjs
import { chromium } from 'playwright-core'
import fs from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const token = fs.readFileSync('/tmp/mes.token', 'utf8').trim()
const out = new URL('./ui-shots/', import.meta.url).pathname

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox', '--disable-dev-shm-usage'] })
const errors = []
const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } })
await ctx.addInitScript(({ token }) => {
  localStorage.setItem('token', token)
  localStorage.setItem('realName', '系统管理员')
}, { token })
const page = await ctx.newPage()
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('response', async r => {
  if (r.url().includes('/api/') && r.status() === 200) {
    try { const j = await r.json(); if (j && j.code !== 0) errors.push(`api code=${j.code} ${j.message || ''}`) } catch { /* */ }
  }
})

await page.goto(BASE + '/execution/wo', { waitUntil: 'networkidle' })
await page.waitForSelector('.el-table__row', { timeout: 15000 })
await page.waitForTimeout(800)

// 工序抽屉
await page.getByRole('button', { name: '工序', exact: true }).first().click()
const drawer = page.locator('.el-drawer').last()
await drawer.waitFor({ state: 'visible', timeout: 8000 })
await page.waitForTimeout(1800)
await page.screenshot({ path: out + 'w1-tasks-top.png' })
const body = page.locator('.el-drawer__body').last()
await body.evaluate(el => el.scrollTo({ top: el.scrollHeight * 0.55 })).catch(() => {})
await page.waitForTimeout(700)
await page.screenshot({ path: out + 'w2-variance.png' })
await body.evaluate(el => el.scrollTo({ top: el.scrollHeight })).catch(() => {})
await page.waitForTimeout(700)
await page.screenshot({ path: out + 'w3-backflush.png' })
await page.keyboard.press('Escape')
await page.waitForTimeout(700)

// 齐套检查（仅 SCHEDULED 行有入口）
const checkBtn = page.getByRole('button', { name: /齐套/ }).first()
if (await checkBtn.count()) {
  await checkBtn.click()
  const dlg = page.locator('.el-dialog:visible').last()
  await dlg.waitFor({ state: 'visible', timeout: 8000 })
  await page.waitForTimeout(1500)
  await page.screenshot({ path: out + 'w4-check.png' })
} else {
  console.log('齐套入口：无 SCHEDULED 工单，跳过')
}

console.log('ERRORS:', errors.length ? [...new Set(errors)].slice(0, 15).join(' | ') : 'none')
await browser.close()
