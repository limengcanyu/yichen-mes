import { chromium } from 'playwright-core'
import path from 'node:path'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M42 回归：保养计划到期自动生成任务
// yichen-mes/docs/maint-auto-generate-design.md
// 断言主线：侧栏入口 → 计划页新增「自动生成」列 → 顶部口径说明读得通 → 「立即按计划生成」返回统计
// → 弹窗开关联动「提前生成(天)」→ 到期看板说明区分「标色 / 自动开单」→ 0 pageerror / 0 code≠0。
// 造数由真机验收时写库（计划「M42验收-月度保养」已开自动生成且已生成过任务，所以二次生成应落「复用」）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'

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
const rows = () => page.locator('.el-table__body-wrapper tbody tr')

const token = readFileSync(TOKEN_SRC, 'utf8').trim()

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate(t => {
    localStorage.setItem('token', t)
  }, token)

  // 1. 进计划页（直接进页面：侧栏在 layout 里一起渲染，不必先过首页）
  await page.goto(BASE + '/base/maint-plans', { waitUntil: 'domcontentloaded' })
  await page.waitForSelector('.el-table__body-wrapper tbody tr', { timeout: 20000 })
  await page.waitForTimeout(900)
  let text = await bodyText()

  // 1.1 侧栏入口（.el-menu 而不是整页文本：避免「页面标题也叫设备保养」造成的假绿）
  const menuText = flat(await page.locator('.el-menu').first().innerText())
  check('侧栏有「设备保养」入口', menuText.includes('设备保养'), menuText.slice(0, 80))
  await shot('mes42-00-sidebar')

  // 3. 新列与说明
  const headers = await page.locator('.el-table__header-wrapper th').allInnerTexts()
  check('计划列表新增「自动生成」列', headers.some(h => flat(h) === '自动生成'), flat(headers.join('|')).slice(0, 120))
  check('顶部说明区分「标色」与「自动开单」', text.includes('只影响页面标色') && text.includes('什么时候自动开单'))
  check('有「立即按计划生成」按钮', await page.getByRole('button', { name: '立即按计划生成' }).count() > 0)

  // 4. 验收计划行显示自动生成标签
  const targetRow = rows().filter({ hasText: 'M42验收-月度保养' }).first()
  const rowText = flat(await targetRow.innerText())
  check('开自动生成的计划行显示「提前0天」', rowText.includes('提前0天'), rowText.slice(0, 140))
  const manualRow = rows().first()
  check('未开自动生成的行显示「手动」', flat(await manualRow.innerText()).includes('手动') || (await page.locator('.manual').count()) > 0)
  await shot('mes42-01-plans')

  // 5. 立即按计划生成（今天之前已生成过 → 必须落「复用」而不是再开一张）
  await page.getByRole('button', { name: '立即按计划生成' }).click()
  await page.waitForSelector('.el-message--success', { timeout: 15000 })
  const msg1 = flat(await page.locator('.el-message--success').first().innerText())
  check('批量生成返回统计', msg1.includes('按计划生成完成') && msg1.includes('共扫'), msg1)
  check('二次生成落「复用」而非重复开单', msg1.includes('复用1张'), msg1)
  await shot('mes42-02-generate')
  await page.waitForTimeout(1200)

  // 6. 弹窗开关联动
  await page.getByRole('button', { name: '新增计划' }).click()
  await page.waitForSelector('.el-dialog', { timeout: 8000 })
  await page.waitForTimeout(500)
  let dlg = flat(await page.locator('.el-dialog').innerText())
  check('弹窗有「自动生成」开关', dlg.includes('自动生成'))
  check('默认不开时隐藏「提前生成(天)」', !dlg.includes('提前生成(天)'))

  await page.locator('.el-dialog .el-switch').first().click()
  await page.waitForTimeout(400)
  dlg = flat(await page.locator('.el-dialog').innerText())
  check('打开开关后出现「提前生成(天)」', dlg.includes('提前生成(天)'))
  await shot('mes42-03-dialog')

  await page.locator('.el-dialog .el-switch').first().click()
  await page.waitForTimeout(400)
  dlg = flat(await page.locator('.el-dialog').innerText())
  check('关掉开关后「提前生成(天)」消失', !dlg.includes('提前生成(天)'))
  await page.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(600)

  // 7. 到期看板说明
  await page.getByRole('tab', { name: '到期看板' }).click()
  await page.waitForTimeout(1200)
  text = await bodyText()
  check('看板说明区分「标色 / 自动开单」两套口径', text.includes('看板标色与自动开单是两套口径'))
  check('看板仍可单条「生成任务」', await page.getByRole('button', { name: '生成任务' }).count() > 0)
  await shot('mes42-04-due')

  // 8. 结论
  const realErrors = errors.filter(e => !e.includes('favicon'))
  check('0 pageerror / 0 console.error', !realErrors.some(e => e.startsWith('pageerror') || e.startsWith('console')),
    realErrors.slice(0, 3).join(' | '))
  check('0 接口 code≠0', !realErrors.some(e => e.startsWith('api')), realErrors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('mes42-99-error').catch(() => {})
} finally {
  await browser.close()
}

console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
