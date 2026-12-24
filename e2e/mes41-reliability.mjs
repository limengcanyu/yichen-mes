import { chromium } from 'playwright-core'
import path from 'node:path'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M41 回归：设备可靠性报表（MTBF / MTTR / 维修成本 / 点检异常率）
// yichen-mes/docs/equipment-reliability-design.md
// 纯读报表，断言主线：侧栏入口 → 首屏默认区间自带 → 指定区间数值与手工算的对得上 →
// 合计是池化口径 → 设备筛选生效 → 可用性 <60% 标红 → 口径说明在读 → 0 pageerror / 0 code≠0。
// 造数（EQ-ACC-01/02 + 区间/维修单/备件/点检单）由真机验收时写库，本脚本只读。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'
const FROM = '2026-12-14'
const TO = '2026-12-20'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1680, height: 1100 } })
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
const rows = () => page.locator('.el-table__body-wrapper tbody tr')

const token = readFileSync(TOKEN_SRC, 'utf8').trim()

/** daterange 的两个输入框直接填值并回车 */
async function setRange(from, to) {
  const inputs = page.locator('.el-range-input')
  await inputs.nth(0).click()
  await inputs.nth(0).fill(from)
  await inputs.nth(1).fill(to)
  await inputs.nth(1).press('Enter')
  await page.waitForTimeout(1300)
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate(t => {
    localStorage.setItem('token', t)
    localStorage.setItem('realName', '系统管理员')
    localStorage.setItem('permissionCodes', JSON.stringify([
      'sys:manage', 'base:manage', 'base:factory', 'base:routing', 'base:bom', 'base:calendar', 'base:maint',
      'collector:device', 'collector:stop-reason', 'exe:manage', 'exe:workorder', 'exe:aps',
      'rpt:manage', 'rpt:oee', 'rpt:board', 'qua:manage', 'tra:manage'
    ]))
  }, token)

  // ---------------- 1. 侧栏入口 ----------------
  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
  const rptMenu = page.locator('.el-sub-menu__title', { hasText: '报表' }).first()
  if (await rptMenu.count()) {
    await rptMenu.click()
    await page.waitForTimeout(600)
  }
  check('侧栏有「设备可靠性」入口', (await page.locator('.el-menu-item', { hasText: '设备可靠性' }).count()) > 0)
  await shot('mes41-00-sidebar')

  // ---------------- 2. 首屏（坑 68：默认区间不能丢） ----------------
  await page.goto(BASE + '/report/equipment-reliability', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const first = await bodyText()
  check('标题与指标卡片齐全',
    first.includes('设备可靠性') && first.includes('有活动设备') && first.includes('MTTR') && first.includes('MTBF'))
  check('口径说明在读',
    first.includes('MTTR：停机区间时长') && first.includes('MTBF：运行分钟'))
  check('首屏就有数据表（默认近 30 天）', (await rows().count()) > 0, `rows=${await rows().count()}`)

  // ---------------- 3. 指定区间数值核对 ----------------
  await setRange(FROM, TO)
  const cell = async (code, idx) => flat(await rows().filter({ hasText: code }).first()
    .locator('td').nth(idx).innerText())

  check('区间内出现 EQ-ACC-01 与 EQ-ACC-02',
    (await rows().filter({ hasText: 'EQ-ACC-01' }).count()) === 1
    && (await rows().filter({ hasText: 'EQ-ACC-02' }).count()) === 1)
  check('EQ-ACC-01 可用性 12.5%（1260 ÷ 10080）', (await cell('EQ-ACC-01', 2)) === '12.5%', await cell('EQ-ACC-01', 2))
  check('EQ-ACC-01 故障次数 2', (await cell('EQ-ACC-01', 3)) === '2', await cell('EQ-ACC-01', 3))
  check('EQ-ACC-01 MTTR 90 分钟', (await cell('EQ-ACC-01', 4)) === '90', await cell('EQ-ACC-01', 4))
  check('EQ-ACC-01 MTBF 10.5 小时', (await cell('EQ-ACC-01', 5)) === '10.5', await cell('EQ-ACC-01', 5))
  check('EQ-ACC-01 平均修复 90 分钟', (await cell('EQ-ACC-01', 6)) === '90', await cell('EQ-ACC-01', 6))
  check('EQ-ACC-01 维修单 1 完成 / 0 未完', (await cell('EQ-ACC-01', 7)).includes('1/0'), await cell('EQ-ACC-01', 7))
  const cost = await cell('EQ-ACC-01', 8)
  check('EQ-ACC-01 备件成本 ¥200.00、其中故障 ¥200.00',
    cost.includes('¥200.00') && cost.includes('其中故障¥200.00'), cost)
  const chk = await cell('EQ-ACC-01', 9)
  check('EQ-ACC-01 点检 1 单、异常率 25.0%', chk.includes('1单') && chk.includes('25.0%'), chk)

  // 100 ÷ 10080 = 0.99%，页面固定 1 位小数 → 1.0%
  check('EQ-ACC-02 可用性 1.0%（100 ÷ 10080，固定 1 位小数）', (await cell('EQ-ACC-02', 2)) === '1.0%', await cell('EQ-ACC-02', 2))
  check('EQ-ACC-02 无故障 → MTTR / MTBF 都是 —',
    (await cell('EQ-ACC-02', 4)) === '—' && (await cell('EQ-ACC-02', 5)) === '—')
  check('可用性 <60% 的行标红', (await page.locator('.el-table__body-wrapper tr.row-bad').count()) >= 2)

  // ---------------- 4. 合计池化口径 ----------------
  const foot = flat(await page.locator('.el-table__footer').innerText())
  check('合计可用性 6.8%（1360 ÷ 20160，池化不是行平均）', foot.includes('6.8%'), foot.slice(0, 120))
  check('合计 MTBF 11.3 小时（1360 ÷ 60 ÷ 2）', foot.includes('11.3'), foot.slice(0, 160))
  check('合计备件成本 ¥200.00', foot.includes('¥200.00'), foot.slice(0, 200))
  await shot('mes41-01-range')

  // ---------------- 5. 设备筛选 ----------------
  await page.locator('.el-select').first().click()
  await page.waitForTimeout(500)
  const dropdown = page.locator('.el-select-dropdown').filter({ has: page.locator('.el-select-dropdown__item') })
  let picked = false
  for (let i = 0; i < await dropdown.count(); i++) {
    const d = dropdown.nth(i)
    const box = await d.boundingBox()
    if (!box || box.height < 10) continue
    const item = d.locator('.el-select-dropdown__item', { hasText: 'EQ-ACC-01' }).first()
    if (await item.count()) { await item.click(); picked = true; break }
  }
  check('设备下拉可选 EQ-ACC-01', picked)
  await page.waitForTimeout(1300)
  check('筛选后只剩 1 行', (await rows().count()) === 1, `rows=${await rows().count()}`)
  check('筛选后不再出现 EQ-ACC-02', !(await bodyText()).includes('EQ-ACC-02'))
  await shot('mes41-02-filter')

  check('全程 0 pageerror / 0 接口 code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FATAL] ' + e.message)
  await shot('mes41-99-fatal')
} finally {
  await browser.close()
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  process.exit(fail === 0 ? 0 : 1)
}
