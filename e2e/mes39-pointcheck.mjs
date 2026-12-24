import { chromium } from 'playwright-core'
import path from 'node:path'
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M39 回归：设备点检（点检模板 + 点检单）
// yichen-mes/docs/equipment-pointcheck-design.md
// 断言主线：侧栏两个入口 → 建点检模板（3 个项目）→ 生成点检单（快照）→ 填写结果（必检项/NG 备注校验）→
// 提交 → 提交后不可改 → NG 一键转 M38 维修任务 → 「只看异常未处理」清零 → 维修任务页出现 CORRECTIVE。
// 全程 0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'
const API = 'http://127.0.0.1:18081/api/v1'
const PREFIX = 'E2E-'
const stamp = Date.now().toString().slice(-6)
const EQ_CODE = 'E2E-PC-' + stamp
const TPL_NAME = PREFIX + '班前点检' + stamp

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
const today = new Date()
const TODAY = `${today.getFullYear()}-${String(today.getMonth() + 1).padStart(2, '0')}-${String(today.getDate()).padStart(2, '0')}`

let token = ''
let eqId = null
const api = async (p, init = {}) => {
  const res = await fetch(API + p, {
    ...init,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', ...(init.headers || {}) }
  })
  return res.json()
}

/** 选中「当前可见」的 el-select 下拉里文本匹配的项（坑 33：页面上会挂着多个历史 popper） */
async function pickOption(text) {
  await page.waitForTimeout(400)
  const dropdowns = page.locator('.el-select-dropdown').filter({ has: page.locator('.el-select-dropdown__item') })
  for (let i = 0; i < await dropdowns.count(); i++) {
    const d = dropdowns.nth(i)
    const box = await d.boundingBox()
    if (!box || box.height < 10) continue
    const item = d.locator('.el-select-dropdown__item', { hasText: text }).first()
    if (await item.count()) {
      await item.click()
      return true
    }
  }
  return false
}

/** 清掉上一轮的 E2E 模板/草稿单/设备（已提交的单按设计不能删，靠每轮新设备隔离） */
async function cleanup() {
  const tpls = await api('/base/check-templates?pageNum=1&pageSize=200&keyword=' + encodeURIComponent(PREFIX))
  for (const t of tpls.data?.records || []) {
    const sheets = await api(`/base/check-sheets?pageNum=1&pageSize=100&equipmentId=${t.equipmentId}`)
    for (const s of sheets.data?.records || []) {
      if (s.status === 'DRAFT') await api(`/base/check-sheets/${s.id}`, { method: 'DELETE' })
    }
    await api(`/base/check-templates/${t.id}`, { method: 'DELETE' })
  }
  const eqs = await api('/base/equipments?pageNum=1&pageSize=500')
  for (const e of eqs.data?.records || []) {
    if (String(e.code).startsWith('E2E-PC-')) await api(`/base/equipments/${e.id}`, { method: 'DELETE' })
  }
  const tasks = await api('/base/maint-tasks?pageNum=1&pageSize=200&taskType=CORRECTIVE')
  for (const t of tasks.data?.records || []) {
    if (String(t.title).includes('E2E') && t.status === 'OPEN') await api(`/base/maint-tasks/${t.id}/cancel`, { method: 'POST' })
  }
}

try {
  if (!existsSync(TOKEN_SRC)) throw new Error('缺少 token 文件：' + TOKEN_SRC)
  token = readFileSync(TOKEN_SRC, 'utf8').trim()
  await cleanup()

  // 每轮一台新设备：点检单「同设备同日期同班次唯一」且已提交不可删，用新设备保证可重复回归
  const eq = await api('/base/equipments', {
    method: 'POST',
    body: JSON.stringify({ docNo: EQ_CODE, code: EQ_CODE, name: 'E2E 点检设备', status: 'RUNNING' })
  })
  if (eq.code !== 0) throw new Error('建设备失败：' + eq.message)
  eqId = eq.data.id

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
  const navTpl = page.locator('.el-menu-item', { hasText: '点检模板' }).first()
  const navSheet = page.locator('.el-menu-item', { hasText: '设备点检' }).first()
  check('侧栏有「点检模板」入口', (await navTpl.count()) > 0)
  check('侧栏有「设备点检」入口', (await navSheet.count()) > 0)
  await shot('mes39-00-sidebar')

  // ---------------- 2. 建点检模板（3 个项目） ----------------
  await page.goto(BASE + '/base/check-templates', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const tplText0 = await bodyText()
  check('模板页表头有「项目数 / 默认班次 / 状态」',
    tplText0.includes('项目数') && tplText0.includes('默认班次') && tplText0.includes('状态'))

  await page.locator('button', { hasText: '新增模板' }).click()
  await page.waitForTimeout(600)
  const dlg = page.locator('.el-dialog:visible').last()
  await dlg.locator('.el-form-item').filter({ hasText: '设备' }).first().locator('.el-select').click()
  await page.keyboard.type(EQ_CODE, { delay: 20 })
  await page.waitForTimeout(600)
  const picked = await pickOption(EQ_CODE)
  check('设备下拉可按编码过滤并选中', picked, EQ_CODE)

  await dlg.locator('.el-form-item').filter({ hasText: '模板名称' }).first().locator('.el-input__inner').first().fill(TPL_NAME)

  // 第一行 + 再添两行
  const rowOf = i => dlg.locator('.item-row').nth(i)
  await rowOf(0).locator('.c-name input').fill('油位')
  await rowOf(0).locator('.c-std input').fill('上下刻线之间')
  await dlg.locator('button', { hasText: '+ 添加项目' }).click()
  await page.waitForTimeout(200)
  await rowOf(1).locator('.c-name input').fill('气压')
  await rowOf(1).locator('.c-std input').fill('0.5~0.7MPa')
  await dlg.locator('button', { hasText: '+ 添加项目' }).click()
  await page.waitForTimeout(200)
  await rowOf(2).locator('.c-name input').fill('异响')
  await rowOf(2).locator('.c-std input').fill('无异常噪音')
  await shot('mes39-01-template-dialog')
  await dlg.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1800)
  const afterCreate = await bodyText()
  check('新增模板提示成功', afterCreate.includes('已保存'))
  check('列表出现新模板行', afterCreate.includes(TPL_NAME), TPL_NAME)
  const tplRow = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: TPL_NAME }).first()
  const tplRowText = flat(await tplRow.innerText())
  check('模板行项目数 = 3', tplRowText.includes('3'), tplRowText.slice(0, 90))
  check('模板行状态「启用」', tplRowText.includes('启用'))
  await shot('mes39-02-template-list')

  // ---------------- 3. 生成点检单（项目快照） ----------------
  await tplRow.locator('button', { hasText: '生成点检单' }).click()
  await page.waitForTimeout(600)
  const genDlg = page.locator('.el-dialog:visible').last()
  check('生成弹窗提示「同设备同日期同班次只能有一张」',
    flat(await genDlg.innerText()).includes('同设备同日期同班次只能有一张'))
  await shot('mes39-03-generate-dialog')
  await genDlg.locator('button', { hasText: '生成并去填写' }).click()
  await page.waitForTimeout(2200)
  const sheetText = await bodyText()
  check('生成后跳到点检单页', page.url().includes('/base/check-sheets'), page.url())
  const docMatch = sheetText.replace(/\s/g, '').match(/PC\d{12}/)
  const docNo = docMatch ? docMatch[0] : ''
  check('列表出现生成的点检单号 PC+日期+序号', !!docNo, docNo)
  check('点检单默认「草稿」且模板名快照可见', sheetText.includes('草稿') && sheetText.includes(TPL_NAME))
  await shot('mes39-04-sheet-list')

  // ---------------- 4. 填写结果：必检项校验 → 提交 ----------------
  const sheetRow = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: docNo }).first()
  await sheetRow.locator('button', { hasText: '填写' }).click()
  await page.waitForTimeout(1200)
  const detDlg = page.locator('.el-dialog:visible').last()
  const detText = flat(await detDlg.innerText())
  check('详情表头有「点检项目 / 判据 / 结果 / 现场情况」',
    detText.includes('点检项目') && detText.includes('判据') && detText.includes('结果') && detText.includes('现场情况'))
  const dRows = detDlg.locator('.el-table__body-wrapper tbody tr:visible')
  check('结果行 = 3（项目快照进单）', (await dRows.count()) === 3, String(await dRows.count()))

  // 只填两项 → 提交应被必检项拦住
  await dRows.nth(0).locator('.el-select').click()
  check('第 1 项选「正常」', await pickOption('正常'))
  await dRows.nth(1).locator('.el-select').click()
  check('第 2 项选「异常」', await pickOption('异常'))
  await detDlg.locator('button', { hasText: '提交' }).click()
  await page.waitForTimeout(900)
  check('必检项留空被拦（提示点名）', (await bodyText()).includes('还有必检项没填'), '')
  // 第三项选「不适用」，算填了 → 接下来该拦 NG 没写现场情况
  await dRows.nth(2).locator('.el-select').click()
  await pickOption('不适用')
  await detDlg.locator('button', { hasText: '提交' }).click()
  await page.waitForTimeout(900)
  check('NG 未写现场情况被拦', (await bodyText()).includes('异常项要写现场情况'))
  await dRows.nth(1).locator('.el-input input').fill('气压 0.3MPa，低于下限')
  await shot('mes39-05-sheet-fill')
  await detDlg.locator('button', { hasText: '提交' }).click()
  await page.waitForTimeout(700)
  const boxText = flat(await page.locator('.el-message-box:visible').innerText())
  check('提交二次确认说明「提交后不能再修改」', boxText.includes('提交后不能再修改'))
  await page.locator('.el-message-box:visible button', { hasText: '确定' }).click()
  await page.waitForTimeout(2000)
  const afterSubmit = await bodyText()
  check('提交成功', afterSubmit.includes('已提交'))
  check('列表显示「已提交」+「1 项」异常', afterSubmit.includes('已提交') && afterSubmit.includes('1项'), '')
  await shot('mes39-06-sheet-submitted')

  // ---------------- 5. 查看 → NG 转维修任务 ----------------
  await page.waitForTimeout(800)
  const row2 = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: docNo }).first()
  const row2Text = flat(await row2.innerText())
  check('列表异常列显示「1 项」+「待处理」', row2Text.includes('1项') && row2Text.includes('待处理'), row2Text.slice(-40))
  await row2.locator('button', { hasText: '查看' }).click()
  await page.waitForTimeout(1200)
  const viewDlg = page.locator('.el-dialog:visible').last()
  const viewText = flat(await viewDlg.innerText())
  check('查看态结果只读（无输入框/下拉选择结果）', (await viewDlg.locator('.el-table__body-wrapper .el-select').count()) === 0)
  check('查看态显示结果标签（正常/异常/不适用）',
    viewText.includes('正常') && viewText.includes('异常') && viewText.includes('不适用'))
  check('查看态底部没有「保存草稿/提交」按钮', (await viewDlg.locator('button', { hasText: '保存草稿' }).count()) === 0)
  await shot('mes39-07-sheet-view')

  const ngRow = viewDlg.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: '气压' }).first()
  await ngRow.locator('button', { hasText: '转维修' }).click()
  await page.waitForTimeout(700)
  const convBox = flat(await page.locator('.el-message-box:visible').innerText())
  check('转维修确认说明「可在设备保养任务里开工与完成」', convBox.includes('设备保养任务'))
  await page.locator('.el-message-box:visible button', { hasText: '确定' }).click()
  await page.waitForTimeout(2000)
  const convText = await bodyText()
  check('转维修成功提示', convText.includes('已生成维修任务'))
  const mtMatch = flat(await viewDlg.innerText()).match(/MT\d{12}/)
  const mtNo = mtMatch ? mtMatch[0] : ''
  check('异常行回写维修任务单号 MT...', !!mtNo, mtNo || '未取到')
  check('转出后不再显示「转维修」按钮',
    (await viewDlg.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: '气压' }).first()
      .locator('button', { hasText: '转维修' }).count()) === 0)
  await shot('mes39-08-converted')
  await viewDlg.locator('button', { hasText: '关闭' }).click()
  await page.waitForTimeout(800)

  // ---------------- 6. 「只看异常未处理」清零 ----------------
  await page.locator('.el-checkbox', { hasText: '只看异常未处理' }).click()
  await page.waitForTimeout(1800)
  const onlyNgText = await bodyText()
  check('勾「只看异常未处理」后本单不再出现（已闭环）', !onlyNgText.includes(docNo), docNo)
  await shot('mes39-09-only-ng-empty')
  await page.locator('.el-checkbox', { hasText: '只看异常未处理' }).click()
  await page.waitForTimeout(1500)

  // ---------------- 7. 维修任务页出现 CORRECTIVE ----------------
  await page.goto(BASE + '/base/maint-tasks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  const taskText = await bodyText()
  check('维修任务页出现转出的任务', !!mtNo && taskText.includes(mtNo), mtNo)
  const taskRow = page.locator('.el-table__body-wrapper tbody tr:visible').filter({ hasText: mtNo }).first()
  const taskRowText = flat(await taskRow.innerText())
  check('任务类型标「临时维修」', taskRowText.includes('临时维修'), taskRowText.slice(0, 80))
  check('任务来源计划为空（点检转出，不挂计划）', taskRowText.includes('—'))
  check('任务未开工（按时检不写设备状态）', taskRowText.includes('待执行'))
  await shot('mes39-10-maint-task')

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
