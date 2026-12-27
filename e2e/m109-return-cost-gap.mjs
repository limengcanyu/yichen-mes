import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M109 回归：退料成本偏差进台账 + 一键补齐按「原领料单价 × 累计退量」覆盖重算
// （docs/return-cost-gap-design.md §8）
// 造数（脚本外先跑，否则「退料偏差」行不存在）：
//   UPDATE wo_material_issue_line SET returned_cost_amount = 0
//    WHERE id = (SELECT l.id FROM wo_material_issue_line l JOIN wo_material_issue h ON h.id = l.issue_id
//                 WHERE h.doc_no = 'MR202612160003' AND l.line_no = 1);
// 断言：四张卡（领料缺口/退料偏差/在册单据/数量合计）、类型列有「退料偏差」、
//       「退料成本（已回写 → 应回写）」列显示 0.0000 → 80.0000、点一键补齐后
//       结果条出现「纠正退料 1 行」且退料偏差归零、零 pageerror / 零 code≠0。
// 反向验证：把 CostGap.vue 的 gapTypeOf 改成恒返回 'ISSUE' → 第 2、3、4 条必须变红。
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
const bodyText = async () => flat(await page.locator('body').innerText())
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

try {
  await login()

  await page.goto(`${BASE}/execution/cost-gaps`, { waitUntil: 'domcontentloaded' })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(800)

  // 1. 四张卡（M109 把「缺口行数」拆成「领料缺口 / 退料偏差」）
  const before = await bodyText()
  check('四张卡：领料缺口 / 退料偏差 / 在册单据 / 数量合计',
    before.includes('领料缺口') && before.includes('退料偏差') && before.includes('在册单据') && before.includes('数量合计'),
    before.slice(0, 120))

  // 2. 类型列出现「退料偏差」行
  const returnTags = await page.locator('.el-table__body .el-tag', { hasText: '退料偏差' }).count()
  check('表格里有「退料偏差」类型行', returnTags > 0, `标签 ${returnTags} 个`)

  // 3. 退料成本列：已回写 → 应回写
  const headers = flat(await page.locator('.el-table__header').innerText())
  check('表头有「退料成本（已回写 → 应回写）」列', headers.includes('已回写→应回写'), headers.slice(0, 120))

  const rowText = await page.evaluate(() => {
    const rows = Array.from(document.querySelectorAll('.el-table__body tr'))
    const r = rows.find(tr => tr.innerText.includes('MR202612160003'))
    return r ? r.innerText.replace(/\s+/g, ' ') : ''
  })
  check('偏差行显示 已回写 0 → 应回写 80',
    /0\s*→\s*80/.test(rowText), rowText.slice(0, 160))
  await shot('m109-return-cost-gap-before')

  // 4. 一键补齐 → 结果条分「补齐领料 / 纠正退料」
  await page.locator('button').filter({ hasText: '一键补齐' }).first().click()
  await page.waitForTimeout(3000)
  const after = await bodyText()
  check('结果条出现「纠正退料 1 行」', /纠正退料1行/.test(after), after.slice(0, 200))
  check('结果条出现「补齐领料 N 行」', /补齐领料\d+行/.test(after))
  await shot('m109-return-cost-gap-after')

  // 5. 纠正后退料偏差归零
  const returnedCard = await page.evaluate(() => {
    const metrics = Array.from(document.querySelectorAll('.metric'))
    const m = metrics.find(el => el.innerText.includes('退料偏差'))
    return m ? m.innerText.replace(/\s+/g, '') : ''
  })
  check('退料偏差卡归零', /退料偏差0$/.test(returnedCard), returnedCard)
  const returnTagsAfter = await page.locator('.el-table__body .el-tag', { hasText: '退料偏差' }).count()
  check('表格里不再有「退料偏差」行', returnTagsAfter === 0, `标签 ${returnTagsAfter} 个`)

  // 6. 零报错
  check('零 pageerror / console.error', errors.filter(e => !e.startsWith('api ')).length === 0,
    errors.filter(e => !e.startsWith('api ')).slice(0, 2).join(' | '))
  check('零接口 code≠0', errors.filter(e => e.startsWith('api ')).length === 0,
    errors.filter(e => e.startsWith('api ')).slice(0, 2).join(' | '))
} catch (e) {
  check('脚本异常终止：' + e.message, false)
} finally {
  await browser.close()
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  process.exit(fail === 0 ? 0 : 1)
}
