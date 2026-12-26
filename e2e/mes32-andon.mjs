import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M32 回归：安灯呼叫（yichen-mes/docs/andon-call-design.md）
// 关键断言：侧栏入口、管理页统计卡与主表口径（只含人工呼叫）、关闭必须填结果、
// 大屏安灯面板、PDA 呼叫 tab 全链路（建单 → 处理中 → 关闭）、后端 label 透出。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
// 真机 admin 密码会被还原，脚本从环境变量取：MES_PASS=xxx node e2e/mes32-andon.mjs
const PASS = process.env.MES_PASS || 'MesAndon@2026'

const errors = []
let pass = 0
let fail = 0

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
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')
const bodyText = async () => flat(await page.locator('body').innerText())
// 截图落到脚本所在目录（与 cwd 无关）：从仓库根跑 node e2e/xxx.mjs 时不会生成 e2e/e2e/
const SHOT_DIR = path.dirname(fileURLToPath(import.meta.url))
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="用户名"]', USER)
  await page.fill('input[placeholder="密码"]', PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------- 侧栏入口（坑 49：路由 + 菜单同批） ----------------
  await page.goto(BASE + '/dashboard', { waitUntil: 'networkidle' })
  await page.waitForTimeout(800)
  const exeMenu = page.locator('.el-sub-menu__title', { hasText: '生产执行' })
  if (await exeMenu.count()) await exeMenu.first().click()
  await page.waitForTimeout(600)
  const andonEntry = page.locator('.el-menu-item', { hasText: '安灯看板' })
  const sideText = flat(await page.locator('.el-menu').first().innerText())
  check('侧栏「生产执行 → 安灯看板」入口存在', (await andonEntry.count()) > 0, `menuItems=${await andonEntry.count()} / ${sideText.slice(0, 120)}`)

  // ---------------- 造数：一条人工呼叫（保证主表非空，脚本可重复跑） ----------------
  const seeded = await page.evaluate(async () => {
    const token = localStorage.getItem('token')
    const h = { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token }
    const st = await (await fetch('/api/v1/base/stations?pageNum=1&pageSize=5', { headers: h })).json()
    const station = (st.data?.records || []).find(x => x.code === 'ST-ASM') || (st.data?.records || [])[0]
    if (!station) return { error: 'no station' }
    const r = await (await fetch('/api/v1/execution/exceptions', {
      method: 'POST', headers: h,
      body: JSON.stringify({ stationId: station.id, type: 'MATERIAL_SHORTAGE', description: 'M32 浏览器回归造数' })
    })).json()
    return { code: r.code, id: r.data?.id, station: station.name, msg: r.message }
  })
  check('造数：人工缺料呼叫创建成功', seeded.code === 0, JSON.stringify(seeded))
  await page.waitForTimeout(300)

  // ---------------- 管理端安灯看板 ----------------
  await page.goto(BASE + '/execution/andon', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  // 统计区 7 张卡：5 张是 el-statistic（纯计数），MTTA/MTTR 是带单位文本块（ElStatistic 的 value 只收 Number，
  // 传 "—" / "12.3 分" 会打 Invalid prop），所以按 .stats 的子元素个数与整体文本断言，不依赖具体组件。
  const statBox = page.locator('.stats')
  const statCount = await statBox.locator('> *').count()
  const statText = flat(await statBox.innerText())
  check('7 个统计卡都在', statCount === 7, String(statCount) + ' :: ' + statText)
  check('统计卡含 MTTA/MTTR', statText.includes('MTTA') && statText.includes('MTTR'), statText)
  const mttaTail = statText.split('MTTA')[1] || ''
  check('MTTA 值是「—」或「x.x 分」', /^(—|\d+\.\d分)/.test(mttaTail), mttaTail.slice(0, 20))

  const numOf = async i => parseInt(flat(await page.locator('.el-statistic__content').nth(i).innerText()).replace(/[^\d-]/g, ''), 10)
  const closedBefore = await numOf(4)

  const slaHint = await bodyText()
  check('阈值文案透出 SLA 配置', slaHint.includes('缺料10') || slaHint.includes('缺料 10'))

  const rows = page.locator('.main-table .el-table__row')
  const rowCount = await rows.count()
  check('主表有未关闭呼叫行', rowCount >= 1, `rows=${rowCount}`)
  const firstRow = rowCount ? flat(await rows.first().innerText()) : ''
  check('类型显示后端中文名「缺料」', firstRow.includes('缺料'), firstRow.slice(0, 60))
  check('工位名回填「装配工位」', firstRow.includes('装配工位'), firstRow.slice(0, 60))
  await shot('mes32-andon-board')

  // 关闭：先空结果被拦，再填结果成功
  await rows.first().getByRole('button', { name: '关闭' }).click()
  await page.waitForTimeout(400)
  const dialog = page.locator('.el-dialog')
  check('关闭弹窗打开', (await dialog.count()) > 0)
  await dialog.getByRole('button', { name: '确认关闭' }).click()
  await page.waitForTimeout(500)
  check('处理结果为空被拦', (await bodyText()).includes('请填写处理结果'))
  await dialog.locator('textarea').fill('回归：已补料并复位')
  await dialog.getByRole('button', { name: '确认关闭' }).click()
  await page.waitForTimeout(1200)
  const afterClose = flat(await page.locator('body').innerText())
  check('关闭后主表清空', (await page.locator('.main-table .el-table__row').count()) === 0)
  const closedAfter = await numOf(4)
  check('今日已关闭计数 +1', closedAfter === closedBefore + 1, `${closedBefore} → ${closedAfter}`)

  const switchText = await bodyText()
  check('自动刷新开关存在', switchText.includes('30秒自动刷新') || switchText.includes('30 秒自动刷新'))

  // ---------------- 大屏安灯面板 ----------------
  await page.goto(BASE + '/report/board', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const panel = page.locator('.andon-panel')
  check('大屏有「安灯 · 未关闭呼叫」面板', (await panel.count()) > 0)
  const panelText = (await panel.count()) ? flat(await panel.first().innerText()) : ''
  check('大屏安灯区显示「车间正常」', panelText.includes('车间正常'), panelText.slice(0, 60))
  await shot('mes32-board-andon')

  // ---------------- PDA 呼叫 tab ----------------
  await page.goto(BASE + '/pda', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1000)
  const callTab = page.locator('.pda-tabs .tab', { hasText: '呼叫' })
  check('PDA 有「呼叫」tab', (await callTab.count()) > 0)
  await callTab.first().click()
  await page.waitForTimeout(600)

  const callBtns = page.locator('.call-btn')
  const btnTexts = await callBtns.allInnerTexts()
  check('5 个呼叫大按钮', btnTexts.length === 5, btnTexts.join('|'))
  check('按钮含缺料/设备故障/质量问题/换型', ['缺料', '设备故障', '质量问题', '换型'].every(t => btnTexts.includes(t)), btnTexts.join('|'))

  // 不选工位/工单直接呼叫 → 拦
  await callBtns.filter({ hasText: '质量问题' }).first().click()
  await page.waitForTimeout(500)
  check('未选工位工单时被拦', (await bodyText()).includes('先选工位或工单'))

  // 选工位（跳过「不指定工位」）
  const stationSelect = page.locator('.form-select').first()
  const options = await stationSelect.locator('option').allInnerTexts()
  await stationSelect.selectOption({ index: 1 })
  await page.waitForTimeout(800)
  check('工位下拉有可选项', options.length >= 2, options.join('|'))

  await page.locator('.call-btn', { hasText: '质量问题' }).first().click()
  await page.waitForTimeout(1500)
  const afterCall = flat(await page.locator('body').innerText())
  check('呼叫成功并出现在未关闭列表', afterCall.includes('未关闭呼叫') && afterCall.includes('质量问题'), '')

  const callCards = page.locator('.pda-body .card').filter({ hasText: '质量问题' })
  check('呼叫卡片带工位与等待时长', (await callCards.count()) > 0 && flat(await callCards.first().innerText()).includes('已等待'), '')

  await callCards.first().getByRole('button', { name: '处理中' }).click()
  await page.waitForTimeout(1200)
  check('PDA 标记「处理中」成功', flat(await page.locator('body').innerText()).includes('处理中'))

  await page.locator('.pda-body .card').filter({ hasText: '质量问题' }).first()
    .getByRole('button', { name: '关闭' }).click()
  await page.waitForTimeout(500)
  const sheet = page.locator('.sheet')
  check('PDA 关闭弹层打开', (await sheet.count()) > 0)
  await sheet.getByRole('button', { name: '确认关闭' }).click()
  await page.waitForTimeout(400)
  check('PDA 空结果被拦', (await bodyText()).includes('请填写处理结果'))
  await sheet.locator('input').fill('回归：现场已处理')
  await sheet.getByRole('button', { name: '确认关闭' }).click()
  await page.waitForTimeout(1500)
  const afterPdaClose = flat(await page.locator('body').innerText())
  check('PDA 关闭后列表回到「车间正常」', afterPdaClose.includes('车间正常，没有未关闭呼叫'), '')
  await shot('mes32-pda-andon')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常中断 → ' + e.message)
} finally {
  check('无页面/接口错误', errors.length === 0, errors.slice(0, 5).join(' | '))
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
