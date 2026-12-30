import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import fs from 'node:fs'

// MES M121 回归：委外退料回到 ERP 委外退货单（docs/subcontract-return-design.md）
// 断言要点：
//  1. 工单抽屉委外区带 ERP 回读的两列：「组件待发（ERP）」tag 上有「· 可退 x」，「已退（组件）」等于组件已退合计；
//  2. 领料单退料弹窗填超出 ERP 可退量时，**同步**报错（后端 30034），不再是「退料成功 + 死信」：
//     页面必须出现 error 提示且文案点明 ERP 委外单与「已收货消耗」，不许有成功提示；
//  3. 该次失败不留痕：退料台账条数不变（真机缺陷 #4 就是先落库再异步失败）；
//  4. 全程无 code≠0 的接口错误（这条超退本身就是预期的 30034，已被场景 2 消费）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'
// M121 真机夹具：发 6 → 退 2 → 收 4（ERP 可退 0）
const WO_NO = process.env.WO_NO || 'WO202612300002'
const ISSUE_NO = process.env.ISSUE_NO || 'MR202612300002'

const errors = []
let pass = 0
let fail = 0
let expectedError = false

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
      // 超退的 30034 是场景 2 的预期结果，不算缺陷
      if (expectedError && body.code === 30034) return
      errors.push(`api ${r.url().split('/api')[1].slice(0, 80)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`) })
const closeMessages = async () => {
  await page.locator('.el-message').evaluateAll(els => els.forEach(e => e.remove())).catch(() => {})
}

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', USER)
  await page.fill('input[placeholder="请输入密码"]', PASS)
  await page.locator('button.submit').click()
  await page.waitForURL(/\/dashboard|\/$/, { timeout: 20000 })
  await page.waitForTimeout(800)

  // ---------------- 1. 工单委外区两列 ----------------
  await page.goto(BASE + '/execution/wo', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const woRow = page.locator('.el-table__row').filter({ hasText: WO_NO }).first()
  if (await woRow.count() === 0) throw new Error(`工单列表找不到 ${WO_NO}`)
  await woRow.getByRole('button', { name: '工序' }).click()
  await page.waitForTimeout(2000)
  const drawer = page.locator('.el-drawer').filter({ hasText: WO_NO }).first()
  if (await drawer.count() === 0) throw new Error(`打不开 ${WO_NO} 的抽屉`)

  const tags = flat(await drawer.locator('.component-chips').first().innerText().catch(() => ''))
  check('委外组件 tag 带「可退」', tags.includes('可退'), tags.slice(0, 80))
  check('可退量为 0（发 6 退 2 收 4 已消耗完）', /可退0/.test(tags), tags.slice(0, 80))

  const compTable = drawer.locator('.el-table').filter({ hasText: '已退（组件）' }).first()
  const compRow = compTable.locator('.el-table__row').filter({ hasText: 'MAT-002' }).first()
  const cells = compRow.locator('td')
  const cellCount = await cells.count()
  const returnedCell = flat(await cells.nth(cellCount - 2).innerText().catch(() => ''))
  check('「已退（组件）」列显示 2（两次退料各 1）', returnedCell === '2', `cell=${returnedCell} cells=${cellCount}`)
  await shot('m121-01-wo-components')

  // ---------------- 2. 退料超可退量：同步拦 ----------------
  await page.goto(BASE + '/execution/issues', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const issueRow = page.locator('.el-table__row').filter({ hasText: ISSUE_NO }).first()
  if (await issueRow.count() === 0) throw new Error(`领料列表找不到 ${ISSUE_NO}`)
  await issueRow.getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1800)
  const issueDrawer = page.locator('.el-drawer').filter({ hasText: ISSUE_NO }).first()
  if (await issueDrawer.count() === 0) throw new Error(`打不开 ${ISSUE_NO} 的详情抽屉`)
  const drawerText = flat(await issueDrawer.innerText().catch(() => ''))
  check('退料记录区显示在途退料', drawerText.includes('退料记录') && drawerText.includes('RT202612300002'), drawerText.includes('RT202612300002') ? 'ok' : drawerText.slice(0, 120))

  await issueDrawer.getByRole('button', { name: '退料' }).click()
  await page.waitForTimeout(1200)
  const dialog = page.locator('.el-dialog').filter({ hasText: '退料（按领料行退数量）' }).first()
  if (await dialog.count() === 0) throw new Error('退料弹窗打不开')
  await shot('m121-02-return-dialog-empty')

  // 本地可退 4（发 6 退 2），但 ERP 可退 0 —— 正好卡住「本地放行、ERP 拒绝」这个原来的漏洞
  const qtyInput = dialog.locator('.el-input-number input').first()
  await qtyInput.fill('1')
  await qtyInput.blur()
  await page.waitForTimeout(300)

  expectedError = true
  await dialog.getByRole('button', { name: '确认退料' }).click()
  await page.waitForTimeout(2500)
  const errText = flat(await page.locator('.el-message--error').first().innerText().catch(() => ''))
  check('超退同步报错（不是「成功 + 死信」）', errText.length > 0, errText.slice(0, 160))
  check('报错文案点明 ERP 可退 0', /还可退0|可退0/.test(errText), errText.slice(0, 160))
  check('报错文案说明「已收货消耗」不能退', errText.includes('已收货消耗'), errText.slice(0, 160))
  const success = await page.locator('.el-message--success').count()
  check('没有成功提示', success === 0, `success=${success}`)
  await shot('m121-03-return-blocked')

  // ---------------- 3. 失败不留痕 ----------------
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)
  await issueDrawer.getByRole('button', { name: '详情' }).count() // 抽屉仍在
  await page.waitForTimeout(1500)
  const afterText = flat(await page.locator('.el-drawer').filter({ hasText: ISSUE_NO }).first().innerText().catch(() => ''))
  check('退料记录条数未增加（无幽灵退料单）', !afterText.includes('RT202612300004'), afterText.includes('RT202612300004') ? '出现新退料单' : 'ok')
  await shot('m121-04-issue-after-block')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('m121-99-error')
} finally {
  check('全程无接口/前端报错', errors.length === 0, errors.slice(0, 3).join(' | '))
  console.log(`\n结果：pass=${pass} fail=${fail}`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
