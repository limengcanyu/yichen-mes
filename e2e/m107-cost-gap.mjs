import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M107 回归：领料成本缺口台账与一键补齐（docs/material-cost-gap-design.md）
// 断言：侧栏入口（生产执行子菜单）、三张口径卡、筛选、一键补齐的收敛提示、零 pageerror / 零 code≠0。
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
  await page.goto(`${BASE}/`, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1200)

  // 1. 侧栏入口（子菜单默认收起，先点开「生产执行」）
  await page.locator('.el-sub-menu__title').filter({ hasText: '生产执行' }).first().click()
  await page.waitForTimeout(500)
  const menu = flat(await page.locator('.el-menu--vertical').first().innerText())
  check('侧栏有「成本缺口」入口', menu.includes('成本缺口'), menu.includes('成本缺口') ? '' : menu.slice(0, 120))

  // 2. 打开页面
  await page.goto(`${BASE}/execution/cost-gaps`, { waitUntil: 'domcontentloaded' })
  await page.locator('.el-card').first().waitFor({ timeout: 15000 })
  await page.waitForTimeout(1200)
  await shot('m107-cost-gap')

  const text = await bodyText()
  check('三张口径卡渲染（缺口行数/涉及单据/缺口数量）',
    text.includes('缺口行数') && text.includes('涉及单据') && text.includes('缺口数量'))
  check('口径说明里解释了事件状态四态',
    text.includes('已投递') && text.includes('待投递') && text.includes('死信') && text.includes('无事件'))
  check('有「一键补齐」按钮', text.includes('一键补齐'))
  check('筛选区三个输入框存在', await page.locator('.toolbar input').count() >= 3)

  // 3. 表格或空态二选一
  const rows = await page.locator('.el-table__body tr').count()
  const empty = await page.locator('.el-empty').count()
  check('表格有行或显示空态', rows > 0 || empty > 0, `rows=${rows} empty=${empty}`)

  // 4. 一键补齐：缺口为 0 时提示 info，否则出现补齐结果 alert
  await page.locator('button').filter({ hasText: '一键补齐' }).first().click()
  await page.waitForTimeout(2500)
  await shot('m107-cost-gap-backfill')
  const after = await bodyText()
  const alertShown = (await page.locator('.el-alert').count()) > 0
  const msgShown = (await page.locator('.el-message').count()) > 0
  check('补齐后有结果反馈（结果条或提示）', alertShown || msgShown, `alert=${alertShown} message=${msgShown}`)
  check('补齐结果含「剩余缺口」或「没有成本缺口」',
    after.includes('剩余缺口') || after.includes('没有成本缺口') || after.includes('缺口已清零'))

  check('无 pageerror / console.error / code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e && e.message ? e.message : String(e)))
  await shot('m107-error').catch(() => {})
} finally {
  await browser.close()
}

console.log(`\nM107 成本缺口回归：通过 ${pass} / 失败 ${fail}`)
process.exit(fail === 0 ? 0 : 1)
