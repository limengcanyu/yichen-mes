import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import fs from 'node:fs'

// MES M119 回归：委外工序下发 + 委外发料（docs/subcontract-issue-design.md）
// 断言要点：
//  1. 工单抽屉里有「委外工序下发」区：下发按钮 + 委外单表（ERP 单号 / 状态 / 组件待发）；
//  2. 领料单抽屉里有「发料场景」：切到委外发料才出现「ERP 委外单」与「委外工序」列，
//     切回普通领料这两样必须消失（否则普通领料也被要求挂委外工序）；
//  3. 页面不许有 code≠0 的接口错误（真机 M119 曾因 bizNo/externalNo 混用把校验静默跳过）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'
const WO_NO = process.env.WO_NO || 'WO202612290001'
const ERP_SUBCONTRACT = process.env.ERP_SC || 'SC202612-010'

const errors = []
let pass = 0
let fail = 0

const SHOT_DIR = path.join(path.dirname(fileURLToPath(import.meta.url)), 'ui-shots')
fs.mkdirSync(SHOT_DIR, { recursive: true })

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 } })
page.setDefaultTimeout(20000)
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => {
  if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200))
})
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`) })

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', USER)
  await page.fill('input[placeholder="请输入密码"]', PASS)
  await page.locator('button.submit').click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 25000 })
  check('登录成功', !page.url().includes('/login'))

  // ---------------- 工单抽屉：委外下发区 ----------------
  await page.goto(BASE + '/execution/wo', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)

  const row = page.locator('.el-table__row').filter({ hasText: WO_NO }).first()
  check(`工单列表出现 ${WO_NO}`, await row.count() > 0)
  if (await row.count() === 0) throw new Error(`找不到工单 ${WO_NO}`)

  await row.getByRole('button', { name: '工序' }).click()
  await page.waitForTimeout(1800)

  const drawer = page.locator('.el-drawer').filter({ hasText: WO_NO }).first()
  check('打开工序任务抽屉', await drawer.count() > 0)
  const drawerText = flat(await drawer.innerText())

  check('抽屉有「委外工序下发」分区', drawerText.includes('委外工序下发'), drawerText.slice(0, 80))
  check('抽屉有「下发委外」按钮', await drawer.getByRole('button', { name: '下发委外' }).count() > 0)
  check('说明写明「下发不记账、发料走委外发料接口」',
    drawerText.includes('不动库存') && drawerText.includes('只记一次成本'))

  const subTable = drawer.locator('.subcontract-box .el-table').first()
  const hasSubTable = await subTable.count() > 0
  check('委外单表已渲染', hasSubTable)
  if (hasSubTable) {
    const subText = flat(await subTable.innerText())
    check('委外单表有 ERP 委外单号', subText.includes(ERP_SUBCONTRACT), subText.slice(0, 200))
    check('状态显示「已下发」', subText.includes('已下发'), subText.slice(0, 220))
    check('组件待发列存在', subText.includes('待发'), subText.slice(0, 260))
    // 真机夹具：10 件需求全部发完 → 待发 0
    check('组件待发已为 0（10 件全发）', subText.includes('待发0'), subText.slice(0, 260))
  }
  await shot('m119-01-wo-dispatch')

  await page.keyboard.press('Escape')
  await page.waitForTimeout(800)

  // ---------------- 领料单：发料场景切换 ----------------
  await page.goto(BASE + '/execution/issues', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1000)
  await page.getByRole('button', { name: '新建领料单' }).click()
  await page.waitForTimeout(1200)

  const formDrawer = page.locator('.el-drawer').filter({ hasText: '新建领料单' }).first()
  check('打开新建领料单抽屉', await formDrawer.count() > 0)

  check('有「发料场景」选择', flat(await formDrawer.innerText()).includes('发料场景'))
  check('默认选中「普通领料」',
    await formDrawer.locator('.el-radio.is-checked').filter({ hasText: '普通领料' }).count() > 0)
  check('普通领料时没有「ERP 委外单」输入框',
    await formDrawer.locator('input[placeholder*="SC 单号"]').count() === 0)
  check('普通领料时没有「委外工序」列',
    !flat(await formDrawer.locator('.el-table__header').first().innerText()).includes('委外工序'))

  // 切到委外发料
  await formDrawer.locator('.el-radio').filter({ hasText: '委外发料' }).click()
  await page.waitForTimeout(900)
  check('切委外后出现「ERP 委外单」输入框',
    await formDrawer.locator('input[placeholder*="SC 单号"]').count() > 0)
  check('切委外后出现「委外工序」列',
    flat(await formDrawer.locator('.el-table__header').first().innerText()).includes('委外工序'))
  await shot('m119-02-issue-subcontract')

  // 切回普通领料：委外字段必须收起来
  await formDrawer.locator('.el-radio').filter({ hasText: '普通领料' }).click()
  await page.waitForTimeout(700)
  check('切回普通后「ERP 委外单」消失',
    await formDrawer.locator('input[placeholder*="SC 单号"]').count() === 0)
  check('切回普通后「委外工序」列消失',
    !flat(await formDrawer.locator('.el-table__header').first().innerText()).includes('委外工序'))

  // ---------------- 接口错误 ----------------
  const realErrors = errors.filter(e => !e.includes('favicon'))
  check('页面无接口 / 脚本错误', realErrors.length === 0, realErrors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('m119-99-error')
} finally {
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
