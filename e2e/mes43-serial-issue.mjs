import { chromium } from 'playwright-core'
import path from 'node:path'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M67 回归：领料按序列号指定（原料号 → 成品号闭环）
// yichen-mes/docs/serial-issue-design.md
// 断言主线：侧栏「序列号追溯」入口 → 按工单查 WO202612240004（投料号 F/G、成品号 P001/P002、差 0）
// → 按成品号反查落到产出工单 → 按投料号反查落到领料单 MR202612240001
// → 领料详情有「序列号」列且显示 F/G、可处理为 0 → 新建弹窗列头已是「批次 / 序列号」→ 0 pageerror / 0 code≠0。
// 造数来自真机验收：工单 WO202612240004 领料 MR202612240001（SN2026-M66-F/G），完工报号 SN-M67-P001/P002。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token.txt'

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

const token = readFileSync(TOKEN_SRC, 'utf8').trim()

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate(t => {
    localStorage.setItem('token', t)
  }, token)

  // 1. 追溯页：侧栏入口
  await page.goto(BASE + '/trace/serial', { waitUntil: 'domcontentloaded' })
  await page.waitForSelector('.el-card', { timeout: 20000 })
  await page.waitForTimeout(700)
  const menuText = flat(await page.locator('.el-menu').first().innerText())
  check('侧栏有「序列号追溯」入口', menuText.includes('序列号追溯'), menuText.slice(0, 80))
  check('默认按序列号模式',
    await page.locator('.el-radio-button.is-active').filter({ hasText: '按序列号' }).count() > 0,
    (await page.locator('.el-radio-button.is-active').allInnerTexts()).join('|'))
  await shot('mes43-00-trace-empty')

  // 2. 按工单查
  await page.getByRole('radio', { name: '按工单号' }).click().catch(async () => {
    await page.getByText('按工单号', { exact: true }).click()
  })
  await page.locator('input[placeholder*="工单号"]').fill('WO202612240004')
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForSelector('.el-descriptions', { timeout: 20000 })
  await page.waitForTimeout(600)
  let text = await bodyText()
  check('工单头显示工单号与成品物料', text.includes('WO202612240004') && text.includes('SN-TEST-01'))
  check('已报工序列号 2 件', text.includes('已报工序列号2件'), text.slice(0, 120))
  check('数量差（报工 − 号数）为 0', text.includes('数量差（报工−号数）0') || text.includes('数量差（报工−号数）0.0000'))
  check('领用的组件序列号含 F / G', text.includes('SN2026-M66-F') && text.includes('SN2026-M66-G'))
  check('报工的成品序列号含 P001 / P002', text.includes('SN-M67-P001') && text.includes('SN-M67-P002'))
  check('提示去 ERP 看件级链路', text.includes('件级链路') && text.includes('ERP'))
  check('组件表带领料单号', text.includes('MR202612240001'))
  await shot('mes43-01-trace-by-order')

  // 3. 按成品号反查
  await page.getByText('按序列号', { exact: true }).click()
  await page.locator('input[placeholder*="成品号"]').fill('SN-M67-P001')
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1200)
  text = await bodyText()
  check('成品号反查到产出工单', text.includes('SN-M67-P001') && text.includes('产出工单') && text.includes('WO202612240004'))
  check('成品号不是领来的料（显示兜底文案）', text.includes('不是MES领的料'))
  check('成品号带同工单兄弟号', text.includes('同工单兄弟成品号') && text.includes('SN-M67-P002'))
  await shot('mes43-02-trace-by-product')

  // 4. 按投料号反查
  await page.locator('input[placeholder*="成品号"]').fill('SN2026-M66-F')
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1200)
  text = await bodyText()
  check('投料号反查到领料单', text.includes('SN2026-M66-F') && text.includes('MR202612240001'))
  check('投料号带所属工单', text.includes('WO202612240004'))
  // F 号在真机里同时是 M66 工单 WO202612240003 的报工成品、又被 M67 工单当组件领用：
  // 追溯页必须两个身份同时显示，这是「一料一号、可复用」的正确行为，不是兜底文案。
  check('同号两身份并存（产出 WO...0003 / 领用 WO...0004）',
    text.includes('WO202612240003') && text.includes('WO202612240004'))
  await shot('mes43-03-trace-by-component')

  // 5. 领料详情：序列号列
  await page.goto(BASE + '/execution/issues', { waitUntil: 'domcontentloaded' })
  await page.waitForSelector('.el-table__body-wrapper tbody tr', { timeout: 20000 })
  await page.locator('input[placeholder="单号 / 工单号"]').fill('MR202612240001')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)
  const row = page.locator('.el-table__body-wrapper tbody tr').filter({ hasText: 'MR202612240001' }).first()
  check('领料台账能按单号搜到该单', await row.count() > 0)
  await row.getByRole('button', { name: '详情' }).click()
  await page.waitForSelector('.el-drawer__body .detail-table', { timeout: 20000 })
  await page.waitForTimeout(800)
  const drawerHeaders = await page.locator('.el-drawer__body .detail-table th').allInnerTexts()
  check('详情明细新增「序列号」列', drawerHeaders.some(h => flat(h) === '序列号'), flat(drawerHeaders.join('|')).slice(0, 160))
  const drawerText = flat(await page.locator('.el-drawer__body').innerText())
  check('详情显示两件投料号', drawerText.includes('SN2026-M66-F') && drawerText.includes('SN2026-M66-G'))
  check('详情显示已退 / 已报废 / 可处理三列', drawerText.includes('已退') && drawerText.includes('已报废') && drawerText.includes('可处理'))
  await shot('mes43-04-issue-detail')
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)

  // 6. 新建弹窗：列头已是「批次 / 序列号」双模
  await page.getByRole('button', { name: '新建领料单' }).click()
  await page.waitForSelector('.el-drawer__body .el-table th', { timeout: 20000 })
  await page.waitForTimeout(700)
  const formHeaders = await page.locator('.el-drawer__body .el-table th').allInnerTexts()
  check('新建弹窗列头为「批次 / 序列号」', formHeaders.some(h => flat(h).includes('批次/序列号')), flat(formHeaders.join('|')).slice(0, 140))
  await shot('mes43-05-issue-form')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('mes43-99-error')
} finally {
  check('无 pageerror / console.error', errors.filter(x => !x.includes('favicon')).length === 0, errors.slice(0, 3).join(' ; '))
  check('无接口 code≠0', errors.filter(x => x.startsWith('api ')).length === 0, errors.filter(x => x.startsWith('api ')).slice(0, 3).join(' ; '))
  await browser.close()
  console.log(`\nM67 回归：${pass} OK / ${fail} FAIL`)
  process.exit(fail === 0 ? 0 : 1)
}
