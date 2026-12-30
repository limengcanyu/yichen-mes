import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M123 回归：ERP 优先的批次分配（docs/issue-batch-erp-first-design.md §9 前端交付）
//
// 断言十项：
//   1. 批次台账表头有「ERP 桶」列
//   2. 状态下拉含「已停用」，ERP 桶下拉含「ERP 有桶 / ERP 无桶 / 未校验」
//   3. 关键字筛 MAT-001-20261216-9001 → 1 行，状态「已停用」、ERP 桶「ERP 无桶」
//   4. 该行「剩余」= 0（停用把账面余量清零）
//   5. 已停用行没有「停用」按钮（canVoid 排除 VOID），也没有「锁定 / 过期」
//   6. 按「ERP 无桶」筛选，返回的行全都带「ERP 无桶」标签（停用行仍可查）
//   7. 「与 ERP 核对」按钮点下去真的发出 /batches/verify-erp 请求，并给出结果提示
//   8. 领料发料页选批下拉：ERP 真桶批次带「ERP」来源标记
//   9. 选批下拉里不出现已停用的批号（VOID 不进候选）
//  10. 零 pageerror / 零 code≠0
//
// 反向验证：把 BatchTrace.vue 里 canVoid 的 `row.status !== 'VOID'` 去掉 → 第 5 条必须红。
//            把 MaterialConsumePortImpl 的 VOID 过滤去掉 → 第 9 条必须红（需重启后端）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1680, height: 1100 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
const verifyCalls = []
page.on('request', r => { if (r.url().includes('/batches/verify-erp')) verifyCalls.push(r.url()) })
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
const SHOT_DIR = path.join(path.dirname(fileURLToPath(import.meta.url)), 'ui-shots')
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

async function login() {
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded' })
  await page.locator('input').first().fill(USER)
  await page.locator('input[type="password"]').first().fill(PASS)
  await page.locator('button.submit').first().click()
  await page.waitForTimeout(1500)
  await page.waitForFunction(() => !!localStorage.getItem('token'), null, { timeout: 10000 })
}

const table = () => page.locator('.el-table').first()
const rows = () => table().locator('.el-table__body .el-table__row')

try {
  await login()
  await page.goto(`${BASE}/trace/batch`, { waitUntil: 'domcontentloaded' })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(800)

  // ---- 1 表头有 ERP 桶列 ----
  const headers = flat(await table().locator('.el-table__header').innerText())
  check('表头有「ERP桶」列', headers.includes('ERP桶'), headers.slice(0, 160))

  // ---- 2 两个下拉的选项 ----
  const selects = page.locator('.toolbar .el-select')
  const selectCount = await selects.count()
  check('工具栏有状态与 ERP 桶两个下拉', selectCount >= 2, String(selectCount))

  await selects.nth(0).click()
  await page.waitForTimeout(400)
  const statusOpts = (await page.locator('.el-select-dropdown:visible').last().locator('.el-select-dropdown__item').allInnerTexts()).map(flat)
  check('状态下拉含「已停用」', statusOpts.includes('已停用'), statusOpts.join('|'))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(300)

  await selects.nth(1).click()
  await page.waitForTimeout(400)
  const bucketOpts = (await page.locator('.el-select-dropdown:visible').last().locator('.el-select-dropdown__item').allInnerTexts()).map(flat)
  check('ERP 桶下拉含三档', ['ERP有桶', 'ERP无桶', '未校验'].every(o => bucketOpts.includes(o)), bucketOpts.join('|'))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(300)

  // ---- 3/4/5 关键字筛已停用批次 ----
  const kw = page.locator('.toolbar input').last()
  await kw.fill('MAT-001-20261216-9001')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)
  const voidRow = rows().first()
  const voidText = flat(await voidRow.innerText())
  check('筛出 1 行已停用批次', (await rows().count()) === 1, String(await rows().count()))
  check('状态显示「已停用」', voidText.includes('已停用'), voidText.slice(0, 140))
  check('ERP 桶显示「ERP无桶」', voidText.includes('ERP无桶'), voidText.slice(0, 140))
  const cells = (await voidRow.locator('td').allInnerTexts()).map(t => t.trim())
  // 列序：批次号 / 物料编码 / 类型 / 数量 / 剩余 / 状态 / ERP 桶 / 来源单号 / 操作
  check('剩余数量清零', cells[4] === '0' || cells[4] === '0.0000', `剩余=${cells[4]}`)
  const voidBtns = await voidRow.locator('button').filter({ hasText: '停用' }).count()
  const lockBtns = await voidRow.locator('button').filter({ hasText: /锁定|解锁|过期/ }).count()
  check('已停用行不再提供停用/锁定/过期', voidBtns === 0 && lockBtns === 0, `停用=${voidBtns} 锁=${lockBtns}`)
  await shot('m123-01-void-row')

  // ---- 6 按「ERP 无桶」筛选 ----
  await kw.fill('')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(800)
  await selects.nth(1).click()
  await page.waitForTimeout(400)
  await page.locator('.el-select-dropdown:visible').last().locator('.el-select-dropdown__item').filter({ hasText: /^ERP 无桶$/ }).click()
  await page.waitForTimeout(1200)
  const noBucketRows = rows()
  const noBucketCount = await noBucketRows.count()
  const allNoBucket = noBucketCount > 0 && (await noBucketRows.allInnerTexts()).every(t => flat(t).includes('ERP无桶'))
  check('ERP 无桶筛选结果全部标「ERP 无桶」', allNoBucket, `行数=${noBucketCount}`)
  await shot('m123-02-filter-no-bucket')

  // ---- 7 与 ERP 核对 ----
  await selects.nth(1).click()
  await page.waitForTimeout(400)
  const clearItem = page.locator('.el-select-dropdown:visible').last().locator('.el-select-dropdown__item').filter({ hasText: /^ERP 有桶$/ })
  await clearItem.click()
  await page.waitForTimeout(1000)
  await page.locator('.toolbar button').filter({ hasText: '与 ERP 核对' }).click()
  await page.waitForTimeout(2500)
  const toast = await page.locator('.el-message').allInnerTexts()
  check('核对按钮发出 verify-erp 请求', verifyCalls.length > 0, verifyCalls.map(u => u.split('/api')[1]).join(','))
  check('核对给出结果提示', toast.some(t => /已核对|无桶/.test(flat(t))), toast.map(flat).join(' | '))
  await shot('m123-03-verify-toast')

  // ---- 8/9 领料页选批下拉 ----
  await page.goto(`${BASE}/execution/issues`, { waitUntil: 'domcontentloaded' })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(1000)
  await page.locator('button').filter({ hasText: '新建领料单' }).first().click()
  await page.waitForTimeout(900)
  // 领料表单是 el-drawer（不是 el-dialog）；Element Plus 的 placeholder 渲染在 span 里，
  // 按 .el-select 的可见占位文本定位物料 / 批次两个下拉（行内可能不止一条明细）
  const dialog = page.locator('.el-drawer:visible').last()
  const matSelect = dialog.locator('.el-select').filter({ hasText: '搜编码 / 名称' }).first()
  await matSelect.scrollIntoViewIfNeeded().catch(() => {})
  await matSelect.locator('input').first().click({ force: true })
  await matSelect.locator('input').first().fill('MAT-002')
  await page.waitForTimeout(1500)
  await page.locator('.el-select-dropdown:visible').last().locator('.el-select-dropdown__item').filter({ hasText: 'MAT-002' }).first().click()
  await page.waitForTimeout(1800)

  // 先点「从 ERP 刷新」把候选拉到本地（M112 按需拉取，不点也可能已自动拉，稳妥起见显式拉一次）
  await dialog.locator('button').filter({ hasText: '从 ERP 刷新' }).first().click({ force: true })
  await page.waitForTimeout(2500)
  // 表格列序：物料(0) 物料编码(1) 需求量(2) 实发量(3) 结存/缺口(4) 批次/序列号(5) 删除(6)
  const batchSelect = dialog.locator('.el-table__row').first().locator('td').nth(5).locator('.el-select')
  await batchSelect.click()
  await page.waitForTimeout(1200)
  const batchOpts = await page.locator('.el-select-dropdown:visible').last().locator('.el-select-dropdown__item').allInnerTexts()
  const batchFlat = batchOpts.map(flat)
  check('选批候选非空', batchOpts.length > 0, String(batchOpts.length))
  check('选批下拉含 ERP 来源标记', batchFlat.some(t => t.includes('ERP')), batchFlat.join('|').slice(0, 200))
  check('选批下拉不含已停用批号', !batchFlat.some(t => t.includes('20261216-9001')), batchFlat.join('|').slice(0, 200))
  await shot('m123-04-batch-picker')
  await page.keyboard.press('Escape')
  await page.waitForTimeout(300)
  await dialog.locator('button').filter({ hasText: /取消|关闭/ }).first().click().catch(() => {})
  await page.waitForTimeout(500)

  // ---- 10 收尾 ----
  check('零 pageerror / 零 code≠0', errors.length === 0, errors.slice(0, 3).join(' ; '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + (e && e.message ? e.message.slice(0, 300) : e))
} finally {
  await browser.close()
  console.log(`\n== M123 batch erp bucket: ${pass} OK / ${fail} FAIL ==`)
  process.exit(fail === 0 ? 0 : 1)
}
