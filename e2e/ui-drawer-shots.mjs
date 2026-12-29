// 抽屉/弹窗打磨截图：领料详情（顶/底）+ 新建抽屉
// 仓库根执行 node e2e/ui-drawer-shots.mjs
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

await page.goto(BASE + '/execution/issues', { waitUntil: 'networkidle' })
await page.waitForSelector('.el-table__row', { timeout: 15000 })
await page.waitForTimeout(800)

// 详情抽屉
await page.getByRole('button', { name: '详情' }).first().click()
const drawer = page.locator('.el-drawer').last()
await drawer.waitFor({ state: 'visible', timeout: 8000 })
await page.waitForTimeout(1200)
await page.screenshot({ path: out + 'h1-detail-top.png' })

// 抽屉滚到底（退料/报废记录）
await page.locator('.el-drawer__body').last().evaluate(el => el.scrollTo({ top: el.scrollHeight })).catch(() => {})
await page.waitForTimeout(700)
await page.screenshot({ path: out + 'h2-detail-bottom.png' })

// 退料弹窗
const retBtn = page.locator('.el-drawer').last().getByRole('button', { name: '退料', exact: true })
if (await retBtn.count()) {
  await retBtn.first().click()
  const dlg = page.locator('.el-dialog:visible').last()
  await dlg.waitFor({ state: 'visible', timeout: 8000 })
  await page.waitForTimeout(900)
  await page.screenshot({ path: out + 'h4-return-dialog.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)
}

// 关闭抽屉后打开新建
await page.keyboard.press('Escape')
await page.waitForTimeout(700)
await page.getByRole('button', { name: '新建领料单' }).first().click()
await page.waitForTimeout(1200)
await page.screenshot({ path: out + 'h3-create.png' })

console.log('ERRORS:', errors.length ? [...new Set(errors)].slice(0, 15).join(' | ') : 'none')
await browser.close()
