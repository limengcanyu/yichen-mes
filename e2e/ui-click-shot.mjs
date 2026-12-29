// 通用弹层截图：打开列表页 -> 点第一个指定按钮 -> 截 drawer/dialog
// 仓库根执行：
//   ROUTE=/system/outbox BTN=详情 NAME=o1 KIND=drawer node e2e/ui-click-shot.mjs
//   BTN_EXACT=1 时按精确文本匹配（默认子串）
import { chromium } from 'playwright-core'
import fs from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const ROUTE = process.env.ROUTE
const BTN = process.env.BTN
const NAME = process.env.NAME || 'shot'
const KIND = process.env.KIND || 'drawer' // drawer | dialog
const token = fs.readFileSync('/tmp/mes.token', 'utf8').trim()
const out = new URL('./ui-shots/', import.meta.url).pathname

if (!ROUTE || !BTN) { console.error('需要 ROUTE 与 BTN'); process.exit(1) }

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

await page.goto(BASE + ROUTE, { waitUntil: 'networkidle' })
await page.waitForSelector('.el-table__row', { timeout: 15000 })
await page.waitForTimeout(800)

const btn = process.env.BTN_EXACT === '1'
  ? page.getByRole('button', { name: BTN, exact: true }).first()
  : page.getByRole('button', { name: new RegExp(BTN) }).first()
await btn.click({ timeout: 8000 })

const layer = KIND === 'dialog'
  ? page.locator('.el-dialog:visible').last()
  : page.locator('.el-drawer:visible').last()
await layer.waitFor({ state: 'visible', timeout: 8000 })
await page.waitForTimeout(1300)

if (process.env.MEASURE) {
  const box = await layer.locator(process.env.MEASURE).first().evaluate(el => {
    const r = el.getBoundingClientRect()
    return {
      rowWidth: Math.round(r.width),
      scrollWidth: el.scrollWidth,
      clientWidth: el.clientWidth,
      children: [...el.children].map(c => {
        const cr = c.getBoundingClientRect()
        return { cls: c.className, w: Math.round(cr.width), right: Math.round(cr.right) }
      }),
    }
  }).catch(e => ({ error: String(e) }))
  console.log('MEASURE', JSON.stringify(box))
}

await page.screenshot({ path: `${out}${NAME}.png` })

// 可选：弹层内再点一个按钮（如打开二级编辑表）
if (process.env.BTN2) {
  const b2 = layer.getByRole('button', { name: new RegExp(process.env.BTN2) }).first()
  if (await b2.count()) {
    await b2.click()
    await page.waitForTimeout(1200)
    await page.screenshot({ path: `${out}${NAME}-2.png` })
  }
}

console.log('ERRORS:', errors.length ? [...new Set(errors)].slice(0, 15).join(' | ') : 'none')
await browser.close()
