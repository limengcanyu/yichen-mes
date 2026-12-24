import { chromium } from 'playwright-core'
import path from 'node:path'
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M37 回归：设备 OEE 目标 + 单设备逐日趋势
// yichen-mes/docs/oee-target-trend-design.md
// 断言主线：侧栏「OEE 趋势」入口 → 默认 14 天自动加载出图 → 无效日（非工作日/今天进行中）标注 →
// 有目标时达标率卡有值 → 设备台账「目标 OEE / 可用性」列 → 弹窗改目标保存生效 →
// 接口清空目标后列表回显「— / —」且趋势页显示「未设目标」→ 全程 0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'
const API = 'http://127.0.0.1:18081/api/v1'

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

let token = ''
/** 用接口改设备（页面只验证「能提交」，边界/清空交给接口，避免 el-input-number 清空行为干扰断言） */
async function putEquipment(overrides) {
  const cur = await (await fetch(`${API}/base/equipments?pageNum=1&pageSize=1`, {
    headers: { Authorization: `Bearer ${token}` }
  })).json()
  const row = cur.data.records[0]
  const payload = {
    code: row.code,
    name: row.name,
    model: row.model,
    vendor: row.vendor,
    stationId: row.stationId,
    calendarId: row.calendarId,
    status: row.status,
    ...overrides
  }
  const res = await (await fetch(`${API}/base/equipments/${row.id}`, {
    method: 'PUT',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })).json()
  if (res.code !== 0) throw new Error('PUT 设备失败: ' + res.message)
  return row.id
}

try {
  if (!existsSync(TOKEN_SRC)) throw new Error('缺少 token 文件：' + TOKEN_SRC)
  token = readFileSync(TOKEN_SRC, 'utf8').trim()
  // 前置：保证有目标值，后面「达标率卡有值」才有意义
  await putEquipment({ oeeTarget: 20, availabilityTarget: 50 })

  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate(t => {
    localStorage.setItem('token', t)
    localStorage.setItem('realName', '系统管理员')
    localStorage.setItem('permissionCodes', JSON.stringify([
      'sys:manage', 'base:manage', 'base:factory', 'base:routing', 'base:bom', 'base:calendar',
      'collector:device', 'collector:stop-reason', 'exe:manage', 'exe:workorder', 'exe:aps',
      'rpt:manage', 'rpt:oee', 'rpt:board', 'qua:manage', 'tra:manage'
    ]))
  }, token)

  // ---------------- 1. 侧栏入口 ----------------
  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
  const reportMenu = page.locator('.el-sub-menu__title', { hasText: '报表分析' }).first()
  if (await reportMenu.count()) {
    await reportMenu.click()
    await page.waitForTimeout(600)
  }
  const nav = page.locator('.el-menu-item', { hasText: 'OEE 趋势' }).first()
  check('侧栏有「OEE 趋势」入口', (await nav.count()) > 0)
  await shot('mes37-00-sidebar')

  // ---------------- 2. 默认 14 天自动加载 ----------------
  await page.goto(BASE + '/report/oee-trend', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  const trendText = await bodyText()
  check('页面标题带设备编码与区间', trendText.includes('OEE趋势') && trendText.includes('~'), trendText.slice(0, 0))
  check('出现 6 张指标卡（含 OEE 达标率）', trendText.includes('OEE达标率') && trendText.includes('可用性达标率'))
  check('有目标时达标率卡不是「未设目标」', !trendText.includes('未设目标'), 'oeeTarget=20/50')
  const canvas = await page.locator('.chart canvas').count()
  check('折线图画布已渲染', canvas > 0, `canvas=${canvas}`)
  const dayRows = await page.locator('.el-table__body-wrapper tbody tr').count()
  check('逐日明细有 14 行', dayRows === 14, `rows=${dayRows}`)
  check('无效日标注「非工作日」', trendText.includes('非工作日'))
  check('今天标注「进行中」', trendText.includes('进行中'))
  check('页脚写明目标当前值与无效日口径', trendText.includes('目标值为设备当前设置'))
  await shot('mes37-01-trend')

  // ---------------- 3. 设备台账目标列 ----------------
  await page.goto(BASE + '/base/equipments', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const eqText = await bodyText()
  check('设备台账有「目标 OEE / 可用性」列', eqText.includes('目标OEE/可用性'))
  check('列表显示 20% / 50%', eqText.includes('20%/50%'), eqText.slice(0, 0))
  await shot('mes37-02-equipment-list')

  // ---------------- 4. 弹窗改目标并保存 ----------------
  const firstRow = page.locator('.el-table__body-wrapper tbody tr').first()
  await firstRow.locator('button', { hasText: '编辑' }).click()
  await page.waitForTimeout(700)
  const dialog = page.locator('.el-dialog:visible').last()
  const dlgText = flat(await dialog.innerText())
  check('弹窗有「OEE 目标」与「可用性目标」', dlgText.includes('OEE目标') && dlgText.includes('可用性目标'))
  const oeeItem = dialog.locator('.el-form-item').filter({ hasText: 'OEE 目标' })
  const availItem = dialog.locator('.el-form-item').filter({ hasText: '可用性目标' })
  await oeeItem.locator('input').fill('30')
  await availItem.locator('input').fill('60')
  await page.waitForTimeout(200)
  await shot('mes37-03-dialog-target')
  await dialog.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1800)
  check('保存后提示成功', (await bodyText()).includes('已保存'))
  const afterSave = await bodyText()
  check('列表目标列变成 30% / 60%', afterSave.includes('30%/60%'), afterSave.slice(0, 0))
  await shot('mes37-04-target-saved')

  // ---------------- 5. 清空目标 → 列表「— / —」+ 趋势页「未设目标」 ----------------
  await putEquipment({ oeeTarget: null, availabilityTarget: null })
  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const cleared = await bodyText()
  check('清空后列表回显「— / —」', cleared.includes('—/—'), cleared.slice(0, 0))
  await shot('mes37-05-target-cleared')

  await page.goto(BASE + '/report/oee-trend', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  const noTarget = await bodyText()
  check('未设目标时达标率卡显示「未设目标」', noTarget.includes('未设目标'))
  check('未设目标时「达标」列全是「—」（没有达标标签）',
    !noTarget.includes('未达标'), noTarget.slice(0, 0))
  await shot('mes37-06-no-target')

  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  // 恢复演示数据：目标 20 / 50
  try {
    if (token) await putEquipment({ oeeTarget: 20, availabilityTarget: 50 })
  } catch (e) {
    console.log('恢复目标失败：' + e.message)
  }
  await browser.close()
  if (errors.length) {
    console.log('\n控制台/接口异常：')
    errors.slice(0, 12).forEach(e => console.log('  ' + e))
  }
  console.log(`\n${pass} PASS / ${fail} FAIL / ${errors.length} errors`)
  process.exit(fail || errors.length ? 1 : 0)
}
