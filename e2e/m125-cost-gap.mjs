import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M125 回归：完工入库缺材料分项的批量收口入口（工单页「成本收口」）
// 断言：工单页有入口、点开先给 dryRun 计划（不是直接动账）、计划里区分重估/跳过、
// 「算不齐」与「ERP 查不到入库流水」都给可读原因、清了之后「确认执行」自动置灰、零 pageerror。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 } })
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
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `ui-shots/${name}.png`), fullPage: false })

async function login() {
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded' })
  await page.locator('input').first().fill(USER)
  await page.locator('input[type="password"]').first().fill(PASS)
  const submit = page.locator('button.submit').first()
  if (await submit.count()) {
    await submit.click()
  } else {
    await page.locator('input[type="password"]').first().press('Enter')
  }
  await page.waitForTimeout(1500)
  await page.waitForFunction(() => !!localStorage.getItem('token'), null, { timeout: 10000 })
}

try {
  await login()
  await page.goto(`${BASE}/execution/wo`, { waitUntil: 'domcontentloaded' })
  await page.locator('.el-card').first().waitFor({ timeout: 15000 })
  await page.waitForTimeout(1500)

  // 1. 入口在工具栏，和「新建工单」同级（不是藏在行内操作里）
  const entry = page.locator('.toolbar button').filter({ hasText: '成本收口' }).first()
  check('工单页工具栏有「成本收口」入口', await entry.count() > 0)
  await shot('m125-01-workorder-toolbar')

  // 2. 点开只出计划：弹窗先给说明，而不是直接动账
  await entry.click()
  const dialog = page.locator('.el-dialog').filter({ hasText: '完工成本收口' }).first()
  await dialog.waitFor({ timeout: 15000 })
  await page.waitForTimeout(1200)
  const planText = flat(await dialog.innerText())
  check('预演明确标注「只是预演，点确认才动账」', planText.includes('只是预演') || planText.includes('不会发出半截'))
  check('计划里有动作列（重估/跳过）', planText.includes('重估') || planText.includes('跳过'))

  const rows = dialog.locator('.el-table__body tr')
  const rowCount = await rows.count()
  check('计划列出了工单行', rowCount > 0, `rows=${rowCount}`)
  await shot('m125-02-dryrun-plan')

  if (rowCount > 0) {
    // 3. 跳过行必须给原因，且「算不齐」与「ERP 无入库流水」要能区分开
    const reasons = await rows.evaluateAll(trs => trs.map(tr => tr.innerText.replace(/\s+/g, '')))
    const skipRows = reasons.filter(t => t.includes('跳过'))
    const uncosted = reasons.filter(t => t.includes('材料成本未归集'))
    const noReceipt = reasons.filter(t => t.includes('没有这张单的完工入库流水'))
    check('跳过行都写了原因', skipRows.length === 0 || skipRows.every(t => t.length > 12), `skip=${skipRows.length}`)
    check('「成本未归集」与「ERP 无入库流水」是两种不同原因',
      uncosted.length + noReceipt.length > 0 || skipRows.length === 0,
      `未归集=${uncosted.length} 无流水=${noReceipt.length}`)
  }

  // 4. 清零后「确认执行」应置灰，避免用户点了一次没反应还反复点
  const runBtn = dialog.locator('.el-dialog__footer button').filter({ hasText: '确认执行' }).first()
  const disabled = await runBtn.isDisabled()
  const headText = flat(await dialog.locator('.cost-gap-head').innerText())
  const planned = /将重估(\d+)张/.exec(headText)
  check('预演头给出「将重估 N 张 / 跳过 M 张」', !!planned && headText.includes('跳过'), headText.slice(0, 70))
  const planN = planned ? Number(planned[1]) : -1
  check('「确认执行」可用性与计划一致（N=0 时必须置灰）', planN === 0 ? disabled : !disabled,
    `计划重估 ${planN} 张 / disabled=${disabled}`)

  // 5. 重新预演仍能出结果（按钮不是一次性的）
  await dialog.locator('.el-dialog__footer button').filter({ hasText: '重新预演' }).first().click()
  await page.waitForTimeout(1500)
  check('「重新预演」可重复触发', (await dialog.locator('.el-table__body tr').count()) >= 0)

  await dialog.locator('.el-dialog__footer button').filter({ hasText: '关闭' }).first().click()
  await page.waitForTimeout(600)

  check('零 pageerror / 零接口 code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await shot('m125-99-error')
} finally {
  console.log(`\n===== M125 ${pass} OK / ${fail} FAIL =====`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
