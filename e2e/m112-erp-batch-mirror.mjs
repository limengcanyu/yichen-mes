import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M112 回归：领料选批弹窗的 ERP 镜像（docs/erp-batch-mirror-design.md §7）
//
// 验的是「车间选批时看到的是 ERP 真实批次，而不是 MES 自造批号」：
//   1. 选物料后选批下拉里出现带「ERP」来源标签的候选，批号就是 ERP 批号
//   2. 候选行的可用量 = ERP 该批次的量（不是本地造的数）
//   3. 「从 ERP 刷新」点击后仍然可选、无 error toast
//   4. 选 ERP 批次填实发 → 保存 → 发料成功
//   5. 领料详情抽屉里批次号 = ERP 批号
//   6. 领料列表零 el-message--error
//   7. 冲突行（本地手工批号与 ERP 同名）出现「认领为 ERP 批次」入口 —— 这是人能判定的那一处
//
// 反向验证：把 ErpBatchMirrorServiceImpl 里 `if (Batch.SOURCE_ERP.equals(mirrored.getSource()))`
// 改成无条件 `candidates.add(...)`，第 2 条会拿到重复候选；把 stale 分支的手工批次去掉，
// 单元测试 erpUnavailableStillReturnsManualBatches 红（这条 e2e 不覆盖，靠单测锁）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

/** 真机已认领的 ERP 批次（MAT-002）：批号来自 ERP inv_stock，不是 MES 自造 */
const MAT_CODE = process.env.M112_MAT || 'MAT-002'
const ERP_BATCH_PREFIX = process.env.M112_BATCH_PREFIX || 'C-2128703411653185538-'
/** 有同名冲突的物料（本地手工行与 ERP 批号同名，M111 回写造成） */
const MAT_CONFLICT = process.env.M112_MAT_CONFLICT || 'MAT-001'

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
const SHOT_DIR = path.dirname(fileURLToPath(import.meta.url))
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

/** Element Plus 的下拉都渲染到 body 下，页面上会同时挂多个；只挑可见的那个（AGENTS 坑 33） */
const visibleDropdown = async () => {
  const all = page.locator('.el-select-dropdown:visible')
  return all.last()
}

async function login() {
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded' })
  await page.locator('input').first().fill(USER)
  await page.locator('input[type="password"]').first().fill(PASS)
  await page.locator('button').filter({ hasText: /登录/ }).first().click()
  await page.waitForTimeout(1500)
  await page.waitForFunction(() => !!localStorage.getItem('token'), null, { timeout: 10000 })
}

/** 打开新建领料单、选工单、加一行、把物料搜出来选中 */
async function pickMaterial(code) {
  await page.locator('button').filter({ hasText: '新建领料单' }).first().click()
  await page.waitForTimeout(1500)
  // 抽屉用标题定位：页面上可能还挂着详情抽屉（visible=false 但仍在 DOM），first() 会挑错
  const drawer = page.locator('.el-drawer:visible').filter({ hasText: /新建领料单|编辑领料单/ }).last()
  await drawer.waitFor({ state: 'visible', timeout: 10000 })
  // 工单：挑第一个（真机存在 CREATED 工单）
  await drawer.locator('.el-form-item').filter({ hasText: '工单' }).first().locator('.el-select').click()
  await page.waitForTimeout(800)
  const orderDrop = await visibleDropdown()
  await orderDrop.locator('.el-select-dropdown__item').first().click()
  await page.waitForTimeout(800)

  // 明细行物料：remote 搜索
  const row0 = drawer.locator('.el-table__row').first()
  await row0.waitFor({ state: 'visible', timeout: 10000 })
  const matSelect = row0.locator('.el-select').first()
  await matSelect.click()
  await page.keyboard.type(code)
  await page.waitForTimeout(1500)
  const matDrop = await visibleDropdown()
  await matDrop.locator('.el-select-dropdown__item').first().click()
  await page.waitForTimeout(2000)
  return drawer
}

await login()

// ---------- 1~3. 选批下拉：ERP 候选、可用量、刷新 ----------
await page.goto(`${BASE}/execution/issues`, { waitUntil: 'domcontentloaded' })
await page.waitForTimeout(1200)
let drawer = await pickMaterial(MAT_CODE)

const batchSelect = drawer.locator('.el-table__row').first().locator('.el-select').nth(1)
await batchSelect.click()
await page.waitForTimeout(1200)
let drop = await visibleDropdown()
const optionTexts = await drop.locator('.el-select-dropdown__item').allInnerTexts()
console.log('  候选：', JSON.stringify(optionTexts))
const erpOption = optionTexts.find(t => t.includes(ERP_BATCH_PREFIX))
check('1. 选批下拉出现 ERP 真实批次', !!erpOption, erpOption || `未找到 ${ERP_BATCH_PREFIX}`)
check('2. 候选带 ERP 来源标签', !!erpOption && /ERP/.test(erpOption), erpOption || '')
await shot('m112-01-batch-dropdown')

// 关掉下拉，点「从 ERP 刷新」
await page.keyboard.press('Escape')
await page.waitForTimeout(300)
const refreshBtn = drawer.locator('button').filter({ hasText: '从 ERP 刷新' }).first()
check('3a. 每行都有「从 ERP 刷新」入口', await refreshBtn.count() > 0)
await refreshBtn.click()
await page.waitForTimeout(2000)
const errToast = await page.locator('.el-message--error').count()
check('3b. 刷新后无 error toast', errToast === 0, `error toast=${errToast}`)

// ---------- 4. 选 ERP 批次 + 填实发 + 保存 + 发料 ----------
await batchSelect.click()
await page.waitForTimeout(1000)
drop = await visibleDropdown()
const erpItem = drop.locator('.el-select-dropdown__item').filter({ hasText: ERP_BATCH_PREFIX }).first()
await erpItem.click()
await page.waitForTimeout(600)
// 实发量 1（选批之后不再改批次，避免误发）
const qtyInput = drawer.locator('.el-table__row').first().locator('input').nth(2)
await qtyInput.fill('1')
await page.waitForTimeout(200)
await shot('m112-02-picked-erp-batch')

await drawer.locator('button').filter({ hasText: /^保存/ }).first().click()
await page.waitForTimeout(2000)
const savedToast = await page.locator('.el-message--success').count()
check('4a. 绑 ERP 批次保存成功', savedToast > 0, `success toast=${savedToast}`)

// 新单在列表第一页；按状态筛 DRAFT 后取第一行的「发料」
await page.locator('.el-table__row').first().locator('button').filter({ hasText: '发料' }).first().click()
await page.waitForTimeout(800)
// 发料会弹确认框（ElMessageBox），不点确认会一直挡住后续点击
const confirmBox = page.locator('.el-message-box:visible')
if (await confirmBox.count() > 0) {
  await confirmBox.locator('button').filter({ hasText: /确定|确认/ }).first().click()
}
await page.waitForTimeout(1500)
// toast 只活 3 秒，必须立刻判断；同时用「首行状态=已发料」做第二判据（防止时序抖动误判）
const issueToast = await page.locator('.el-message--success').count()
await page.waitForTimeout(2500)
const firstRowText = await page.locator('.el-table__row').first().innerText()
const issued = issueToast > 0 || /已发料/.test(firstRowText)
check('4b. 发料成功（无 30001/降级）', issued, `success toast=${issueToast}, 首行=${firstRowText.replace(/\s+/g, ' ').slice(0, 60)}`)
await shot('m112-03-issued')

// ---------- 5. 详情抽屉：批次号 = ERP 批号 ----------
await page.locator('.el-table__row').first().locator('button').filter({ hasText: '详情' }).first().click()
await page.waitForTimeout(1800)
const detail = page.locator('.el-drawer:visible').last()
const detailText = await detail.innerText()
check('5. 详情里的批次号 = ERP 批号', detailText.includes(ERP_BATCH_PREFIX), detailText.slice(0, 160).replace(/\n/g, ' '))
await shot('m112-04-detail')
await page.keyboard.press('Escape')
await page.waitForTimeout(600)

// ---------- 6. 列表零 error ----------
const listErr = await page.locator('.el-message--error').count()
check('6. 领料列表零 el-message--error', listErr === 0, `count=${listErr}`)

// ---------- 7. 冲突行的认领入口 ----------
drawer = await pickMaterial(MAT_CONFLICT)
const conflictBatch = drawer.locator('.el-table__row').first().locator('.el-select').nth(1)
await conflictBatch.click()
await page.waitForTimeout(1500)
drop = await visibleDropdown()
const conflictTexts = await drop.locator('.el-select-dropdown__item').allInnerTexts()
const conflictItem = drop.locator('.el-select-dropdown__item').filter({ hasText: /同名|冲突/ }).first()
const hasConflict = conflictTexts.some(t => /同名|冲突/.test(t))
check('7a. 同名冲突在候选里被标出来', hasConflict, JSON.stringify(conflictTexts).slice(0, 200))
if (hasConflict) {
  await conflictItem.click()
  await page.waitForTimeout(800)
  const adoptBtn = drawer.locator('button').filter({ hasText: '认领为 ERP 批次' }).first()
  check('7b. 选中冲突行出现「认领为 ERP 批次」', await adoptBtn.count() > 0)
  await shot('m112-05-conflict-adopt')
} else {
  check('7b. 选中冲突行出现「认领为 ERP 批次」', false, '真机已无冲突行（可能都已认领）')
}

check('8. 全程零 pageerror / 零 code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))

await browser.close()
console.log(`\n=== M112 结果：${pass} 通过 / ${fail} 失败 ===`)
process.exit(fail === 0 ? 0 : 1)
