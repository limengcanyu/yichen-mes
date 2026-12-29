// 全路由只读 UI 巡检（不点击、不写数据）：
// 接口业务错(code!=0) / HTTP>=400 / pageerror / 可见错误 toast / 操作按钮换行 / 时间截断。
// 仓库根执行：node e2e/ui-route-audit.mjs
// 可选 ONLY=quality,report 按路由子串过滤；截图仅异常页 -> e2e/ui-shots/audit-*.png，报告 audit-report.json
import { chromium } from 'playwright-core'
import fs from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const token = fs.readFileSync('/tmp/mes.token', 'utf8').trim()
const out = new URL('./ui-shots/', import.meta.url).pathname
const routerSrc = fs.readFileSync(new URL('../yichen-mes-ui/src/router/index.ts', import.meta.url), 'utf8')

const routes = [...routerSrc.matchAll(/path:\s*'([^']+)'/g)]
  .map(m => m[1])
  .filter(p => p && !p.startsWith('/') && !p.includes(':') && p !== 'login' && p !== '')
  .filter((p, i, a) => a.indexOf(p) === i)
  .filter(p => !process.env.ONLY || p.includes(process.env.ONLY))

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox', '--disable-dev-shm-usage'] })
const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } })
await ctx.addInitScript(({ token }) => {
  localStorage.setItem('token', token)
  localStorage.setItem('realName', '系统管理员')
}, { token })
const page = await ctx.newPage()

const report = []
for (const route of routes) {
  const url = '/' + route
  const apiErrs = new Set()
  const httpErrs = new Set()
  const pageErrs = new Set()
  const onResp = async r => {
    if (!r.url().includes('/api/')) return
    if (r.status() >= 400) { httpErrs.add(`${r.status()} ${r.url().replace(BASE, '').slice(0, 90)}`); return }
    if (r.status() === 200) {
      try { const j = await r.json(); if (j && j.code !== 0) apiErrs.add(`code=${j.code} ${(j.message || '').slice(0, 60)}`) } catch { /* */ }
    }
  }
  const onErr = e => pageErrs.add(String(e.message || e).slice(0, 120))
  page.on('response', onResp)
  page.on('pageerror', onErr)

  let navErr = ''
  try {
    await page.goto(BASE + url, { waitUntil: 'domcontentloaded', timeout: 20000 })
    await page.waitForSelector('.el-table, .el-card, .el-empty, canvas', { timeout: 12000 }).catch(() => {})
    await page.waitForTimeout(1700)
  } catch (e) { navErr = String(e.message).split('\n')[0].slice(0, 120) }

  const m = await page.evaluate(() => {
    const wrap = document.querySelector('.el-table__body-wrapper')
    const rows = document.querySelectorAll('.el-table__body tbody tr').length
    const overflowX = wrap ? wrap.scrollWidth - wrap.clientWidth : 0
    // 任意多按钮单元格换行（不限 col-actions）
    let wrapped = 0; const wrapSamples = []
    for (const c of document.querySelectorAll('.el-table__body td .cell')) {
      const btns = [...c.querySelectorAll('.el-button')].filter(b => b.offsetParent !== null)
      if (btns.length >= 2) {
        const tops = new Set(btns.map(b => Math.round(b.getBoundingClientRect().top)))
        if (tops.size > 1) { wrapped++; if (wrapSamples.length < 2) wrapSamples.push(c.innerText.replace(/\s+/g, ' ').trim().slice(0, 40)) }
      }
    }
    // 时间文本截断
    let tcut = 0; const tcutSamples = []
    for (const c of document.querySelectorAll('.el-table__body td .cell')) {
      const t = c.textContent.trim()
      if (/^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}/.test(t) && c.scrollWidth > c.clientWidth + 1) {
        tcut++; if (tcutSamples.length < 2) tcutSamples.push(t.slice(0, 23))
      }
    }
    const toasts = [...document.querySelectorAll('.el-message--error')].map(e => e.innerText.trim().slice(0, 60))
    const denied = /无权限|权限不足|403/.test(document.body.innerText)
    return { rows, overflowX, wrapped, wrapSamples, tcut, tcutSamples, toasts: [...new Set(toasts)], denied }
  }).catch(() => ({}))

  const finalUrl = page.url().replace(BASE, '')
  const item = {
    route: url, finalUrl, navErr,
    rows: m.rows ?? 0, overflowX: m.overflowX ?? 0,
    wrapped: m.wrapped ?? 0, wrapSamples: m.wrapSamples || [],
    tcut: m.tcut ?? 0, tcutSamples: m.tcutSamples || [],
    toasts: m.toasts || [], denied: !!m.denied,
    apiErrs: [...apiErrs].slice(0, 6), httpErrs: [...httpErrs].slice(0, 6), pageErrs: [...pageErrs].slice(0, 4)
  }
  item.problem = !!(navErr || item.apiErrs.length || item.httpErrs.length || item.pageErrs.length ||
    item.toasts.length || item.wrapped || item.tcut)
  report.push(item)

  if (item.problem) {
    const safe = route.replace(/[\/]/g, '-')
    await page.screenshot({ path: `${out}audit-${safe}.png` }).catch(() => {})
  }
  const flag = item.problem ? '❌' : '✅'
  console.log(`${flag} ${url.padEnd(34)} rows=${String(item.rows).padStart(3)} ox=${String(item.overflowX).padStart(4)} wrap=${item.wrapped} tcut=${item.tcut}${item.denied ? ' DENIED' : ''}`)
  if (item.apiErrs.length) console.log('    api :', item.apiErrs.join(' | '))
  if (item.httpErrs.length) console.log('    http:', item.httpErrs.join(' | '))
  if (item.pageErrs.length) console.log('    page:', item.pageErrs.join(' | '))
  if (item.toasts.length) console.log('    toast:', item.toasts.join(' | '))
  if (item.wrapSamples.length) console.log('    wrap:', item.wrapSamples.join(' / '))
  if (item.tcutSamples.length) console.log('    tcut:', item.tcutSamples.join(' / '))
  if (navErr) console.log('    nav :', navErr)

  page.off('response', onResp)
  page.off('pageerror', onErr)
}

fs.writeFileSync(out + 'audit-report.json', JSON.stringify(report, null, 2))
const bad = report.filter(r => r.problem)
console.log(`\n==== ${report.length - bad.length}/${report.length} 页无异常；问题页 ${bad.length} ====`)
await browser.close()
process.exit(bad.length ? 1 : 0)
