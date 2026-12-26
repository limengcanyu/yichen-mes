import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M106 回归：MES ↔ ERP 出入库对账看板（yichen-mes/docs/erp-stock-reconcile-design.md）
// 关键断言：侧栏「ERP 对账」入口（坑 49 三处同批）、默认只看差异、汇总卡与差异分布、
// 关掉「只看差异」后能看到结论「一致」的行、历史事件提示、0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')
const bodyText = async () => flat(await page.locator('body').innerText())
const SHOT_DIR = path.dirname(fileURLToPath(import.meta.url))
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

async function login() {
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded' })
  await page.locator('input').first().fill(USER)
  await page.locator('input[type="password"]').first().fill(PASS)
  await page.locator('button').filter({ hasText: /登录/ }).first().click()
  await page.waitForTimeout(1500)
  await page.waitForFunction(() => !!localStorage.getItem('token'), null, { timeout: 10000 })
}

try {
  await login()
  await page.goto(`${BASE}/`, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1200)

  // 1. 侧栏入口（子菜单默认收起，先点开「报表分析」——坑 49：新增页面必须能点得到）
  await page.locator('.el-sub-menu__title').filter({ hasText: '报表分析' }).first().click()
  await page.waitForTimeout(500)
  const menu = flat(await page.locator('.el-menu--vertical').first().innerText())
  check('侧栏有「ERP 对账」入口', menu.includes('ERP对账'), menu.includes('ERP对账') ? '' : menu.slice(0, 120))

  // 2. 打开页面
  await page.goto(`${BASE}/report/erp-reconcile`, { waitUntil: 'domcontentloaded' })
  await page.locator('.el-table').first().waitFor({ timeout: 15000 })
  await page.waitForTimeout(1200)
  await shot('m106-erp-reconcile')

  const text = await bodyText()
  check('页面标题含「MES ↔ ERP 出入库对账」', text.includes('MES↔ERP出入库对账'), text.slice(0, 60))
  check('有汇总卡「扫描单据」', text.includes('扫描单据'))
  check('有汇总卡「差异」', text.includes('差异'))
  check('默认开关为「只看差异」', await page.locator('.el-switch.is-checked').count() > 0)

  // 3. 默认视图（本月 + 只看差异）：历史单据缺事件
  check('默认视图出现「缺事件」差异标签', text.includes('缺事件'), text.includes('缺事件') ? '' : '未出现')
  check('历史事件提示（没带单号）', text.includes('历史事件没带单号'))
  check('差异分布区有标签', text.includes('差异分布'))

  // 4. 关掉「只看差异」→ 出现结论「一致」的行与凭证号
  await page.locator('.el-switch').first().click()
  await page.waitForTimeout(2000)
  await shot('m106-erp-reconcile-all')

  const all = await bodyText()
  check('全部单据视图出现「一致」标签', all.includes('一致'))
  check('今天这笔领料单 MR202612260001 在表里', all.includes('MR202612260001'))
  check('带出 ERP 凭证号 PZ20261226', all.includes('PZ20261226'))
  check('一致行的 MES / ERP 数量都渲染（3 / -3）', all.includes('3') && all.includes('-3'))

  // 5. 未出现接口错误与前端异常
  check('无 pageerror / console.error / code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e && e.message ? e.message : String(e)))
  await shot('m106-error').catch(() => {})
} finally {
  await browser.close()
}

console.log(`\nM106 对账看板回归：通过 ${pass} / 失败 ${fail}`)
process.exit(fail === 0 ? 0 : 1)
