import { chromium } from 'playwright-core'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M118 回归：委外工序五列（docs/subcontract-operation-design.md）
// 断言要点：
//  1. 未勾「委外加工」时，外协供应商/加工费单价/外协提前期三段不应出现在弹窗（visibleWhen 生效）；
//  2. 勾上后三段出现，供应商是远程下拉（实时调 ERP），选中后保存，列表「委外」列显示「供应商 · ¥单价/件」；
//  3. 再编辑取消勾选并保存，四列必须真正清零（updateById 跳 null 的老毛病），列表回到「—」。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'
const OP_NAME = '外协热处理'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 } })
page.setDefaultTimeout(15000)
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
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
const SHOT_DIR = path.join(path.dirname(fileURLToPath(import.meta.url)), 'ui-shots')
await fs.mkdir(SHOT_DIR, { recursive: true })
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })
const row = () => page.locator('.el-table__row').filter({ hasText: OP_NAME }).first()
const itemByLabel = label => page.locator('.el-dialog .el-form-item').filter({ hasText: label }).first()

// 取「可见」的下拉面板（坑 33：页面上常同时挂着多个 .el-select-dropdown）
async function pickOption(text) {
  const panels = page.locator('.el-select-dropdown')
  for (let i = 0; i < await panels.count(); i++) {
    const p = panels.nth(i)
    const box = await p.boundingBox()
    if (!box || box.height === 0) continue
    const opt = p.locator('.el-select-dropdown__item').filter({ hasText: text }).first()
    if (await opt.count()) { await opt.click(); return true }
  }
  return false
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', USER)
  await page.fill('input[placeholder="请输入密码"]', PASS)
  await page.locator('button.submit').click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 20000 })
  check('登录成功', !page.url().includes('/login'))

  await page.goto(BASE + '/base/operations', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('工序行存在', await row().count() > 0, OP_NAME)

  // ---------- 场景一：未勾时不出现三字段 ----------
  await row().getByRole('button', { name: '编辑' }).click()
  await page.waitForSelector('.el-dialog', { state: 'visible' })
  check('未勾委外时无「外协供应商」', await itemByLabel('外协供应商').count() === 0)
  check('未勾委外时无「加工费单价」', await itemByLabel('加工费单价').count() === 0)

  // ---------- 场景二：勾上出三字段、远程选供应商、保存 ----------
  await itemByLabel('委外加工').locator('.el-switch').click()
  await page.waitForTimeout(300)
  check('勾选后出现「外协供应商」', await itemByLabel('外协供应商').count() === 1)
  check('勾选后出现「加工费单价」', await itemByLabel('加工费单价').count() === 1)
  check('勾选后出现「外协提前期」', await itemByLabel('外协提前期').count() === 1)

  await itemByLabel('外协供应商').locator('.el-select').click()
  await page.keyboard.type('鑫达', { delay: 40 })
  await page.waitForTimeout(1500)
  check('远程下拉命中 ERP 供应商', await pickOption('鑫达五金厂'))

  await itemByLabel('加工费单价').locator('input').fill('15.8')
  await itemByLabel('外协提前期').locator('input').fill('5')
  await page.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1500)
  await shot('m118-outsource-on')
  const onText = (await row().innerText()).replace(/\s+/g, '')
  check('列表委外列显示「鑫达五金厂 · ¥15.8/件」', onText.includes('鑫达五金厂·¥15.8/件'), onText.slice(0, 120))

  // ---------- 场景三：取消勾选保存后真清零 ----------
  await row().getByRole('button', { name: '编辑' }).click()
  await page.waitForSelector('.el-dialog', { state: 'visible' })
  await itemByLabel('委外加工').locator('.el-switch').click()
  await page.waitForTimeout(300)
  check('取消勾选后三字段收起', await itemByLabel('外协供应商').count() === 0)
  await page.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1500)
  await shot('m118-outsource-off')
  const offText = (await row().innerText()).replace(/\s+/g, '')
  check('取消后列表回到「—」', !offText.includes('鑫达五金厂') && offText.includes('—'), offText.slice(0, 120))

  check('无前端错误', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常: ' + e.message)
  await shot('m118-outsource-error').catch(() => {})
} finally {
  await browser.close()
  console.log(`\n结果：pass=${pass} fail=${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
