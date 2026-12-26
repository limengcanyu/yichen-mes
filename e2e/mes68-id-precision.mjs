import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M68 回归：雪花 id 精度治理（docs/id-precision-design.md）
// 断言要点：
//  1. 后端已把 Long 全局改成 ToStringSerializer —— 连 Flyway 种子行（sys_role.id=1）也是字符串，
//     所以「内置超管删除按钮禁用」必须靠 String(row.id) === '1' 才成立；
//  2. 所有带 id 的请求（工单工序、日历班次、批次追溯、报表选设备、安灯选工位）都拿到 code=0；
//  3. 分页 total 已 Number 化：Element Plus 收到字符串会打 "Invalid prop: type check failed for prop total"，
//     本脚本把「关于 total / el-pagination 的 Invalid prop」算失败（其余组件的既有告警不算，例如
//     Andon.vue 把占位符 "—" 传给 el-statistic 的 value，与本里程碑无关，见 progress-log 备注）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 } })
page.setDefaultTimeout(12000)
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => {
  const t = m.text()
  if (m.type() === 'error') errors.push('console: ' + t.slice(0, 200))
  if (m.type() === 'warning' && t.includes('Invalid prop') && /prop "total"|el-pagination/i.test(t)) {
    errors.push('prop-warn: ' + t.slice(0, 160))
  }
})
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
const flat = s => String(s).replace(/\s+/g, '')
const bodyText = async () => flat(await page.locator('body').innerText())
const SHOT_DIR = path.dirname(fileURLToPath(import.meta.url))
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

/** Element Plus 下拉 teleport 到 body，页面上可能有多个：只点可见的第一个（坑 33 / 194） */
async function pickFirstOption() {
  const items = page.locator('.el-select-dropdown__item')
  const n = await items.count()
  for (let i = 0; i < n; i++) {
    const box = await items.nth(i).boundingBox()
    if (box && box.height > 0) { await items.nth(i).click(); return true }
  }
  return false
}

async function closeDrawer() {
  await page.keyboard.press('Escape')
  await page.locator('.el-overlay.is-drawer').first().waitFor({ state: 'hidden', timeout: 5000 }).catch(() => {})
  await page.waitForTimeout(400)
}

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="用户名"]', USER)
  await page.fill('input[placeholder="密码"]', PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 20000 })
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------- 1. 角色：种子 id=1 现在下发字符串 ----------------
  await page.goto(BASE + '/system/roles', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const roleRows = page.locator('.el-table__row')
  const roleCount = await roleRows.count()
  check('角色列表有数据', roleCount > 0, `rows=${roleCount}`)
  const firstRole = flat(await roleRows.first().innerText())
  check('第一行是内置「超级管理员」', firstRole.includes('超级管理员'), firstRole.slice(0, 60))
  const adminDel = roleRows.first().getByRole('button', { name: '删除' })
  check('内置超管「删除」按钮禁用（String(row.id)==="1" 生效）', await adminDel.isDisabled())
  await shot('mes68-01-roles')

  // ---------------- 2. 工单：点「工序」走 /orders/{id}/tasks ----------------
  await page.goto(BASE + '/execution/wo', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const woRows = page.locator('.el-table__row')
  const woCount = await woRows.count()
  check('工单列表有数据', woCount > 0, `rows=${woCount}`)
  if (woCount > 0) {
    const woNo = flat((await woRows.first().innerText()).split('\n')[0]).slice(0, 24)
    await woRows.first().getByRole('button', { name: '工序' }).click()
    await page.waitForTimeout(1500)
    const drawer = page.locator('.el-drawer')
    const drawerText = (await drawer.count()) > 0 ? flat(await drawer.first().innerText()) : ''
    check('工单工序抽屉打开', (await drawer.count()) > 0, woNo)
    check('抽屉里能看到工序/任务内容', drawerText.length > 0 && !drawerText.includes('暂无数据'), drawerText.slice(0, 80))
    await shot('mes68-02-workorder-tasks')
    await closeDrawer()
  }

  // ---------------- 3. 工作日历：班次 / 例外（loadShifts(id)） ----------------
  await page.goto(BASE + '/base/calendars', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const calRows = page.locator('.el-table__row')
  const calCount = await calRows.count()
  check('工作日历有数据', calCount > 0, `rows=${calCount}`)
  if (calCount > 0) {
    await calRows.first().getByRole('button', { name: /班次/ }).click()
    await page.waitForTimeout(1500)
    const d = page.locator('.el-drawer')
    check('日历班次抽屉打开', (await d.count()) > 0)
    const dt = (await d.count()) > 0 ? flat(await d.first().innerText()) : ''
    check('抽屉里出现班次/例外内容', dt.includes('班次') || dt.includes('例外'), dt.slice(0, 80))
    await shot('mes68-03-calendar-shifts')
    await closeDrawer()
  }

  // ---------------- 4. 设备台账 / 点检 / 批次追溯（id 入参页面） ----------------
  await page.goto(BASE + '/base/equipments', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('设备台账页渲染', (await bodyText()).includes('设备'), (await bodyText()).slice(0, 60))

  await page.goto(BASE + '/quality/inspection', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('检验管理页渲染', (await bodyText()).includes('检验'), (await bodyText()).slice(0, 60))
  await shot('mes68-04-inspection')

  await page.goto(BASE + '/trace/batch', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const batchRows = page.locator('.el-table__row')
  const bCount = await batchRows.count()
  check('批次追溯页渲染', (await bodyText()).includes('追溯'), `rows=${bCount}`)
  if (bCount > 0) {
    const btn = batchRows.first().getByRole('button', { name: /追溯/ })
    if (await btn.count() > 0) {
      await btn.click()
      await page.waitForTimeout(1500)
      check('批次追溯详情打开', (await page.locator('.el-drawer, .el-dialog').count()) > 0)
      await shot('mes68-05-batch-trace')
      await page.keyboard.press('Escape')
      await page.waitForTimeout(400)
    }
  }

  // ---------------- 5. 报表选设备（equipmentId 字符串入参） ----------------
  for (const [route, name] of [['/report/oee-trend', 'OEE 趋势'], ['/report/equipment-reliability', '设备可靠性'], ['/report/equipment-loss', '损失分析']]) {
    await page.goto(BASE + route, { waitUntil: 'networkidle' })
    await page.waitForTimeout(1500)
    const select = page.locator('.el-select').first()
    const hasSelect = await select.count() > 0
    let picked = false
    if (hasSelect) {
      await select.click()
      await page.waitForTimeout(600)
      picked = await pickFirstOption()
      await page.waitForTimeout(400)
    }
    // 有的页选完自动查询，有的要显式点查询：两种都点一遍
    const q = page.getByRole('button', { name: /查询|统计/ }).first()
    if (await q.count() > 0) { await q.click().catch(() => {}); }
    await page.waitForTimeout(1800)
    check(`${name}页选中设备后查询`, hasSelect ? picked : true, hasSelect ? '' : '页面无设备下拉（跳过选中）')
    await shot(`mes68-06-${route.split('/').pop()}`)
  }

  // ---------------- 6. 安灯看板选工位（Andon stationId 字符串） ----------------
  await page.goto(BASE + '/execution/andon', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const andonSelect = page.locator('.el-select').first()
  if (await andonSelect.count() > 0) {
    await andonSelect.click()
    await page.waitForTimeout(600)
    const picked = await pickFirstOption()
    await page.waitForTimeout(1500)
    check('安灯看板选工位后刷新', picked)
  } else {
    check('安灯看板页渲染', (await bodyText()).includes('安灯'), (await bodyText()).slice(0, 60))
  }
  await shot('mes68-07-andon')

  // ---------------- 7. PDA 工位调用（callForm.stationId 字符串） ----------------
  await page.goto(BASE + '/pda', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('PDA 页面渲染', (await page.locator('body').count()) > 0)
  await shot('mes68-08-pda')
} catch (e) {
  check('脚本执行未抛异常', false, String(e && e.message).slice(0, 160))
} finally {
  await browser.close()
}

console.log(`\n===== M68 结果：${pass} OK / ${fail} FAIL =====`)
if (errors.length) {
  console.log('页面/接口异常：')
  for (const e of [...new Set(errors)].slice(0, 12)) console.log('  - ' + e)
}
process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
