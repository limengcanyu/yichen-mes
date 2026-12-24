import { chromium } from 'playwright-core'
import path from 'node:path'
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M36-A 回归：工作日历二期（多班次 + 日期例外 + 14 天预览）
// yichen-mes/docs/work-calendar-design.md
// 断言主线：侧栏入口 → 新建日历 → 抽屉三段 → 班次保存（结束时刻含跨夜）→
// 例外 upsert（ON 才出现开始时刻/工时两个控件）→ 预览 14 行且周六半天只 240 分 →
// 删除日历；全程 0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'MesStop@2026'

const errors = []
let pass = 0
let fail = 0
const stamp = Date.now().toString().slice(-6)
const CODE = `TST_CAL_${stamp}`

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    // 10001 是「班次重叠」这条用例刻意制造的拒绝，算断言不算错误
    if (body && typeof body.code === 'number' && body.code !== 0 && body.code !== 10001) {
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

function field(scope, label) {
  return scope.locator('.el-form-item').filter({ hasText: label }).locator('input').first()
}

async function closeOverlay() {
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)
}

try {
  // ---------------- 登录（token 注入，真机密码可能已被验收轮改过） ----------------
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
  await page.goto(`${BASE}/base/calendars`, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1600)
  check('日历页可直达（登录态 ' + (injected ? 'token' : '密码') + '）', (await bodyText()).includes('工作日历'), page.url())
  const menuHas = async text =>
    (await page.locator('li.el-menu-item, li.el-sub-menu__title', { hasText: text }).count()) > 0
  check('侧栏有「工作日历」入口', await menuHas('工作日历'))

  // ---------------- 新建一个临时日历（回归不污染既有 CAL-4H / CAL-2S） ----------------
  await page.getByRole('button', { name: '新建' }).click()
  await page.waitForTimeout(600)
  let dialog = page.locator('.el-dialog').first()
  await field(dialog, '日历编码').fill(CODE)
  await field(dialog, '名称').fill(`回归两班${stamp}`)
  await dialog.locator('.el-form-item').filter({ hasText: '工作日' }).locator('.el-select').click()
  await page.waitForTimeout(300)
  await page.locator('.el-select-dropdown__item').filter({ hasText: '周一至周五' }).first().click()
  await dialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1500)
  const table = page.locator('.el-table').first()
  let tableText = flat(await table.innerText())
  check('新建日历出现在列表', tableText.includes(CODE), tableText.slice(0, 140))

  // ---------------- 抽屉：班次 ----------------
  const row = table.locator('.el-table__row').filter({ hasText: CODE }).first()
  await row.getByRole('button', { name: '班次 / 例外' }).click()
  await page.waitForTimeout(1400)
  const drawer = page.locator('.el-drawer').last()
  check('抽屉标题带日历名', (await drawer.locator('.el-drawer__title, .el-drawer__header').first().innerText()).includes('回归两班'))
  const tabOf = name => drawer.locator('.el-tabs__item').filter({ hasText: name }).first()

  check('班次页签提示「不配班次按兜底单班」', (await drawer.innerText()).includes('兜底单班'))

  // 加两班：AM 08:00/240、PM 13:00/240，第三条夜班 23:00/240 验跨夜显示
  for (const [i, start, minutes] of [[0, '08:00', 240], [1, '13:00', 240], [2, '23:00', 240]]) {
    await drawer.getByRole('button', { name: '添加班次' }).click()
    await page.waitForTimeout(250)
    const r = drawer.locator('.el-table__row').nth(i)
    const timeInput = r.locator('input[placeholder="HH:mm"]').first()
    await timeInput.fill(start)
    await page.waitForTimeout(150)
    const minInput = r.locator('.el-input-number input').first()
    await minInput.fill(String(minutes))
    await minInput.blur()
    await page.waitForTimeout(200)
  }
  let shiftText = flat(await drawer.locator('.el-table').first().innerText())
  check('三行班次渲染', (await drawer.locator('.el-table').first().locator('.el-table__row').count()) === 3,
    shiftText.slice(0, 160))
  check('结束时刻现算：12:00 / 17:00 同屏', shiftText.includes('12:00') && shiftText.includes('17:00'), shiftText.slice(0, 200))
  check('跨夜显示「次日 03:00」', shiftText.includes('次日03:00'), shiftText.slice(0, 240))

  await drawer.getByRole('button', { name: '保存班次' }).click()
  await page.waitForTimeout(1800)
  check('保存班次成功提示', (await bodyText()).includes('班次已保存'))

  // 重叠必须被后端挡住（前端也提示）
  await drawer.getByRole('button', { name: '添加班次' }).click()
  await page.waitForTimeout(250)
  const bad = drawer.locator('.el-table__row').nth(3)
  await bad.locator('input[placeholder="HH:mm"]').first().fill('09:00')
  await page.waitForTimeout(150)
  await drawer.getByRole('button', { name: '保存班次' }).click()
  await page.waitForTimeout(1600)
  check('重叠班次被拒（提示含「重叠」）', (await bodyText()).includes('重叠'), (await bodyText()).slice(-160))
  await drawer.locator('.el-table__row').nth(3).getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(400)
  await shot('mes36-calendar-shifts')

  // ---------------- 抽屉：例外 ----------------
  await tabOf('日期例外').click()
  await page.waitForTimeout(500)
  // OFF 时不渲染开始时刻/工时控件
  const excForm = drawer.locator('.exc-form')
  check('OFF 时只渲染类型控件（不渲染开始/工时）', (await excForm.locator('.el-input-number').count()) === 0)

  const dateInput = excForm.locator('input').first()
  await dateInput.click()
  await dateInput.fill('2026-12-26')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(400)
  await excForm.locator('.el-select').first().click()
  await page.waitForTimeout(300)
  const picked = await (async () => {
    const items = page.locator('.el-select-dropdown__item').filter({ hasText: '加班' })
    for (let i = 0; i < await items.count(); i++) {
      const box = await items.nth(i).boundingBox()
      if (box && box.height > 0) { await items.nth(i).click(); return true }
      }
    return false
  })()
  check('类型选「加班 / 调班」', picked)
  await page.waitForTimeout(400)
  check('ON 后出现开始时刻与工时控件', (await excForm.locator('.el-input-number').count()) === 1)
  await excForm.locator('input[placeholder="开始时刻"]').fill('13:00')
  await page.waitForTimeout(200)
  const minsInput = excForm.locator('.el-input-number input').first()
  await minsInput.fill('240'); await minsInput.blur()
  await page.waitForTimeout(200)
  await drawer.getByRole('button', { name: '保存例外' }).click()
  await page.waitForTimeout(1600)
  check('例外保存成功', (await bodyText()).includes('例外已保存'), (await bodyText()).slice(-120))
  const excTable = drawer.locator('.el-tab-pane:visible .el-table').first()
  const excText = flat(await excTable.innerText())
  check('例外行：日期 + 加班 + 13:00 + 240', excText.includes('2026-12-26') && excText.includes('加班')
    && excText.includes('13:00') && excText.includes('240'), excText.slice(0, 200))
  await shot('mes36-calendar-exceptions')

  // ---------------- 抽屉：14 天预览 ----------------
  await tabOf('14 天预览').click()
  await page.waitForTimeout(1400)
  const pv = drawer.locator('.el-tab-pane:visible .el-table').first()
  const pvRows = await pv.locator('.el-table__row').count()
  check('预览 14 行', pvRows === 14, String(pvRows))
  const pvText = flat(await pv.innerText())
  check('预览含 12-26 加班 240 分', pvText.includes('2026-12-26') && pvText.includes('加班') && pvText.includes('240分'), pvText.slice(0, 300))
  check('预览含「不上班」日（周末）', pvText.includes('不上班'))
  check('预览区间带班次名（08:00–12:00）', pvText.includes('08:00–12:00'), pvText.slice(-220))
  await shot('mes36-calendar-preview')
  await closeOverlay()

  // ---------------- 清理：删掉临时日历 ----------------
  await page.waitForTimeout(800)
  const row2 = page.locator('.el-table').first().locator('.el-table__row').filter({ hasText: CODE }).first()
  await row2.getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(500)
  await page.locator('.el-message-box').getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(1500)
  check('临时日历已删除', !flat(await page.locator('.el-table').first().innerText()).includes(CODE))

  check('全程 0 前端错误 / 0 接口失败', errors.length === 0, errors.slice(0, 4).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 →', e.message)
  await shot('mes36-calendar-fail')
  console.log(errors.slice(0, 6).join('\n'))
} finally {
  console.log(`\nRESULT pass=${pass} fail=${fail}`)
  await browser.close()
}
