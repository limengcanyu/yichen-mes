import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M108 回归：成本缺口台账里的「重推死信」（docs/cost-gap-repush-design.md）
// 断言：重推按钮存在且默认可用性跟着死信行走、确认弹窗、结果里 remaining 行数正确（不再错报 0）、
//       死信标签能悬停看到 ERP 拒绝原因、零 pageerror / 零 code≠0。
// 反向验证：把 CostGap.vue 的「重推死信」按钮改成 v-if="false" → 第 2 条必须变红。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = process.env.MES_BASE || 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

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

async function login() {
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded' })
  await page.locator('input').first().fill(USER)
  await page.locator('input[type="password"]').first().fill(PASS)
  await page.locator('button').filter({ hasText: /登录/ }).first().click()
  await page.waitForTimeout(1500)
  await page.waitForFunction(() => !!localStorage.getItem('token'), null, { timeout: 10000 })
}

try {
  await login()

  // 1. 打开成本缺口页
  await page.goto(`${BASE}/execution/cost-gaps`, { waitUntil: 'domcontentloaded' })
  // 等首屏接口回来：按钮可用性依赖 records 里的 eventState，接口没回来时它会一直是 disabled
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(800)
  const before = await bodyText()
  check('页面打开且显示缺口口径卡', before.includes('缺口行数') && before.includes('一键补齐'))

  // 2. 重推按钮存在
  const repushBtn = page.locator('button').filter({ hasText: '重推死信' }).first()
  const hasBtn = await repushBtn.count() > 0
  check('存在「重推死信」按钮', hasBtn)
  if (!hasBtn) throw new Error('没有重推按钮，后续断言无意义')

  const deadCount = await page.locator('.el-table__body .el-tag', { hasText: '死信' }).count()
  check('台账里存在死信行（真机现场保留）', deadCount > 0, `死信标签 ${deadCount} 个`)

  // 3. 按钮可用性跟着死信行走
  const disabled = await repushBtn.isDisabled()
  check('有死信时按钮可用', deadCount === 0 || !disabled, disabled ? '按钮被禁用' : '')

  // 4. 死信标签能悬停看到失败原因
  if (deadCount > 0) {
    const tag = page.locator('.el-table__body .el-tag', { hasText: '死信' }).first()
    await tag.hover()
    await page.waitForTimeout(800)
    const tip = await page.locator('.el-popper').filter({ hasText: /ERP|库存|未配置|连接/ }).count()
    check('死信标签悬停能看到 ERP 拒绝原因', tip > 0)
    await shot('m108-cost-gap-repush-before')
  }

  // 5. 点重推 → 确认弹窗 → 确认
  await repushBtn.click()
  await page.waitForTimeout(600)
  const boxText = flat(await page.locator('.el-message-box').innerText().catch(() => ''))
  check('弹窗说明幂等（不会重复扣库存）', boxText.includes('幂等') || boxText.includes('不会重复扣库存'), boxText.slice(0, 80))
  await page.locator('.el-message-box__btns button').filter({ hasText: /重推/ }).first().click()
  await page.waitForTimeout(2500)

  // 6. 结果条：命令数正确、剩余缺口不再错报 0
  const after = await bodyText()
  check('出现重推结果条', after.includes('重推完成'), after.includes('重推完成') ? '' : after.slice(0, 120))
  const remaining = await page.evaluate(() => {
    const t = document.body.innerText.replace(/\s+/g, '')
    const m = t.match(/剩余缺口(\d+)行/)
    return m ? Number(m[1]) : -1
  })
  const tableRows = await page.locator('.el-table__body tr').count()
  check('剩余缺口行数与表格一致（不再错报 0）', remaining === tableRows,
    `结果条 ${remaining} / 表格 ${tableRows}`)
  check('本轮投递失败时给出「全部失败」提示', remaining > 0 ? after.includes('全部失败') : true)
  await shot('m108-cost-gap-repush-after')

  // 7. 页面无 JS 报错、无接口 code≠0
  check('零 pageerror / console.error', errors.filter(e => !e.startsWith('api ')).length === 0,
    errors.filter(e => !e.startsWith('api ')).slice(0, 2).join(' | '))
  check('零接口 code≠0', errors.filter(e => e.startsWith('api ')).length === 0,
    errors.filter(e => e.startsWith('api ')).slice(0, 2).join(' | '))
} catch (e) {
  check('脚本异常终止：' + e.message, false)
} finally {
  await browser.close()
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  process.exit(fail === 0 ? 0 : 1)
}
