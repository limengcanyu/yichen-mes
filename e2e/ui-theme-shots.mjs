// 逐页打磨·列宽测量脚本：横向溢出 / 操作按钮换行 / 时间截断
// 仓库根执行 node e2e/ui-theme-shots.mjs
import { chromium } from 'playwright-core'
import fs from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const token = fs.readFileSync('/tmp/mes.token', 'utf8').trim()
const out = new URL('./ui-shots/', import.meta.url).pathname

const target = process.env.ROUTE || '/execution/issues'
const shotName = process.env.NAME || 'fit'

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

await page.goto(BASE + target, { waitUntil: 'networkidle' })
await page.waitForSelector('.el-table', { timeout: 15000 }).catch(() => {})
await page.waitForTimeout(1200)
console.log('URL=', page.url())
console.log('BODY=', (await page.locator('body').innerText().catch(() => '')).slice(0, 120).replace(/\n/g, ' | '))

const metrics = await page.evaluate(() => {
  const wrap = document.querySelector('.el-table__body-wrapper .el-scrollbar__wrap') ||
    document.querySelector('.el-table__body-wrapper')
  const tables = [...document.querySelectorAll('.el-table')].map(t => {
    const w = t.querySelector('.el-table__body-wrapper')
    return { scrollW: w?.scrollWidth, clientW: w?.clientWidth, overflowX: (w?.scrollWidth || 0) - (w?.clientWidth || 0) }
  })
  // 操作列按钮换行检测
  const actionCells = [...document.querySelectorAll('td.col-actions .cell')].slice(0, 5).map(c => {
    const btns = [...c.querySelectorAll('.el-button')]
    const tops = new Set(btns.map(b => Math.round(b.getBoundingClientRect().top)))
    return { buttons: btns.length, wrapped: tops.size > 1, text: c.innerText.replace(/\s+/g, ' ').trim() }
  })
  // 时间列截断检测（cell 内实际文本宽度 > 可用宽度）
  const timeCells = [...document.querySelectorAll('.el-table__body td .cell')]
    .filter(c => /^\d{4}-\d{2}-\d{2}[ ]\d{2}:\d{2}/.test(c.textContent.trim())).slice(0, 6)
    .map(c => ({ text: c.textContent.trim().slice(0, 19), truncated: c.scrollWidth > c.clientWidth + 1 }))
  return { wrap: wrap ? { scrollW: wrap.scrollWidth, clientW: wrap.clientWidth } : null, tables, actionCells, timeCells }
})

await page.screenshot({ path: out + shotName + '.png', fullPage: false })
console.log(JSON.stringify(metrics, null, 2))
console.log('ERRORS:', errors.length ? [...new Set(errors)].slice(0, 15).join(' | ') : 'none')
await browser.close()
