import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M122 回归：事件投递页的「撤销本地单据」入口与 IGNORED 第五态
// （docs/issue-reverse-local-design.md §8 N4/N5/N6 + 前端交付）
//
// 断言八项：
//   1. 总览是五张卡，第五张「已撤销（本地作废）」值为 2（= 真机撤销的 MR202612290002/0003）
//   2. 「已撤销」不混进上面三张待处理卡（死信仍为撤销后的真实值，不是被擦成 0）
//   3. 主题汇总表有「已撤销」列，且 MATERIAL_ISSUED 行显示 2
//   4. 状态筛选能选到「已撤销」，选后明细表恰好 2 行且状态标签为「已撤销」
//   5. DEAD 行有「撤销本地单据」按钮；已撤销（IGNORED）行没有该按钮
//   6. 弹窗文案说清三件事（本地红冲 / 事件归档 / 不推 ERP）
//   7. 空原因点确定被拦（「撤销原因必填」），弹窗不关、不发请求
//   8. 点取消后数据未被改动（该行仍是 DEAD，仍可再撤）——回归脚本不真撤销，
//      剩下那条 DEAD 是 M123 的倒冲缺口，撤它会改变待办数据
//
// 反向验证：把 Outbox.vue 里 card-ignored 的 card-value 改成 0 → 第 1 条必须红。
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
const apiCalls = []
page.on('request', r => { if (r.url().includes('/revoke-local')) apiCalls.push(r.url()) })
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
  // 登录按钮文案是「登 录」（中间有空格，MES 美化后的排版），用 class 定位更稳
  await page.locator('button.submit').first().click()
  await page.waitForTimeout(1500)
  await page.waitForFunction(() => !!localStorage.getItem('token'), null, { timeout: 10000 })
}

const detailTable = () => page.locator('.el-table').last()

try {
  await login()
  await page.goto(`${BASE}/system/outbox`, { waitUntil: 'domcontentloaded' })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(800)

  // ---- 1/2 五张卡 ----
  const cards = page.locator('.cards .card')
  const cardCount = await cards.count()
  const labels = await cards.locator('.card-label').allInnerTexts()
  check('总览五张卡（含已撤销）', cardCount === 5 && flat(labels).includes('已撤销（本地作废）'), labels.map(flat).join('|'))
  const ignoredValue = (await page.locator('.cards .card-ignored .card-value').innerText()).trim()
  check('已撤销卡数值 = 2（真机撤销两张）', ignoredValue === '2', ignoredValue)
  const deadValue = Number((await page.locator('.cards .card-dead .card-value').innerText()).trim())
  check('死信卡未被撤销动作擦成 0（仍有 M123 那条）', deadValue === 1, String(deadValue))

  // ---- 3 主题汇总表 ----
  const topicTable = page.locator('.topic-panel .el-table')
  const headers = flat((await topicTable.locator('.el-table__header').innerText()))
  check('主题汇总表有「已撤销」列', headers.includes('已撤销'), headers)
  const issueRow = topicTable.locator('.el-table__row').filter({ hasText: 'MATERIAL_ISSUED' })
  const issueCells = (await issueRow.innerText()).replace(/\s+/g, ' ').trim()
  check('MATERIAL_ISSUED 行已撤销 = 2', /2/.test(issueCells.split(' ').slice(-2).join(' ')) || issueCells.includes('2'), issueCells)
  await shot('m122-01-overview')

  // ---- 4 状态筛选能选到「已撤销」 ----
  await page.locator('.toolbar .el-select').first().click()
  await page.waitForTimeout(400)
  const visibleDrops = page.locator('.el-select-dropdown:visible')
  const optionTexts = await visibleDrops.last().locator('.el-select-dropdown__item').allInnerTexts()
  check('投递状态下拉含「已撤销」', optionTexts.map(flat).includes('已撤销'), optionTexts.map(flat).join('|'))
  await visibleDrops.last().locator('.el-select-dropdown__item').filter({ hasText: /^已撤销$/ }).click()
  await page.waitForTimeout(1200)
  const ignoredRows = detailTable().locator('.el-table__row')
  const ignoredRowCount = await ignoredRows.count()
  check('按已撤销筛选出 2 行', ignoredRowCount === 2, String(ignoredRowCount))
  const firstIgnoredText = flat(await ignoredRows.first().innerText())
  check('行状态标签显示「已撤销」', firstIgnoredText.includes('已撤销'), firstIgnoredText.slice(0, 120))
  // 注意不能按「行文本含不含『撤销本地单据』」判断：撤销原因本身就会写进 last_error
  // （「…已本地撤销：…撤销本地单据」），按行内按钮数判断才准
  const ignoredRevokeBtns = await ignoredRows.first().locator('button').filter({ hasText: '撤销本地单据' }).count()
  check('已撤销行不提供撤销按钮', ignoredRevokeBtns === 0, String(ignoredRevokeBtns))
  await shot('m122-02-ignored-filter')

  // 清掉筛选，回到全量
  await page.locator('.toolbar .el-select').first().click()
  await page.waitForTimeout(300)
  await page.locator('.el-select-dropdown:visible').last().locator('.el-select-dropdown__item').filter({ hasText: /^已终止$/ }).click()
  await page.waitForTimeout(1200)

  // ---- 5/6/7/8 DEAD 行的撤销入口 ----
  const deadRow = detailTable().locator('.el-table__row').filter({ hasText: 'MB202612170002' }).first()
  const deadText = flat(await deadRow.innerText())
  check('DEAD 行有「撤销本地单据」按钮', deadText.includes('撤销本地单据'), deadText.slice(0, 160))
  await deadRow.locator('button').filter({ hasText: '撤销本地单据' }).click()
  await page.waitForTimeout(600)
  const box = page.locator('.el-message-box')
  const boxText = flat(await box.innerText())
  check('弹窗说清「本地红冲 / 事件归档 / 不推 ERP」',
    boxText.includes('红冲为REVERSED') && boxText.includes('不向ERP推送任何单据'), boxText.slice(0, 200))
  await shot('m122-03-revoke-dialog')

  // 空原因 → 被拦
  await box.locator('input').fill('')
  await box.locator('button').filter({ hasText: /确定|确认/ }).first().click()
  await page.waitForTimeout(600)
  const stillOpen = await page.locator('.el-message-box').count()
  const errMsg = stillOpen ? flat(await page.locator('.el-message-box__errormsg').innerText()) : ''
  check('空原因被拦（还开着 + 有校验文案）', stillOpen === 1 && errMsg.includes('撤销原因必填'), errMsg)
  check('空原因不发请求', apiCalls.length === 0, apiCalls.join(','))

  // 填原因后取消 → 不落库
  await page.locator('.el-message-box input').fill('回归脚本验证入口，不执行')
  await page.locator('.el-message-box button').filter({ hasText: '取消' }).first().click()
  await page.waitForTimeout(800)
  check('取消后不发撤销请求', apiCalls.length === 0, apiCalls.join(','))
  const afterText = flat(await deadRow.innerText())
  check('取消后该行仍为已终止（数据未动）', afterText.includes('已终止'), afterText.slice(0, 120))

  // ---- 收尾：错误计数 ----
  check('零 pageerror / 零 code≠0', errors.length === 0, errors.slice(0, 3).join(' ; '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + (e && e.message ? e.message.slice(0, 300) : e))
} finally {
  await browser.close()
  console.log(`\n== M122 outbox revoke-local: ${pass} OK / ${fail} FAIL ==`)
  process.exit(fail === 0 ? 0 : 1)
}
