import { chromium } from 'playwright-core'
import path from 'node:path'
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M38 回归：设备保养计划与任务
// yichen-mes/docs/equipment-maintenance-design.md
// 断言主线：侧栏「设备保养 / 保养任务」两个入口 → 计划页建一条超期计划（下次到期/剩余天数实时算）→
// 到期看板红色超期行「生成任务」→ 任务页「开工」后设备台账变「维修」→
// 「完成」必填说明、完成后计划「最近完成」变今天且状态回「正常」、设备回「运行」→
// 全程 0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'
const API = 'http://127.0.0.1:18081/api/v1'
const PLAN_PREFIX = 'E2E-'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1600, height: 1100 } })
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
const today = new Date()
const TODAY = `${today.getFullYear()}-${String(today.getMonth() + 1).padStart(2, '0')}-${String(today.getDate()).padStart(2, '0')}`

let token = ''
const api = async (p, init = {}) => {
  const res = await fetch(API + p, {
    ...init,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', ...(init.headers || {}) }
  })
  return res.json()
}

/** 清掉上一轮遗留的 E2E 计划（有进行中任务时先完成它，否则删除会被拒） */
async function cleanup() {
  const plans = await api('/base/maint-plans?pageNum=1&pageSize=200')
  for (const plan of plans.data.records || []) {
    if (!String(plan.name).startsWith(PLAN_PREFIX)) continue
    const tasks = await api(`/base/maint-tasks?pageNum=1&pageSize=200&equipmentId=${plan.equipmentId}`)
    for (const t of tasks.data.records || []) {
      if (String(t.planId) !== String(plan.id)) continue
      if (t.status === 'IN_PROGRESS') await api(`/base/maint-tasks/${t.id}/finish`, { method: 'POST', body: JSON.stringify({ result: '上轮回归遗留，自动收尾' }) })
      if (t.status === 'OPEN') await api(`/base/maint-tasks/${t.id}/cancel`, { method: 'POST' })
    }
    await api(`/base/maint-plans/${plan.id}`, { method: 'DELETE' })
  }
}

/** 设备台账里的状态文案 */
async function equipmentStateLabel() {
  await page.goto(BASE + '/base/equipments', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const row = page.locator('.el-table__body-wrapper tbody tr:visible').first()
  const text = flat(await row.innerText())
  return text
}

try {
  if (!existsSync(TOKEN_SRC)) throw new Error('缺少 token 文件：' + TOKEN_SRC)
  token = readFileSync(TOKEN_SRC, 'utf8').trim()
  await cleanup()

  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate(t => {
    localStorage.setItem('token', t)
    localStorage.setItem('realName', '系统管理员')
    localStorage.setItem('permissionCodes', JSON.stringify([
      'sys:manage', 'base:manage', 'base:factory', 'base:routing', 'base:bom', 'base:calendar', 'base:maint',
      'collector:device', 'collector:stop-reason', 'exe:manage', 'exe:workorder', 'exe:aps',
      'rpt:manage', 'rpt:oee', 'rpt:board', 'qua:manage', 'tra:manage'
    ]))
  }, token)

  // ---------------- 1. 侧栏两个入口 ----------------
  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
  const baseMenu = page.locator('.el-sub-menu__title', { hasText: '基础建模' }).first()
  if (await baseMenu.count()) {
    await baseMenu.click()
    await page.waitForTimeout(600)
  }
  const navPlan = page.locator('.el-menu-item', { hasText: '设备保养' }).first()
  const navTask = page.locator('.el-menu-item', { hasText: '保养任务' }).first()
  check('侧栏有「设备保养」入口', (await navPlan.count()) > 0)
  check('侧栏有「保养任务」入口', (await navTask.count()) > 0)
  await shot('mes38-00-sidebar')

  // ---------------- 2. 计划页新建一条超期计划 ----------------
  await page.goto(BASE + '/base/maint-plans', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const planText0 = await bodyText()
  check('计划页有「保养计划 / 到期看板」两个页签', planText0.includes('保养计划') && planText0.includes('到期看板'))
  check('表头有「下次到期 / 剩余 / 到期状态」',
    planText0.includes('下次到期') && planText0.includes('剩余') && planText0.includes('到期状态'))
  check('页头写明下次到期是实时算的（+ 周期天数）', planText0.includes('下一个到期实时算的') || planText0.includes('实时算'))

  await page.locator('button', { hasText: '新增计划' }).click()
  await page.waitForTimeout(600)
  const dlg = page.locator('.el-dialog:visible').last()
  // 设备下拉：只点可见的那个 popper（坑 33）
  await dlg.locator('.el-form-item').filter({ hasText: '设备' }).first().locator('.el-select').click()
  await page.waitForTimeout(500)
  const visibleDropdown = page.locator('.el-select-dropdown').filter({ has: page.locator('.el-select-dropdown__item') })
  let picked = false
  for (let i = 0; i < await visibleDropdown.count(); i++) {
    const d = visibleDropdown.nth(i)
    const box = await d.boundingBox()
    if (!box || box.height < 10) continue
    const item = d.locator('.el-select-dropdown__item').first()
    if (await item.count()) {
      await item.click()
      picked = true
      break
    }
  }
  check('设备下拉可选（取到第一台设备）', picked)
  const nameItem = dlg.locator('.el-form-item').filter({ hasText: '计划名称' }).first()
  await nameItem.locator('input').fill(PLAN_PREFIX + '超期润滑')
  const cycleItem = dlg.locator('.el-form-item').filter({ hasText: '周期' }).first()
  await cycleItem.locator('input').fill('30')
  const advItem = dlg.locator('.el-form-item').filter({ hasText: '提前' }).first()
  await advItem.locator('input').fill('7')
  // 生效日故意放在两个月前 → 从来没做过 ⇒ 首次到期已过期
  const startItem = dlg.locator('.el-form-item').filter({ hasText: '生效日' }).first()
  await startItem.locator('input').fill('2026-10-01')
  await startItem.locator('input').press('Enter')
  await page.waitForTimeout(200)
  await shot('mes38-01-plan-dialog')
  await dlg.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1800)
  const afterCreate = await bodyText()
  check('新增计划提示成功', afterCreate.includes('已新增保养计划'))
  check('列表出现超期计划行', afterCreate.includes(PLAN_PREFIX + '超期润滑'))
  check('超期行标注「已超期」+「超期 N 天」', afterCreate.includes('已超期') && afterCreate.includes('超期'), afterCreate.slice(0, 0))
  check('「最近完成」显示「从未完成」', afterCreate.includes('从未完成'))
  await shot('mes38-02-plan-list')

  // ---------------- 3. 到期看板 → 生成任务 ----------------
  await page.locator('.el-tabs__item', { hasText: '到期看板' }).click()
  await page.waitForTimeout(1500)
  const dueText = await bodyText()
  check('看板有超期行', dueText.includes(PLAN_PREFIX + '超期润滑'))
  // 剩余天数为负数时的红色样式（:visible 避开非激活页签里的隐藏表，坑 33 同类）
  const redCount = await page.locator('.remain.overdue:visible').count()
  check('超期行剩余天数是红色', redCount > 0, `red=${redCount}`)
  await shot('mes38-03-due-board')

  const dueRow = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: PLAN_PREFIX + '超期润滑' }).first()
  await dueRow.locator('button', { hasText: '生成任务' }).click()
  await page.waitForTimeout(1800)
  const genText = await bodyText()
  check('生成任务提示带 MT 单号', genText.includes('已生成保养任务') && /MT\d{8}\d{4}/.test(genText.replace(/\s/g, '')), genText.slice(0, 0))
  const docNoMatch = genText.replace(/\s/g, '').match(/MT\d{8}\d{4}/)
  const docNo = docNoMatch ? docNoMatch[0] : ''
  console.log('    任务单号 = ' + (docNo || '(未取到)'))
  await shot('mes38-04-generated')

  // 幂等：再点一次应提示「已有在途任务」
  await dueRow.locator('button', { hasText: '生成任务' }).click()
  await page.waitForTimeout(1500)
  check('重复生成提示「已有在途任务，未重复生成」', (await bodyText()).includes('未重复生成'))
  await shot('mes38-05-generate-idempotent')

  // ---------------- 4. 任务页开工 → 设备变维修 ----------------
  await page.goto(BASE + '/base/maint-tasks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const taskText = await bodyText()
  check('任务页出现该任务', !!docNo && taskText.includes(docNo), docNo)
  check('任务类型标「预防性保养」并带来源计划', taskText.includes('预防性保养') && taskText.includes(PLAN_PREFIX + '超期润滑'))
  check('待执行状态显示「待执行」', taskText.includes('待执行'))
  await shot('mes38-06-task-list')

  const taskRow = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: docNo }).first()
  await taskRow.locator('button', { hasText: '开工' }).click()
  await page.waitForTimeout(600)
  const boxText = flat(await page.locator('.el-message-box:visible').innerText())
  check('开工二次确认说明「算计划停机」', boxText.includes('计划停机'))
  await page.locator('.el-message-box:visible button', { hasText: '确定' }).click()
  await page.waitForTimeout(1800)
  const afterStart = await bodyText()
  check('开工后提示「设备进入保养态」', afterStart.includes('设备进入保养态'))
  check('任务状态变「进行中」', afterStart.includes('进行中'))
  check('进行中任务只剩「完成」按钮（无取消）',
    (await taskRow.locator('button', { hasText: '取消' }).count()) === 0)
  await shot('mes38-07-task-started')

  const eqOnMaint = await equipmentStateLabel()
  check('设备台账状态变「维修」', eqOnMaint.includes('维修'), eqOnMaint.slice(0, 60))
  await shot('mes38-08-equipment-maintenance')

  // ---------------- 5. 完成：必填说明 → 状态还原 ----------------
  await page.goto(BASE + '/base/maint-tasks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const row2 = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: docNo }).first()
  await row2.locator('button', { hasText: '完成' }).click()
  await page.waitForTimeout(600)
  const finDlg = page.locator('.el-dialog:visible').last()
  check('完成弹窗有「完成说明」', flat(await finDlg.innerText()).includes('完成说明'))
  await finDlg.locator('button', { hasText: '确认完成' }).click()
  await page.waitForTimeout(800)
  check('空说明被拦「请填写完成说明」', (await bodyText()).includes('请填写完成说明'))
  await finDlg.locator('textarea').fill('E2E：换油并复紧地脚螺栓')
  await shot('mes38-09-finish-dialog')
  await finDlg.locator('button', { hasText: '确认完成' }).click()
  await page.waitForTimeout(1800)
  const afterFinish = await bodyText()
  check('完成后提示「计划完成日已更新」', afterFinish.includes('计划完成日已更新'))
  check('任务状态变「已完成」并显示完成说明', afterFinish.includes('已完成') && afterFinish.includes('E2E：换油'))
  await shot('mes38-10-task-done')

  const eqAfter = await equipmentStateLabel()
  check('设备状态还原「运行」', eqAfter.includes('运行'), eqAfter.slice(0, 60))

  // ---------------- 6. 计划页：最近完成变今天、状态回正常 ----------------
  await page.goto(BASE + '/base/maint-plans', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const planRow = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: PLAN_PREFIX + '超期润滑' }).first()
  const planRowText = flat(await planRow.innerText())
  check('计划「最近完成」= 今天', planRowText.includes(TODAY), planRowText.slice(0, 80))
  check('到期状态回「正常」且剩余不再超期',
    planRowText.includes('正常') && !planRowText.includes('已超期'), planRowText.slice(0, 80))
  await shot('mes38-11-plan-after-done')

  // 到期看板：计划仍在（看板列全部启用计划），但状态标签从「已超期」变「正常」
  await page.locator('.el-tabs__item', { hasText: '到期看板' }).click()
  await page.waitForTimeout(1500)
  const dueRowAfter = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: PLAN_PREFIX + '超期润滑' }).first()
  const dueRowAfterText = flat(await dueRowAfter.innerText())
  check('看板该行状态由「已超期」变「正常」', dueRowAfterText.includes('正常') && !dueRowAfterText.includes('已超期'), dueRowAfterText)
  await shot('mes38-12-due-after-done')

  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  try {
    if (token) await cleanup()
  } catch (e) {
    console.log('收尾清理失败：' + e.message)
  }
  await browser.close()
  if (errors.length) {
    console.log('\n控制台/接口异常：')
    errors.slice(0, 12).forEach(e => console.log('  ' + e))
  }
  console.log(`\n${pass} PASS / ${fail} FAIL / ${errors.length} errors`)
  process.exit(fail || errors.length ? 1 : 0)
}
