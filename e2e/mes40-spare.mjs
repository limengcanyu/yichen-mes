import { chromium } from 'playwright-core'
import path from 'node:path'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M40 回归：设备备件领用（草稿 → 出库 → 成本）
// yichen-mes/docs/equipment-spare-parts-design.md
// 断言主线：侧栏入口 → 建草稿（设备+物料+数量快照）→ 列表行数/已出库计数 → 明细抽屉 →
// 出库（未接 ERP 时「部分行/全部行失败」必须把原因说清楚，单据保持草稿）→ 改单整行替换 →
// 删除草稿 → 保养任务页出现「备件成本」列。全程 0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'
const API = 'http://127.0.0.1:18081/api/v1'
const stamp = Date.now().toString().slice(-6)
const EQ_CODE = 'E2E-SP-' + stamp
const MATERIAL_CODE = 'MES-MAT-1797213772336'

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
const api = async (p, init = {}) => {
  const res = await fetch(API + p, {
    ...init,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', ...(init.headers || {}) }
  })
  return res.json()
}

/** 选中「当前可见」的 el-select 下拉里文本匹配的项（坑 33：页面上挂着多个历史 popper） */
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

let eqId = null
let materialId = null

async function cleanup() {
  // 草稿可删、已出库不可删：只清本轮 E2E 设备的草稿单与设备本身
  const list = await api('/base/spare-issues?pageNum=1&pageSize=100')
  for (const s of list.data?.records || []) {
    if (s.status === 'DRAFT' && String(s.equipmentCode || '').startsWith('E2E-SP-')) {
      await api(`/base/spare-issues/${s.id}`, { method: 'DELETE' })
    }
  }
  const eqs = await api('/base/equipments?pageNum=1&pageSize=200&keyword=E2E-SP-')
  for (const e of eqs.data?.records || []) {
    await api(`/base/equipments/${e.id}`, { method: 'DELETE' })
  }
}

try {
  // ---------------- 0. 造数（新设备 + 取物料缓存） ----------------
  const eq = await api('/base/equipments', {
    method: 'POST',
    body: JSON.stringify({ docNo: EQ_CODE, code: EQ_CODE, name: 'E2E 备件设备', status: 'RUNNING' })
  })
  if (eq.code !== 0) throw new Error('建设备失败：' + eq.message)
  eqId = eq.data.id
  const mats = await api('/base/materials?pageNum=1&pageSize=50&keyword=' + MATERIAL_CODE)
  const mat = (mats.data?.records || []).find(m => m.code === MATERIAL_CODE)
  if (!mat) throw new Error('本地物料缓存里没有 ' + MATERIAL_CODE + '，请先同步物料')
  materialId = mat.erpMaterialId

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

  // ---------------- 1. 侧栏入口 ----------------
  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
  const baseMenu = page.locator('.el-sub-menu__title', { hasText: '基础建模' }).first()
  if (await baseMenu.count()) {
    await baseMenu.click()
    await page.waitForTimeout(600)
  }
  check('侧栏有「备件领用」入口', (await page.locator('.el-menu-item', { hasText: '备件领用' }).count()) > 0)
  await shot('mes40-00-sidebar')

  // ---------------- 2. 列表页与建草稿 ----------------
  await page.goto(BASE + '/base/spare-issues', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const listText = await bodyText()
  check('列表页表头有「已出库 / 成本 / 关联任务」',
    listText.includes('已出库') && listText.includes('成本') && listText.includes('关联任务'))
  check('列表页提示「库存权威在 ERP」', listText.includes('库存权威在ERP'))

  await page.locator('button', { hasText: '新增领用单' }).click()
  await page.waitForTimeout(700)
  const dlg = page.locator('.el-dialog:visible').last()
  await dlg.locator('.el-form-item').filter({ hasText: '设备' }).first().locator('.el-select').click()
  await page.keyboard.type(EQ_CODE, { delay: 20 })
  await page.waitForTimeout(600)
  check('设备下拉可选', await pickOption(EQ_CODE), EQ_CODE)

  const row0 = dlg.locator('.item-row').nth(0)
  await row0.locator('.c-mat').click()
  await page.waitForTimeout(500)
  await page.keyboard.type(MATERIAL_CODE, { delay: 20 })
  await page.waitForTimeout(900)
  const matPicked = await pickOption(MATERIAL_CODE)
  check('物料下拉可搜索并选中（ERP 物料 id）', matPicked, MATERIAL_CODE)
  await row0.locator('.c-qty input').fill('2')
  await page.waitForTimeout(200)
  check('选中物料后带出单位', flat(await row0.locator('.c-unit').innerText()) === (mat.unit || '—'),
    flat(await row0.locator('.c-unit').innerText()))
  await shot('mes40-01-create-dialog')

  await dlg.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1800)
  const afterSave = await bodyText()
  check('保存提示带单号 SP', afterSave.includes('已建草稿SP') || /已建草稿\s*SP/.test(afterSave), '')
  const draftRow = page.locator('.el-table__row').filter({ hasText: EQ_CODE }).first()
  const draftText = flat(await draftRow.innerText())
  check('列表出现草稿行', (await draftRow.count()) > 0, draftText.slice(0, 90))
  check('草稿行行数=1、已出库=0/1、状态草稿',
    draftText.includes('1') && draftText.includes('0/1') && draftText.includes('草稿'), draftText.slice(0, 90))
  check('草稿行成本为「—」', draftText.includes('—'))

  // ---------------- 3. 明细抽屉 ----------------
  await draftRow.locator('button', { hasText: '明细' }).click()
  await page.waitForTimeout(900)
  const dlg2 = page.locator('.el-dialog:visible').last()
  const dlg2Text = flat(await dlg2.innerText())
  check('明细显示设备与关联任务占位', dlg2Text.includes(EQ_CODE) && dlg2Text.includes('—'))
  check('明细行有「未出库」标签与 ERP 流水列表头',
    dlg2Text.includes('未出库') && dlg2Text.includes('ERP流水'))
  check('明细单价/成本为「—」（还没出库）', dlg2Text.includes('¥') === false || !dlg2Text.includes('¥2'))
  await shot('mes40-02-detail')
  await dlg2.locator('button', { hasText: '关闭' }).click()
  await page.waitForTimeout(500)

  // ---------------- 4. 出库（未接 ERP：必须说清楚原因，单据仍是草稿） ----------------
  await draftRow.locator('button', { hasText: '出库' }).click()
  await page.waitForTimeout(600)
  const confirmBox = page.locator('.el-message-box:visible').last()
  const confirmText = flat(await confirmBox.innerText())
  check('出库二次确认说明「库存立即变动、不可撤销」',
    confirmText.includes('库存立即变动') && confirmText.includes('不可撤销'), confirmText.slice(0, 80))
  await confirmBox.locator('button', { hasText: '确定' }).click()
  await page.waitForTimeout(2200)
  const box2 = page.locator('.el-message-box:visible').last()
  const box2Text = (await box2.count()) ? flat(await box2.innerText()) : ''
  check('未接 ERP 时弹出「部分行出库失败」而不是假成功', box2Text.includes('出库失败') || box2Text.includes('未启用ERP'),
    box2Text.slice(0, 120))
  check('失败原因点名到行与物料', box2Text.includes('第1行') || box2Text.includes(MATERIAL_CODE), box2Text.slice(-80))
  await shot('mes40-03-issue-failed')
  if (await box2.count()) {
    await box2.locator('button', { hasText: '确定' }).click().catch(() => {})
    await page.waitForTimeout(800)
  }
  const rowAfter = page.locator('.el-table__row').filter({ hasText: EQ_CODE }).first()
  const rowAfterText = flat(await rowAfter.innerText())
  check('出库失败后仍是草稿、已出库仍 0/1',
    rowAfterText.includes('草稿') && rowAfterText.includes('0/1'), rowAfterText.slice(0, 90))

  // ---------------- 5. 改单：整行替换 ----------------
  await rowAfter.locator('button', { hasText: '编辑' }).click()
  await page.waitForTimeout(1200)
  const dlg3 = page.locator('.el-dialog:visible').last()
  check('编辑弹窗回填了原明细（物料 + 数量 2）',
    flat(await dlg3.innerText()).includes(MATERIAL_CODE) && (await dlg3.locator('.item-row').count()) === 1)
  await dlg3.locator('.item-row').nth(0).locator('.c-qty input').fill('5')
  await dlg3.locator('button', { hasText: '+ 添加备件行' }).click()
  await page.waitForTimeout(300)
  const rowNew = dlg3.locator('.item-row').nth(1)
  await rowNew.locator('.c-mat').click()
  await page.waitForTimeout(400)
  const matPicked2 = await pickOption(MATERIAL_CODE)
  check('新增第二行也能选物料', matPicked2)
  await rowNew.locator('.c-qty input').fill('1')
  await dlg3.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1800)
  const rowEdited = page.locator('.el-table__row').filter({ hasText: EQ_CODE }).first()
  const rowEditedText = flat(await rowEdited.innerText())
  check('改单后行数变 2、仍是草稿', rowEditedText.includes('2') && rowEditedText.includes('草稿'),
    rowEditedText.slice(0, 90))

  // ---------------- 6. 保养任务页出现「备件成本」列 ----------------
  await page.goto(BASE + '/base/maint-tasks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const taskText = await bodyText()
  check('保养任务页有「备件成本」列', taskText.includes('备件成本'))
  await shot('mes40-04-maint-task')

  // ---------------- 7. 删除草稿 ----------------
  await page.goto(BASE + '/base/spare-issues', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const rowDel = page.locator('.el-table__row').filter({ hasText: EQ_CODE }).first()
  await rowDel.locator('button', { hasText: '删除' }).click()
  await page.waitForTimeout(600)
  const delBox = page.locator('.el-message-box:visible').last()
  check('删除二次确认带单号', flat(await delBox.innerText()).includes('SP'))
  await delBox.locator('button', { hasText: '确定' }).click()
  await page.waitForTimeout(1800)
  const afterDel = await bodyText()
  check('删除成功提示', afterDel.includes('已删除'))
  check('列表不再有该草稿行',
    (await page.locator('.el-table__row').filter({ hasText: EQ_CODE }).count()) === 0)

  check('全程 0 前端报错 / 0 接口 code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  check('脚本异常', false, e.message)
} finally {
  try { await cleanup() } catch { /* 清不掉不影响结论 */ }
  await browser.close()
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  if (fail > 0) process.exitCode = 1
}
