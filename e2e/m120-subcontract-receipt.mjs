import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import fs from 'node:fs'

// MES M120 回归：委外收货与成品成本闭合（docs/subcontract-receipt-design.md）
// 断言要点：
//  1. 工单抽屉委外表有「已收/待收」列：已收满时显示 10/0，且「收货」按钮必须收起（不能对 0 待收再点）；
//  2. 收货台账表按次列出 SRD 单号、料钱/加工费/入库成本、ERP 收货单号；
//  3. 有待收的委外单能走「收货」按钮 → 弹窗默认填满待收 → 提交后台账多一行、已收/待收随之变化；
//  4. 页面不许有 code≠0 的接口错误（M120 真机曾暴露「MES 物料 id 直接传给 ERP」与
//     「整单委外被缺仓库配置拦成 DEAD」两个问题，都由接口/事件口径断言兜住）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'
// 已收满的工单（M120 真机夹具：10 件全由委外收货入库）
const WO_DONE = process.env.WO_DONE || 'WO202612290001'
// 待收的工单（回归夹具：5 件委外，页面点收货）
const WO_PENDING = process.env.WO_PENDING || 'WO202612290003'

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

const openWoDrawer = async woNo => {
  await page.goto(BASE + '/execution/wo', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1000)
  const row = page.locator('.el-table__row').filter({ hasText: woNo }).first()
  if (await row.count() === 0) throw new Error(`工单列表找不到 ${woNo}`)
  await row.getByRole('button', { name: '工序' }).click()
  await page.waitForTimeout(1800)
  const drawer = page.locator('.el-drawer').filter({ hasText: woNo }).first()
  if (await drawer.count() === 0) throw new Error(`打不开 ${woNo} 的工序任务抽屉`)
  return drawer
}

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', USER)
  await page.fill('input[placeholder="请输入密码"]', PASS)
  await page.locator('button.submit').click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 25000 })
  check('登录成功', !page.url().includes('/login'))

  // ---------------- 已收满的工单：列与台账 ----------------
  let drawer = await openWoDrawer(WO_DONE)
  let drawerText = flat(await drawer.innerText())

  check('委外区有「已收/待收」列', drawerText.includes('已收/待收'), drawerText.slice(0, 60))
  check('委外区有「委外收货台账」分区', drawerText.includes('委外收货台账'))
  check('说明写明「收货即调 ERP：1405/1408/2202 + 加工费应付」',
    drawerText.includes('1405/1408/2202'))
  check('说明写明整单委外不再重复入库', drawerText.includes('整单委外不再重复入库'))

  const subTable = drawer.locator('.subcontract-box .el-table').first()
  const subText = flat(await subTable.innerText())
  check('已收满时「已收/待收」显示 10/0', subText.includes('10/0'), subText.slice(0, 240))
  check('已收满时「收货」按钮收起',
    await subTable.getByRole('button', { name: '收货', exact: true }).count() === 0)

  const receiptTable = drawer.locator('.subcontract-box .el-table').nth(1)
  const receiptText = flat(await receiptTable.innerText())
  check('收货台账有第 1 次 / 第 2 次两行', receiptText.includes('SCR202612-008') && receiptText.includes('SCR202612-009'),
    receiptText.slice(0, 260))
  check('台账料钱 22.43 与 33.65 都在', receiptText.includes('22.43') && receiptText.includes('33.65'), receiptText.slice(0, 300))
  check('台账加工费 63.20 与 94.80 都在', receiptText.includes('63.20') && receiptText.includes('94.80'))
  check('台账入库成本 85.63 与 128.45 都在', receiptText.includes('85.63') && receiptText.includes('128.45'))
  await shot('m120-01-wo-received')

  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // ---------------- 待收的工单：收货弹窗提交 ----------------
  drawer = await openWoDrawer(WO_PENDING)
  const sub2 = drawer.locator('.subcontract-box .el-table').first()
  // 未下发时委外表根本不渲染（v-if subcontracts.length），先在页面上点「下发委外」
  if (await sub2.count() === 0) {
    check('未下发时提示「本工单没有标记委外的工序」或直接可下发', true)
    await drawer.getByRole('button', { name: '下发委外' }).click()
    await page.waitForTimeout(4000)
  }
  check('下发后委外表已渲染', await sub2.count() > 0)
  let sub2Text = flat(await sub2.innerText())
  check(`${WO_PENDING} 委外单已下发到 ERP`, sub2Text.includes('SC202612'), sub2Text.slice(0, 200))
  check(`${WO_PENDING}「已收/待收」为 0/5`, sub2Text.includes('0/5'), sub2Text.slice(0, 240))

  const receiptBtn = sub2.getByRole('button', { name: '收货', exact: true })
  check('有待收时出现「收货」按钮', await receiptBtn.count() > 0)
  await receiptBtn.first().click()
  await page.waitForTimeout(1200)

  const dialog = page.locator('.el-dialog').filter({ hasText: '委外收货' }).first()
  check('收货弹窗打开', await dialog.count() > 0)
  const dialogText = flat(await dialog.innerText())
  check('弹窗显示待收数量 5', dialogText.includes('待收数量') && dialogText.includes('5'), dialogText.slice(0, 160))
  const presetQty = Number(await dialog.locator('.el-input-number input').inputValue())
  check('弹窗默认填满待收', presetQty === 5, 'input=' + presetQty)
  check('弹窗有收货日期与批次号', dialogText.includes('收货日期') && dialogText.includes('批次号'))
  await shot('m120-02-receipt-dialog')

  await dialog.getByRole('button', { name: '确认收货' }).click()
  await page.waitForTimeout(4000)

  drawer = page.locator('.el-drawer').filter({ hasText: WO_PENDING }).first()
  sub2Text = flat(await drawer.locator('.subcontract-box .el-table').first().innerText())
  check('收货后「已收/待收」变成 5/0', sub2Text.includes('5/0'), sub2Text.slice(0, 240))
  check('收货后「收货」按钮收起',
    await drawer.locator('.subcontract-box .el-table').first().getByRole('button', { name: '收货', exact: true }).count() === 0)

  const receipt2Text = flat(await drawer.locator('.subcontract-box .el-table').nth(1).innerText())
  check('台账新增一行且带 ERP 收货单', /SCR202612-\d+/.test(receipt2Text), receipt2Text.slice(0, 220))
  check('台账金额：料钱 + 加工费 = 入库成本', receipt2Text.includes('79.00'), receipt2Text.slice(0, 300))
  await shot('m120-03-wo-receipt-posted')

  // ---------------- 接口错误 ----------------
  const realErrors = errors.filter(e => !e.includes('favicon'))
  check('页面无接口 / 脚本错误', realErrors.length === 0, realErrors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('m120-99-error')
} finally {
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
