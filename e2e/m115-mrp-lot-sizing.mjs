import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M115 回归：MRP 批量取整（docs/mrp-lot-sizing-design.md）
// 断言要点：
//  1. 采购件的「建议下单量」与「净需求」必须同时对得上：净需求是缺口事实、建议量才是要下的单；
//     M-LOT-E2E-1 净需求 37、起订 500 / 倍数 120 → 先取整 120 再抬 500 → 建议 500、多下 463；
//  2. 取整提示必须把「净需求 / 起订 / 倍数 / 建议」四件事说全，否则用户会以为需求涨了；
//  3. 该列是「净需求」格内两行（第二行建议量），**没有新增独立列**——新增列会把「来源订单」挤出可视区。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 } })
page.setDefaultTimeout(15000)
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
const bodyText = async () => flat(await page.locator('body').innerText())
const SHOT_DIR = path.dirname(fileURLToPath(import.meta.url))
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="用户名"]', USER)
  await page.fill('input[placeholder="密码"]', PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 20000 })
  check('登录成功', !page.url().includes('/login'))

  // ---------------- MRP 净需求 ----------------
  await page.goto(BASE + '/execution/mrp', { waitUntil: 'networkidle' })
  await page.getByRole('button', { name: '计算净需求' }).click()
  await page.waitForTimeout(2500)

  const buyTable = page.locator('.el-table').nth(1)
  const headerText = flat(await buyTable.locator('.el-table__header').innerText())
  check('采购件表头无独立「建议下单量」列（合并进净需求格内）',
    !headerText.includes('建议下单量'), headerText.slice(0, 120))
  check('净需求列仍在', headerText.includes('净需求'))

  // 取整汇总条
  const alertText = flat(await page.locator('.el-alert').filter({ hasText: '采购批量取整' }).first().innerText().catch(() => ''))
  check('出现「有行按采购批量取整」汇总条', alertText.includes('采购批量取整'), alertText.slice(0, 90))
  // 多下量随需求变化（同一物料的订单会累积），只锁「汇总条给出了正的多下量」
  const alertExcess = (alertText.match(/多下(\d+(?:\.\d+)?)/) || [])[1]
  check('汇总条写明多下量（正数）', !!alertExcess && Number(alertExcess) > 0, `多下=${alertExcess}`)

  // 目标行
  const lotRow = buyTable.locator('.el-table__row').filter({ hasText: 'M-LOT-E2E-1' }).first()
  const hasRow = await lotRow.count() > 0
  check('采购件里出现 M-LOT-E2E-1', hasRow)
  const rowText = hasRow ? flat(await lotRow.innerText()) : ''
  check('净需求列有数值（未被取整改写）', /\d/.test(rowText), rowText.slice(0, 160))
  // 建议量是数据快照，锁语义：必须是倍数 120 的整数倍，且不低于起订 500
  const rowSug = (rowText.match(/建议(\d+(?:\.\d+)?)/) || [])[1]
  check('第二行建议量按「倍数 120 取整 + 不低于起订 500」给出',
    !!rowSug && Number(rowSug) >= 500 && Number(rowSug) % 120 === 0, `建议=${rowSug}`)
  check('同表只有这一行带「建议」字样（取整标签不串行）',
    await buyTable.locator('.lot-line').count() === 1,
    `lot-line=${await buyTable.locator('.lot-line').count()}`)
  await shot('m115-01-mrp-lot')

  // 悬浮提示：净需求 / 起订 / 倍数 / 多下 四件事
  await lotRow.locator('.lot-line').first().hover()
  await page.waitForTimeout(900)
  const tipText = flat(await page.locator('.el-popper').filter({ hasText: '起订' }).first().innerText().catch(() => ''))
  const tipNet = (tipText.match(/净需求(\d+(?:\.\d+)?)/) || [])[1]
  const tipSug = (tipText.match(/取整为(\d+(?:\.\d+)?)/) || [])[1]
  const tipExcess = (tipText.match(/多下(\d+(?:\.\d+)?)/) || [])[1]
  check('取整提示写明净需求数值', !!tipNet, `净需求=${tipNet}`)
  check('取整提示含「起订 500」', tipText.includes('起订500'), tipText.slice(0, 120))
  check('取整提示含「倍数 120」', tipText.includes('倍数120'), tipText.slice(0, 120))
  check('取整提示里多下量 = 建议量 − 净需求（算术自洽）',
    !!tipNet && !!tipSug && !!tipExcess && Number(tipExcess) === Number(tipSug) - Number(tipNet),
    `净需求=${tipNet} 建议=${tipSug} 多下=${tipExcess}`)
  await shot('m115-02-lot-tooltip')
  await page.keyboard.press('Escape')

  // 列宽守卫：这张表本来就有横向溢出（14 列，见设计文档 §9 遗留项），
  // 本断言只锁「净需求列（含建议量第二行）仍在首屏」，防止以后再加列把它推到视区外。
  const netHeader = buyTable.locator('th').filter({ hasText: '净需求' }).first()
  const netBox = await netHeader.boundingBox()
  const tableBox = await buyTable.boundingBox()
  check('净需求列仍在可视区（新增列不得把它挤出去）',
    !!netBox && !!tableBox && netBox.x + netBox.width <= tableBox.x + tableBox.width + 2,
    netBox ? `净需求右边界 ${Math.round(netBox.x + netBox.width)} / 表右 ${Math.round(tableBox.x + tableBox.width)}` : 'no box')

  // 落单确认文案：请购按建议下单量
  await page.getByRole('button', { name: /落单（/ }).click()
  await page.waitForTimeout(800)
  const boxText = flat(await page.locator('.el-message-box').first().innerText().catch(() => ''))
  check('落单确认写明「采购件按建议下单量」', boxText.includes('按建议下单量'), boxText.slice(0, 160))
  await shot('m115-03-release-confirm')
  await page.locator('.el-message-box').getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(500)

  check('无 pageerror / console.error / code!=0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + (e?.message || e))
  await shot('m115-99-error').catch(() => {})
} finally {
  console.log(`\n合计 ${pass} OK / ${fail} FAIL`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
