import { chromium } from 'playwright-core'
import path from 'node:path'
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// MES M36-B 回归：设备日历绑定 + OEE/损失报表班次口径
// yichen-mes/docs/oee-shift-design.md
// 断言主线：侧栏「设备台账」入口 → 列表日历列 → 编辑弹窗绑日历（可见下拉）→ 保存生效 →
// 解绑回默认 → OEE 设备口径出现「日历/非班次/装载率/TEEP」列与 FALLBACK 黄条 →
// 损失页瀑布 17 行且标题写明班次口径；全程 0 pageerror / 0 code≠0。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const TOKEN_SRC = process.env.MES_TOKEN_FILE || '/tmp/mes_token_m34.txt'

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

/** 只点「可见的那个下拉」里的选项（Element Plus 会在 body 下堆多个 dropdown） */
async function pickVisibleOption(labelPart) {
  const items = page.locator('.el-select-dropdown__item')
  const n = await items.count()
  for (let i = 0; i < n; i++) {
    const it = items.nth(i)
    const box = await it.boundingBox()
    if (!box || box.height <= 0) continue
    const txt = flat(await it.innerText())
    if (txt.includes(labelPart)) {
      await it.click()
      return true
    }
  }
  return false
}

try {
  if (!existsSync(TOKEN_SRC)) throw new Error('缺少 token 文件：' + TOKEN_SRC)
  const token = readFileSync(TOKEN_SRC, 'utf8').trim()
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
  // 侧栏折叠时子项文本是隐藏的（innerText 取不到），先展开「基础建模」
  const baseMenu = page.locator('.el-sub-menu__title', { hasText: '基础建模' }).first()
  if (await baseMenu.count()) {
    await baseMenu.click()
    await page.waitForTimeout(600)
  }
  const navToEquipment = page.locator('.el-menu-item', { hasText: '设备台账' }).first()
  check('侧栏有「设备台账」入口', (await navToEquipment.count()) > 0)
  await shot('mes36b-00-sidebar')

  // ---------------- 2. 设备台账列表 ----------------
  await page.goto(BASE + '/base/equipments', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const rows = page.locator('.el-table__body-wrapper tbody tr')
  const rowCount = await rows.count()
  check('设备台账列表有数据', rowCount > 0, `rows=${rowCount}`)
  const listText = await bodyText()
  check('表格有「工作日历」列', listText.includes('工作日历'))
  await shot('mes36b-01-equipment-list')

  // 记住第一行的编码和日历文案，保存后要比对变化
  const firstRow = rows.first()
  const codeBefore = flat(await firstRow.locator('td').nth(0).innerText())
  const calBefore = flat(await firstRow.locator('td').nth(6).innerText())

  // ---------------- 3. 编辑弹窗绑日历 ----------------
  await firstRow.locator('button', { hasText: '编辑' }).click()
  await page.waitForTimeout(700)
  const dialog = page.locator('.el-dialog:visible').last()
  check('编辑弹窗出现「工作日历」', flat(await dialog.innerText()).includes('工作日历'))

  const calItem = dialog.locator('.el-form-item').filter({ hasText: '工作日历' })
  await calItem.locator('.el-select').click()
  await page.waitForTimeout(600)
  const picked = await pickVisibleOption('CAL-4H')
  check('下拉里能选到日历 CAL-4H', picked)
  await page.waitForTimeout(300)
  await shot('mes36b-02-bind-calendar')

  await dialog.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1600)
  const afterBind = await bodyText()
  check('保存后提示成功', afterBind.includes('已保存'))
  await page.waitForTimeout(800)
  const calAfter = flat(await page.locator('.el-table__body-wrapper tbody tr').first().locator('td').nth(6).innerText())
  check('列表日历列变成 CAL-4H', calAfter.includes('CAL-4H'), `${codeBefore}: ${calBefore} → ${calAfter}`)
  await shot('mes36b-03-bound')

  // ---------------- 4. 解绑回默认 ----------------
  await page.locator('.el-table__body-wrapper tbody tr').first().locator('button', { hasText: '编辑' }).click()
  await page.waitForTimeout(700)
  const dialog2 = page.locator('.el-dialog:visible').last()
  const calItem2 = dialog2.locator('.el-form-item').filter({ hasText: '工作日历' })
  // clearable 的 × 按钮
  const clearBtn = calItem2.locator('.el-select__caret.el-icon, .el-select__clear').first()
  await calItem2.locator('.el-select').hover()
  await page.waitForTimeout(300)
  const clear = calItem2.locator('.el-select__clear')
  if (await clear.count()) {
    await clear.click()
  } else {
    await clearBtn.click()
  }
  await page.waitForTimeout(300)
  await dialog2.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1600)
  const calAfterClear = flat(await page.locator('.el-table__body-wrapper tbody tr').first().locator('td').nth(6).innerText())
  check('解绑后回到「默认日历」', calAfterClear.includes('默认日历'), calAfterClear)
  await shot('mes36b-04-unbound')

  // ---------------- 5. OEE 设备口径 ----------------
  await page.goto(BASE + '/report/oee', { waitUntil: 'networkidle' })
  await page.waitForTimeout(900)
  await page.locator('.el-radio-button', { hasText: '设备口径' }).click()
  await page.waitForTimeout(1800)
  const oeeText = await bodyText()
  check('OEE 表头有「日历 / 非班次」', oeeText.includes('日历/非班次（分钟）') || oeeText.includes('日历/非班次'))
  check('OEE 表头有「利用率 / 装载」', oeeText.includes('利用率/装载'))
  check('OEE 表头有「TEEP」', oeeText.includes('TEEP'))
  check('无默认日历时出现兜底黄条', oeeText.includes('按内置单班'), oeeText.slice(0, 0))
  // 表格里有「内置兜底」标签
  check('行内标出日历来源', oeeText.includes('内置兜底') || oeeText.includes('设备日历') || oeeText.includes('默认日历'))
  await shot('mes36b-05-oee-equipment')

  // ---------------- 6. 损失分析 17 行 ----------------
  await page.goto(BASE + '/report/equipment-loss', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const lossText = await bodyText()
  check('损失页标题写明班次口径', lossText.includes('班次口径'))
  const wfRows = page.locator('.el-table').first().locator('.el-table__body-wrapper tbody tr')
  const wfCount = await wfRows.count()
  check('瀑布 17 行', wfCount === 17, `rows=${wfCount}`)
  await shot('mes36b-06-loss')

  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  await browser.close()
  if (errors.length) {
    console.log('\n控制台/接口异常：')
    errors.slice(0, 12).forEach(e => console.log('  ' + e))
  }
  console.log(`\n${pass} PASS / ${fail} FAIL / ${errors.length} errors`)
  process.exit(fail || errors.length ? 1 : 0)
}
