import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M34 回归：OPC-UA 适配（yichen-mes/docs/opcua-adapter-design.md）
// 需要独立 OPC-UA Server 在 127.0.0.1:4841（节点 ns=2;s=MES.Count / MES.Run / MES.Temp）。
// 关键断言：协议下拉有 OPC-UA、端口自动 4840、不显示站号、安全策略提示、地址列 opc.tcp://、
// 点位地址 hint 是 NodeId、测试连接/立即采集能读到真 Server、凭据「已配置 → 清空」闭环。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'MesOpcUa@2026'

const errors = []
let pass = 0
let fail = 0
const stamp = Date.now().toString().slice(-6)
const channelName = `回归OPCUA${stamp}`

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

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="用户名"]', USER)
  await page.fill('input[placeholder="密码"]', PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------- 入口与说明 ----------------
  await page.goto(BASE + '/collector/devices', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('侧栏有「设备接入」入口', (await page.locator('.el-menu-item', { hasText: '设备接入' }).count()) > 0)
  await page.locator('.el-tabs__item', { hasText: '采集通道' }).click()
  await page.waitForTimeout(900)
  const hint = await bodyText()
  check('通道页说明含 OPC-UA', hint.includes('OPC-UA'), hint.slice(0, 140))

  // ---------------- 新建通道：选 OPC-UA ----------------
  await page.getByRole('button', { name: '新建通道' }).click()
  await page.waitForTimeout(500)
  const dialog = page.locator('.el-dialog', { hasText: '新建通道' })
  await dialog.locator('input').first().fill(channelName)
  await dialog.locator('.el-select').first().click()
  await page.waitForTimeout(300)
  check('协议下拉有「OPC-UA」', await pickOption('OPC-UA'))
  await page.waitForTimeout(400)
  const portVal = await dialog.locator('.el-form-item', { hasText: '端口' }).locator('input').first().inputValue()
  check('切换 OPC-UA 后端口默认 4840', portVal === '4840', `port=${portVal}`)
  check('OPC-UA 不显示「站号」', (await dialog.locator('.el-form-item', { hasText: '站号' }).count()) === 0)
  const opcText = flat(await dialog.innerText())
  check('显示 SecurityPolicy.None 提示', opcText.includes('SecurityPolicy.None'), opcText.slice(0, 160))
  const hostPh = await dialog.locator('.el-form-item', { hasText: '主机' }).locator('input').first().getAttribute('placeholder')
  check('host 提示不要带 opc.tcp://', (hostPh || '').includes('不要带'), hostPh)
  await dialog.locator('.el-form-item', { hasText: '主机' }).locator('input').first().fill('127.0.0.1')
  await dialog.locator('.el-form-item', { hasText: '端口' }).locator('input').first().fill('4841')
  await dialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1400)

  const rows = page.locator('.channel-table .el-table__row')
  await rows.first().waitFor({ timeout: 8000 })
  const tableText = flat(await page.locator('.channel-table').innerText())
  check('通道表出现新通道', tableText.includes(channelName), tableText.slice(0, 160))
  check('协议列显示「OPC-UA」', tableText.includes('OPC-UA'))
  check('地址列显示 opc.tcp://127.0.0.1:4841', tableText.includes('opc.tcp://127.0.0.1:4841'), tableText.slice(0, 200))
  await shot('mes34-opcua-list')

  const row = rows.filter({ hasText: channelName }).first()

  // ---------------- 点位：NodeId 提示 ----------------
  await row.getByRole('button', { name: '点位' }).click()
  await page.waitForTimeout(900)
  // 页面上可能残留别的抽屉（信号流水），按通道名锁定当前那个
  const drawerText = flat(await page.locator('.el-drawer', { hasText: channelName }).innerText())
  check('点位抽屉 hint 是 NodeId 格式', drawerText.includes('NodeId') && drawerText.includes('ns=2;s='), drawerText.slice(0, 160))

  await page.getByRole('button', { name: '新建点位' }).click()
  await page.waitForTimeout(600)
  const pDialog = page.locator('.el-dialog', { hasText: '新建点位' })
  const addrPh = await pDialog.locator('.el-form-item', { hasText: '地址' }).locator('input').first().getAttribute('placeholder')
  check('地址 placeholder 是 ns=2;s=…', (addrPh || '').includes('ns=2;s='), addrPh)
  const pText = flat(await pDialog.innerText())
  check('数据类型说明 Variant 为准', pText.includes('Variant'), pText.slice(0, 160))
  check('OPC-UA 隐藏「字序」', (await pDialog.locator('.el-form-item', { hasText: '字序' }).count()) === 0)

  await pDialog.locator('.el-form-item', { hasText: '名称' }).locator('input').first().fill('回归OPC合格计数')
  await pDialog.locator('.el-select').first().click()
  await page.waitForTimeout(400)
  let pickedDevice = false
  const devItems = page.locator('.el-select-dropdown__item')
  for (let i = 0; i < await devItems.count(); i++) {
    const box = await devItems.nth(i).boundingBox()
    if (box && box.height > 0) { await devItems.nth(i).click(); pickedDevice = true; break }
  }
  check('点位可绑定采集设备', pickedDevice)
  await pDialog.locator('.el-form-item', { hasText: '地址' }).locator('input').first().fill('ns=2;s=MES.Count')
  await pDialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1400)
  const pointText = flat(await page.locator('.point-table').innerText())
  check('点位表出现 ns=2;s=MES.Count', pointText.includes('ns=2;s=MES.Count'), pointText.slice(0, 160))
  await shot('mes34-opcua-points')
  await closeOverlay('drawer')

  // ---------------- 测试连接 / 立即采集 ----------------
  await row.getByRole('button', { name: '测试连接' }).click()
  await page.waitForTimeout(1800)
  const probe = flat(await page.locator('.el-dialog', { hasText: '测试连接' }).innerText())
  check('测试连接读到真 Server', probe.includes('读取成功') && probe.includes('MES.Count'), probe.slice(0, 160))
  await closeOverlay('dialog')

  await row.getByRole('button', { name: '立即采集' }).click()
  await page.waitForTimeout(2000)
  const pollText = flat(await page.locator('.el-dialog', { hasText: '立即采集' }).innerText())
  check('立即采集有结果', pollText.includes('采集完成'), pollText.slice(0, 160))
  await closeOverlay('dialog')

  // ---------------- 凭据：已配置 → 清空 ----------------
  await row.getByRole('button', { name: '编辑' }).click()
  await page.waitForTimeout(700)
  const editDialog = page.locator('.el-dialog', { hasText: '编辑通道' })
  await editDialog.locator('textarea').first().fill('{"user":"ops","password":"p@ss"}')
  await editDialog.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1400)
  const tableText2 = flat(await page.locator('.channel-table').innerText())
  check('配了凭据后地址列出现「凭据」标记', tableText2.includes('凭据'), tableText2.slice(0, 200))

  await rows.filter({ hasText: channelName }).first().getByRole('button', { name: '编辑' }).click()
  await page.waitForTimeout(700)
  const editDialog2 = page.locator('.el-dialog', { hasText: '编辑通道' })
  const editText = flat(await editDialog2.innerText())
  check('编辑弹窗提示「当前已配置」', editText.includes('当前已配置'), editText.slice(0, 200))
  check('有「清空凭据」按钮', (await editDialog2.getByRole('button', { name: '清空凭据' }).count()) > 0)
  await editDialog2.getByRole('button', { name: '清空凭据' }).click()
  await page.waitForTimeout(400)
  await editDialog2.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1400)
  const tableText3 = flat(await page.locator('.channel-table').innerText())
  check('清空后「凭据」标记消失', !tableText3.includes('凭据'), tableText3.slice(0, 200))
  await shot('mes34-opcua-cleared')

  // ---------------- 清理 ----------------
  await rows.filter({ hasText: channelName }).first().getByRole('button', { name: '点位' }).click()
  await page.waitForTimeout(900)
  await page.locator('.point-table .el-table__row').first().getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(500)
  await page.locator('.el-message-box').getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(1000)
  check('删点位后点位表清空', (await page.locator('.point-table .el-table__row').count()) === 0)
  await closeOverlay('drawer')

  await rows.filter({ hasText: channelName }).first().getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(500)
  await page.locator('.el-message-box').getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(1200)
  check('删通道后行消失', !flat(await page.locator('.channel-table').innerText()).includes(channelName))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await shot('mes34-error')
} finally {
  const realErrors = errors.filter(e => !e.includes('favicon'))
  check('无 JS 报错 / 接口 code≠0', realErrors.length === 0, realErrors.slice(0, 3).join(' | '))
  console.log(`\n== M34 回归：${pass} 通过 / ${fail} 失败 ==`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
