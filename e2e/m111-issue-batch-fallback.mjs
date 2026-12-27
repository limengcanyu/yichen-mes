import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M111 回归：领料出库批次降级与回写的「可见证据」（docs/issue-batch-fallback-design.md §7）
//
// 本期后端改完、前端零改动，所以 e2e 不是在验新控件，而是验「降级真的落地了、用户看得见」：
//   1. 领料单 MB202612160008 的详情里，批次列显示 ERP 批次（C-… / DEFAULT），
//      不再是 MES 自造的 MAT-002-20261216-9001 —— 这是回写的直接证据
//   2. 同一行的成本列有金额，不显示「未回填」—— 降级出库后成本照常回写
//   3. 事件投递页「最近结果」里能看到「批次降级 N 行」—— 运维知道系统换过方式
//   4. 零 pageerror / 零 code≠0
//
// 反向验证：把 MaterialCostRecorder.recordIssuedBatch 里的 setBatch 调用注释掉（或把
// batch_id = NULL 改坏），重推后第 1 条必须红。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

/** 真机自愈的单号：MAT-002 需求 95 < ERP 可用 157，重推后应已出库并回写批次 */
const DOC_NO = process.env.M111_DOC || 'MB202612160008'
/** 该单原本的 MES 自造批次，回写后不该再出现 */
const MES_BATCH = process.env.M111_MES_BATCH || 'MAT-002-20261216-9001'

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

await login()

// ---------- 1、2. 领料详情：批次已回写、成本已回填 ----------
await page.goto(`${BASE}/execution/issues`, { waitUntil: 'domcontentloaded' })
await page.waitForTimeout(1200)
await page.locator('input[placeholder="单号 / 工单号"]').fill(DOC_NO)
await page.locator('button').filter({ hasText: /^查询$/ }).first().click()
await page.waitForTimeout(1200)

const row = page.locator('.el-table__row').filter({ hasText: DOC_NO }).first()
check(`列表能查到领料单 ${DOC_NO}`, await row.count() > 0)

// 打开详情（点「详情」按钮；找不到就直接点单号）
const detailBtn = row.locator('button').filter({ hasText: /详情/ }).first()
if (await detailBtn.count() > 0) {
  await detailBtn.click()
} else {
  await row.locator('td').first().click()
}
await page.waitForTimeout(1500)

// Element Plus 的抽屉在关闭后仍留在 DOM 里，按 `.el-drawer` 取第一个会抓到看不见的那个，
// innerText 为空 —— M111 第一版就这么误报过。必须限定「可见」的抽屉。
const drawer = page.locator('.el-drawer:visible').first()
const drawerText = flat(await drawer.innerText())
await shot('m111-issue-detail')

check('批次列显示 ERP 批次（C- 开头或 DEFAULT）',
  /C-\d|DEFAULT/.test(drawerText), drawerText.slice(0, 120))
check('批次列不再是 MES 自造批次', !drawerText.includes(MES_BATCH), MES_BATCH + ' 仍出现则为回写缺失')
check('成本已回填（不显示「未回填」）', !drawerText.includes('未回填'))

// 关掉抽屉
await page.keyboard.press('Escape')
await page.waitForTimeout(600)

// ---------- 3. 事件投递页：最近结果能看到降级 ----------
await page.goto(`${BASE}/system/outbox`, { waitUntil: 'domcontentloaded' })
await page.waitForTimeout(1500)
await shot('m111-outbox-last-error')

const bodyText = flat(await page.locator('body').innerText())
check('投递页能打开且不是空页', bodyText.includes('事件投递') || bodyText.includes('死信') || bodyText.includes('已投递'))

// 点 MATERIAL_ISSUED 汇总行筛明细，再进详情看「最近结果」
const topicRow = page.locator('.el-table__row').filter({ hasText: 'MATERIAL_ISSUED' }).first()
if (await topicRow.count() > 0) {
  await topicRow.click()
  await page.waitForTimeout(1200)
}
const anyDetail = page.locator('button').filter({ hasText: /详情/ }).first()
if (await anyDetail.count() > 0) {
  await anyDetail.click()
  await page.waitForTimeout(1200)
}
const pageAfter = flat(await page.locator('body').innerText())
check('「最近结果」出现「批次降级」（说明系统换过出库方式并留了痕）',
  pageAfter.includes('批次降级'), pageAfter.includes('批次降级') ? '' : '可能该批事件已被 M110 重推过、说明未落库')
await shot('m111-outbox-detail')

// ---------- 4. 零错误 ----------
check('零 pageerror / 零 code≠0', errors.length === 0, errors.slice(0, 4).join(' | '))

await browser.close()
console.log(`\nM111 e2e: ${pass} pass / ${fail} fail`)
process.exit(fail === 0 ? 0 : 1)
