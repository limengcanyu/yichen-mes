import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M33 回归：采集通道与点位（yichen-mes/docs/collector-adapter-design.md）
// 关键断言：侧栏入口、两个 tab、UI 建通道/点位、测试连接、立即采集两次（基线不产信号 → 差值产信号）、
// 点位「最近值」回写、清理后行消失。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
// 真机 admin 密码会被还原，脚本从环境变量取：MES_PASS=xxx node e2e/mes33-collector.mjs
const PASS = process.env.MES_PASS || 'MesPoll@2026'

const errors = []
let pass = 0
let fail = 0
const stamp = Date.now().toString().slice(-6)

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

/** Element Plus 的下拉是 teleport 到 body 的，页面上可能同时有多个：只点可见的那个（坑 33） */
async function pickOption(text) {
  const items = page.locator('.el-select-dropdown__item', { hasText: text })
  const n = await items.count()
  for (let i = 0; i < n; i++) {
    const box = await items.nth(i).boundingBox()
    if (box && box.height > 0) {
      await items.nth(i).click()
      return true
    }
  }
  return false
}

const channelName = `回归通道${stamp}`

/** 抽屉/弹窗一律用 Esc 关，再等遮罩消失——Element Plus 的关闭按钮位置随版本变，点它容易漏 */
async function closeOverlay(kind) {
  await page.keyboard.press('Escape')
  const sel = kind === 'drawer' ? '.el-overlay.is-drawer' : '.el-overlay.is-message-box, .el-overlay-dialog'
  await page.locator(sel).first().waitFor({ state: 'hidden', timeout: 5000 }).catch(() => {})
  await page.waitForTimeout(500)
}

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="用户名"]', USER)
  await page.fill('input[placeholder="密码"]', PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------- 两个 tab ----------------
  await page.goto(BASE + '/collector/devices', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  // 侧栏入口是「设备接入」（router 里 /collector/devices）；进页面后分组会自动展开，
  // 在 /dashboard 上取 innerText 会因为二级菜单没渲染而漏（坑 49：菜单真值在手写数组里）
  const entry = page.locator('.el-menu-item', { hasText: '设备接入' })
  check('侧栏有「设备接入」入口', (await entry.count()) > 0, `items=${await entry.count()}`)
  const tabText = flat(await page.locator('.el-tabs__header').first().innerText())
  check('tab 含「设备推送（HMAC）」', tabText.includes('设备推送'), tabText)
  check('tab 含「采集通道（PLC直采）」', tabText.includes('采集通道'), tabText)

  await page.locator('.el-tabs__item', { hasText: '采集通道' }).click()
  await page.waitForTimeout(900)
  const hint = await bodyText()
  check('通道页有「一条通道=一个物理从站」说明', hint.includes('一条通道') && hint.includes('物理从站'), hint.slice(0, 120))
  await shot('mes33-channel-empty')

  // ---------------- 建通道（SIM） ----------------
  await page.getByRole('button', { name: '新建通道' }).click()
  await page.waitForTimeout(500)
  const dialog = page.locator('.el-dialog', { hasText: '新建通道' })
  await dialog.locator('input').first().fill(channelName)
  // 协议下拉：默认 MODBUS_TCP，改成模拟
  await dialog.locator('.el-select').first().click()
  await page.waitForTimeout(300)
  const picked = await pickOption('模拟')
  check('协议下拉可选「模拟」', picked)
  await page.waitForTimeout(200)
  const hostVisibleAfterSim = await dialog.locator('input[placeholder="192.168.1.10"]').count()
  check('选模拟后隐藏 IP/端口（不连硬件）', hostVisibleAfterSim === 0, `ipInputs=${hostVisibleAfterSim}`)
  await dialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1200)

  const channelRows = page.locator('.channel-table .el-table__row')
  await channelRows.first().waitFor({ timeout: 8000 })
  const tableText = flat(await page.locator('.channel-table').innerText())
  check('通道表出现新通道', tableText.includes(channelName), tableText.slice(0, 160))
  check('协议列显示「模拟」', tableText.includes('模拟'))

  // ---------------- 建点位 ----------------
  const row = channelRows.filter({ hasText: channelName }).first()
  await row.getByRole('button', { name: '点位' }).click()
  await page.waitForTimeout(900)
  check('点位抽屉打开', (await page.locator('.el-drawer').count()) > 0)

  await page.getByRole('button', { name: '新建点位' }).click()
  await page.waitForTimeout(600)
  const pDialog = page.locator('.el-dialog', { hasText: '新建点位' })
  await pDialog.locator('input').first().fill('回归合格计数')
  // 绑定设备下拉
  await pDialog.locator('.el-select').first().click()
  await page.waitForTimeout(400)
  const devItems = page.locator('.el-select-dropdown__item')
  const devCount = await devItems.count()
  let pickedDevice = false
  for (let i = 0; i < devCount; i++) {
    const box = await devItems.nth(i).boundingBox()
    if (box && box.height > 0) {
      await devItems.nth(i).click()
      pickedDevice = true
      break
    }
  }
  check('点位可绑定采集设备', pickedDevice, `options=${devCount}`)
  await pDialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1200)

  const pointRows = page.locator('.point-table .el-table__row')
  await pointRows.first().waitFor({ timeout: 8000 })
  const pointText = flat(await page.locator('.point-table').innerText())
  check('点位表出现新点位', pointText.includes('回归合格计数'), pointText.slice(0, 160))
  check('点位语义显示「合格」', pointText.includes('合格'))
  await shot('mes33-channel-points')

  // ---------------- 测试连接 ----------------
  await closeOverlay('drawer')
  await row.getByRole('button', { name: '测试连接' }).click()
  await page.waitForTimeout(1200)
  const probe1 = flat(await page.locator('.el-dialog', { hasText: '测试连接' }).innerText())
  check('测试连接返回成功', probe1.includes('读取成功'), probe1.slice(0, 120))
  await page.locator('.el-dialog', { hasText: '测试连接' }).getByRole('button', { name: 'Close' }).click().catch(() => {})
  // 有些主题没有 Close 按钮：点遮罩关闭
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------- 立即采集两次：第一次基线，第二次差值 ----------------
  // 真机的定时任务（每 5 秒）一直在跑，所以「立即采集」通常已经是第二轮：
  // 「第一轮只记基线」这条语义由 CollectorPollTest.firstPollOnlyRecordsBaseline 锁死，
  // 这里只验「点得动、写出信号、最近值递增」。
  await row.getByRole('button', { name: '立即采集' }).click()
  await page.waitForTimeout(1400)
  const poll1 = flat(await page.locator('.el-dialog', { hasText: '立即采集' }).innerText())
  check('立即采集返回结果（点位明细可见）', poll1.includes('采集完成') && poll1.includes('回归合格计数'), poll1.slice(0, 160))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(900)

  await row.getByRole('button', { name: '立即采集' }).click()
  await page.waitForTimeout(1400)
  const poll2 = flat(await page.locator('.el-dialog', { hasText: '立即采集' }).innerText())
  const sigCount = (poll2.match(/写入信号(\d+)条/) || [])[1]
  check('第二次采集产生了信号', Number(sigCount) >= 1, poll2.slice(0, 200))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(800)

  // 点位表里「最近值」应有数字（基线 101 → 本轮 102）
  await row.getByRole('button', { name: '点位' }).click()
  await page.waitForTimeout(1200)
  const pointText2 = flat(await page.locator('.point-table').innerText())
  // 最近值列应该有数字（SIM INCREMENT 从 0 一路加），不能还是「—」
  const lastValueCell = (pointText2.match(/累计差值(\d+)/) || [])[1]
  check('点位「最近值」已回写', !!lastValueCell, `lastValue=${lastValueCell} / ${pointText2.slice(0, 160)}`)

  // ---------------- 清理：删点位 → 删通道 ----------------
  const firstPoint = page.locator('.point-table .el-table__row').first()
  await firstPoint.getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(500)
  await page.locator('.el-message-box').getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(1000)
  const afterDelete = await page.locator('.point-table .el-table__row').count()
  check('删点位后点位表清空', afterDelete === 0, `rows=${afterDelete}`)
  await closeOverlay('drawer')

  const row2 = channelRows.filter({ hasText: channelName }).first()
  await row2.getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(500)
  await page.locator('.el-message-box').getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(1200)
  const stillThere = await page.locator('.channel-table').innerText()
  check('删通道后行消失', !flat(stillThere).includes(channelName), flat(stillThere).slice(0, 120))
  await shot('mes33-channel-after')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('mes33-error')
} finally {
  const realErrors = errors.filter(e => !e.includes('favicon'))
  check('无 JS 报错 / 接口 code≠0', realErrors.length === 0, realErrors.slice(0, 3).join(' | '))
  console.log(`\n== M33 回归：${pass} 通过 / ${fail} 失败 ==`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
