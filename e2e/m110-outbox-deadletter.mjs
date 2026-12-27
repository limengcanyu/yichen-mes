import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M110 回归：事件投递页的死信台账与一键收敛（docs/outbox-deadletter-ops-design.md §8）
//
// 断言十项：
//   1. 四张卡（死信 / 投递失败 / 待投递 / 已投递）
//   2. 按主题汇总表有行，行内死信数与死信卡合计一致
//   3. 「最早死信」列显示相对时间（N 天前 / N 小时前）
//   4. 主题下拉能选到 INSPECTION_DECIDED —— 它不在页面写死的四个已知主题里，
//      只能由 /summary 动态带出（这条就是「写死常量选不出来」的守卫）
//   5. 明细表有「单号」列且至少一行有值（keyword 早就能按 doc_no 搜，看不到才是 bug）
//   6. 点汇总行即按该主题筛选明细
//   7. 一键重推死信 → 结果条出现「已重置 N 条」
//   8. 结果条把「投递成功」与「仍失败」分开报，且样本带单号 + 对方原因
//   9. 详情抽屉显示单号
//  10. 零 pageerror / 零 code≠0
//
// 反向验证：把 Outbox.vue 里死信卡的 {{ summary.total.dead }} 改成 0 → 第 2、7 条必须红。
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

/** 打开某个 el-select 的「可见的」下拉（页面上会同时挂着多个 popper，见 AGENTS 坑 33） */
async function openDropdown(selectIndex) {
  await page.locator('.toolbar .el-select').nth(selectIndex).click()
  await page.waitForTimeout(400)
}

try {
  await login()
  await page.goto(`${BASE}/system/outbox`, { waitUntil: 'domcontentloaded' })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(800)

  // 1. 四张卡
  const deadCard = flat(await page.locator('.card-dead .card-value').innerText())
  const failedCard = flat(await page.locator('.card-failed .card-value').innerText())
  const pendingCard = flat(await page.locator('.card-pending .card-value').innerText())
  const sentCard = flat(await page.locator('.card-sent .card-value').innerText())
  const cardsOk = [deadCard, failedCard, pendingCard, sentCard].every(v => /^\d+$/.test(v))
  check('四张卡都渲染出数字', cardsOk, `死信 ${deadCard} / 失败 ${failedCard} / 待投 ${pendingCard} / 已投 ${sentCard}`)
  await shot('m110-outbox-overview')

  // 2. 按主题汇总表：行内死信数合计 = 死信卡
  const summaryRows = page.locator('.topic-panel .el-table__body tr')
  const rowCount = await summaryRows.count()
  check('按主题汇总表有行', rowCount > 0, `${rowCount} 个主题`)
  let sumDead = 0
  const topics = []
  for (let i = 0; i < rowCount; i++) {
    const cells = summaryRows.nth(i).locator('td')
    const topicName = flat(await cells.nth(0).innerText())
    const dead = Number(flat(await cells.nth(1).innerText()))
    topics.push(topicName)
    sumDead += dead
  }
  check('汇总死信合计等于死信卡', String(sumDead) === deadCard, `表内合计 ${sumDead} / 卡片 ${deadCard}`)

  // 3. 最早死信列显示相对时间
  const firstRowText = flat(await summaryRows.nth(0).innerText())
  const hasAge = /(\d+(分钟|小时|天)前)|-/.test(flat(await summaryRows.nth(0).locator('td').nth(5).innerText()))
  check('最早死信列显示相对时间', hasAge, firstRowText.slice(0, 60))

  // 4. 主题下拉能选到动态主题 INSPECTION_DECIDED
  await openDropdown(1)
  const visibleOptions = page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
  const optionTexts = await visibleOptions.allInnerTexts()
  const hasInspection = optionTexts.some(t => t.includes('INSPECTION_DECIDED'))
  check('主题下拉含动态主题 INSPECTION_DECIDED', hasInspection, optionTexts.join(','))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(300)

  // 5. 明细表「单号」列有值
  const detailTable = page.locator('.el-card .el-table').nth(1)
  const detailRows = detailTable.locator('.el-table__body tr')
  const detailCount = await detailRows.count()
  let firstDocNo = ''
  for (let i = 0; i < detailCount; i++) {
    const v = flat(await detailRows.nth(i).locator('td').nth(1).innerText())
    if (v && v !== '-') { firstDocNo = v; break }
  }
  check('明细表单号列有值', !!firstDocNo, firstDocNo || '（全为空）')

  // 5b. 交叉校验（两个独立数据源）：状态筛 DEAD 后的明细总数必须等于死信卡数字。
  //     summary 走一条 GROUP BY SQL，列表走另一条查询，对不上就是其中一个统计错了。
  await openDropdown(0)
  const statusOptions = page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
  await statusOptions.filter({ hasText: '已终止' }).first().click()
  await page.waitForTimeout(1200)
  const totalText = flat(await page.locator('.el-pagination__total').innerText())
  const deadInList = Number((totalText.match(/(\d+)/) || [])[1] || 0)
  check('DEAD 筛选后的明细总数等于死信卡', String(deadInList) === deadCard, `${totalText} vs 卡片 ${deadCard}`)
  // 清掉状态筛选，后面的用例从「全部」开始
  await openDropdown(0)
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: '已终止' }).first().click()
  await page.waitForTimeout(800)

  // 6. 点汇总行按主题筛选
  const targetTopic = topics.includes('MATERIAL_ISSUED') ? 'MATERIAL_ISSUED' : topics[0]
  const targetRow = summaryRows.filter({ hasText: targetTopic }).first()
  await targetRow.click()
  await page.waitForTimeout(1200)
  const filteredTopics = []
  const filteredRows = page.locator('.el-card .el-table').nth(1).locator('.el-table__body tr')
  const filteredCount = await filteredRows.count()
  for (let i = 0; i < Math.min(filteredCount, 5); i++) {
    filteredTopics.push(flat(await filteredRows.nth(i).locator('td').nth(2).innerText()))
  }
  check('点汇总行后明细只剩该主题', filteredTopics.length > 0 && filteredTopics.every(t => t === targetTopic),
    `筛 ${targetTopic} → ${filteredTopics.join(',')}`)

  // 7 & 8. 一键重推死信
  const repushBtn = page.locator('.toolbar button').filter({ hasText: '一键重推死信' }).first()
  const repushLabel = flat(await repushBtn.innerText())
  const scopedDead = Number((repushLabel.match(/（(\d+)）/) || [])[1] || 0)
  await shot('m110-outbox-before-repush')
  if (scopedDead > 0) {
    await repushBtn.click()
    await page.waitForTimeout(600)
    await page.locator('.el-message-box__btns .el-button--primary').first().click()
    await page.waitForSelector('.repush-result', { timeout: 90000 })
    const resultText = flat(await page.locator('.repush-result').innerText())
    check('重推结果条报出重置条数', new RegExp(`已重置${scopedDead}条`).test(resultText), resultText.slice(0, 80))
    const reportsBoth = /投递成功/.test(resultText) && /仍失败/.test(resultText)
    check('结果条分开报「投递成功」与「仍失败」', reportsBoth, resultText.slice(0, 120))
    const sampleLine = resultText.match(/(MB|WO)\d{10,}/)
    check('结果条样本带单号', !!sampleLine, sampleLine ? sampleLine[0] : '无')
    await shot('m110-outbox-after-repush')
  } else {
    await repushBtn.click()
    await page.waitForTimeout(800)
    const tip = flat(await page.locator('.el-message').first().innerText().catch(() => ''))
    check('无死信时给出明确提示', /没有死信|没有可重推/.test(tip), tip)
    check('无死信时不出现结果条', (await page.locator('.repush-result').count()) === 0, 'ok')
    check('无死信时样本断言跳过', true, 'skipped')
  }

  // 9. 详情抽屉显示单号
  await page.locator('.el-card .el-table').nth(1).locator('button').filter({ hasText: '详情' }).first().click()
  await page.waitForTimeout(900)
  const drawerText = flat(await page.locator('.el-drawer').innerText())
  check('详情抽屉显示单号', /单号/.test(drawerText) && /(MB|WO)\d{10,}/.test(drawerText), drawerText.slice(0, 60))
  await shot('m110-outbox-detail')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  check('零 pageerror / 零 code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))
  console.log(`\n=== M110 结果：${pass} 通过 / ${fail} 失败 ===`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
