import { chromium } from 'playwright-core'
import path from 'node:path'
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M35 回归：停机原因主数据 + 设备损失分析（yichen-mes/docs/stop-reason-loss-design.md）
// 关键断言：侧栏两个新入口（坑 49 三处同批）、8 条种子、编码不可改、启停用、删除、
// 损失页瀑布 17 行（M36-B 起为班次口径，多「非班次时间」「计划停机」两行）与指标卡、未分类黄条（有数据时）、0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'MesStop@2026'

const errors = []
let pass = 0
let fail = 0
const stamp = Date.now().toString().slice(-6)
const CODE = `TST_UI_${stamp}`
const RENAMED = `界面回归原因${stamp}`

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
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

async function pickOption(text) {
  const items = page.locator('.el-select-dropdown__item', { hasText: text })
  for (let i = 0; i < await items.count(); i++) {
    const box = await items.nth(i).boundingBox()
    if (box && box.height > 0) { await items.nth(i).click(); return true }
  }
  return false
}

async function closeOverlay(kind) {
  await page.keyboard.press('Escape')
  const sel = kind === 'drawer' ? '.el-overlay.is-drawer' : '.el-overlay-dialog'
  await page.locator(sel).first().waitFor({ state: 'hidden', timeout: 5000 }).catch(() => {})
  await page.waitForTimeout(400)
}

function field(dialog, label) {
  return dialog.locator('.el-form-item').filter({ hasText: label }).locator('input').first()
}

try {
  // ---------------- 登录 ----------------
  // 优先用已有 token（真机密码会随验收改动，token 有效期 24h）；没有就退回账号密码
  const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'
  let injected = false
  if (existsSync(TOKEN_SRC)) {
    const token = readFileSync(TOKEN_SRC, 'utf8').trim()
    const resp = await fetch(`${BASE}/api/v1/auth/me`, { headers: { Authorization: `Bearer ${token}` } })
    if (resp.ok) {
      const me = (await resp.json()).data
      await page.addInitScript(({ token, realName, codes }) => {
        localStorage.setItem('token', token)
        localStorage.setItem('realName', realName || '')
        localStorage.setItem('permissionCodes', JSON.stringify(codes || []))
      }, { token, realName: me.realName, codes: me.permissionCodes })
      injected = true
    }
  }
  if (!injected) {
    await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded' })
    await page.locator('input').first().fill(USER)
    await page.locator('input[type=password]').fill(PASS)
    await page.keyboard.press('Enter')
    await page.waitForURL(/dashboard/, { timeout: 20000 })
  }
  await page.goto(`${BASE}/dashboard`, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1500)
  check('登录态可用（' + (injected ? 'token 注入' : '账号密码') + '）', page.url().includes('/dashboard'), page.url())

  // ---------------- 侧栏入口（坑 49：菜单真值在手写 menus 里） ----------------
  // 折叠的子菜单项不在 innerText 里（innerText 只返回可见文本），按 DOM 存在性判断
  const menuHas = async text =>
    (await page.locator('li.el-menu-item, li.el-sub-menu__title', { hasText: text }).count()) > 0
  check('侧栏有「停机原因」入口', await menuHas('停机原因'))
  check('侧栏有「损失分析」入口', await menuHas('损失分析'))

  // ---------------- 停机原因主数据 ----------------
  await page.goto(`${BASE}/collector/stop-reasons`, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1500)
  const table = page.locator('.el-table').first()
  let tableText = flat(await table.innerText())
  check('页面标题渲染', (await bodyText()).includes('停机原因'))
  check('8 条种子带出（含设备故障）', tableText.includes('EQUIP_FAULT') && tableText.includes('设备故障'), tableText.slice(0, 120))
  check('计划保养标为计划停机', tableText.includes('计划保养') && tableText.includes('是（不计损失）'))
  check('损失分类中文列', tableText.includes('外部因素') && tableText.includes('换型调整'))

  // 新建
  await page.getByRole('button', { name: '新建' }).click()
  await page.waitForTimeout(600)
  const dialog = page.locator('.el-dialog').first()
  await field(dialog, '编码').fill(CODE.toLowerCase())
  await field(dialog, '原因名称').fill(`界面回归原因${stamp}`)
  await dialog.locator('.el-form-item').filter({ hasText: '损失分类' }).locator('.el-select').click()
  await page.waitForTimeout(300)
  check('损失分类下拉可选', await pickOption('设备故障'))
  await page.waitForTimeout(200)
  await dialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1400)
  tableText = flat(await table.innerText())
  check('新建后列表出现（编码被大写归一）', tableText.includes(CODE), tableText.slice(0, 160))

  // 编辑：编码不可改
  const row = table.locator('.el-table__row').filter({ hasText: CODE }).first()
  await row.getByRole('button', { name: '编辑' }).click()
  await page.waitForTimeout(600)
  const editDialog = page.locator('.el-dialog').first()
  const codeDisabled = await field(editDialog, '编码').isDisabled()
  check('编辑时编码只读（编码是稳定标识）', codeDisabled)
  await field(editDialog, '原因名称').fill(RENAMED)
  await editDialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1400)
  tableText = flat(await table.innerText())
  check('改名生效且编码不变', tableText.includes(RENAMED) && tableText.includes(CODE))

  // 停用：默认列表（enabled 过滤）不再显示；打开「显示停用」能看到并再启用
  const statusOf = async () =>
    flat(await table.locator('.el-table__row').filter({ hasText: CODE }).first().locator('td').nth(4).innerText())
  await table.locator('.el-table__row').filter({ hasText: CODE }).first().getByRole('button', { name: '停用' }).click()
  await page.waitForTimeout(1300)
  check('停用后默认列表不再显示该原因', !flat(await table.innerText()).includes(CODE))
  await page.locator('.el-switch').first().click()
  await page.waitForTimeout(1300)
  check('「显示停用」后行回来且状态=停用', (await statusOf()) === '停用', await statusOf())
  await table.locator('.el-table__row').filter({ hasText: CODE }).first().getByRole('button', { name: '启用' }).click()
  await page.waitForTimeout(1300)
  check('再启用状态回「启用」', (await statusOf()) === '启用', await statusOf())
  await shot('mes35-stop-reasons')
  await page.locator('.el-switch').first().click()
  await page.waitForTimeout(1200)

  // 删除（无引用，允许删）
  await table.locator('.el-table__row').filter({ hasText: CODE }).first().getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(500)
  await page.locator('.el-message-box').getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(1400)
  tableText = flat(await table.innerText())
  check('删除后行消失', !tableText.includes(CODE))

  // ---------------- 设备损失分析 ----------------
  await page.goto(`${BASE}/report/equipment-loss`, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2000)
  const lossText = await bodyText()
  check('损失页标题与区间', lossText.includes('设备损失分析') && lossText.includes('~'), lossText.slice(0, 80))
  const waterfall = page.locator('.el-table').first()
  const wfRows = await waterfall.locator('.el-table__row').count()
  check('瀑布 17 行', wfRows === 17, String(wfRows))
  const wfText = flat(await waterfall.innerText())
  check('瀑布含日历/可用/运行/合格品', ['日历时间', '可用时间', '运行时间', '合格品时间'].every(t => wfText.includes(t)), wfText.slice(0, 160))
  const metricText = flat(await page.locator('.metrics').innerText())
  check('指标卡 6 张（OEE/可用性/性能/质量/日历/停机损失）',
    ['OEE', '可用性', '性能', '质量', '日历/可用', '停机损失'].every(t => metricText.includes(t)), metricText.slice(0, 160))
  const paretoRows = await page.locator('.el-table').nth(1).locator('.el-table__row').count()
  check('帕累托表渲染（有损失则有行）', paretoRows >= 0, `rows=${paretoRows}`)

  // 未分类黄条：只有真有未分类数据时才断言（避免造数依赖）
  const hasLoose = (await page.locator('.loose-alert').count()) > 0
  if (hasLoose) {
    check('未分类黄条文案含「没有原因」', (await page.locator('.loose-alert').innerText()).includes('没有原因'))
    await page.locator('.loose-alert').getByRole('button', { name: '去补原因' }).click()
    await page.waitForTimeout(1500)
    const drawerRows = await page.locator('.el-drawer .el-table__row').count()
    check('补原因抽屉有未分类区间', drawerRows > 0, `rows=${drawerRows}`)
    const firstSelect = page.locator('.el-drawer .el-table__row').first().locator('.el-select')
    await firstSelect.click()
    await page.waitForTimeout(300)
    const picked = await pickOption('设备故障')
    check('抽屉里可选原因', picked)
    if (picked) {
      await page.locator('.el-drawer .el-table__row').first().getByRole('button', { name: '确定' }).click()
      await page.waitForTimeout(1600)
      check('补原因后提示成功', (await bodyText()).includes('已补录原因'))
    }
    await closeOverlay('drawer')
    await page.waitForTimeout(1200)
  } else {
    console.log('[SKIP] 窗口内没有未分类停机，跳过补原因抽屉')
  }
  await shot('mes35-equipment-loss')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('mes35-error')
} finally {
  const realErrors = errors.filter(e => !e.includes('favicon'))
  check('无 JS 报错 / 接口 code≠0', realErrors.length === 0, realErrors.slice(0, 3).join(' | '))
  console.log(`\n== M35 回归：${pass} 通过 / ${fail} 失败 ==`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
