import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M124 回归：委外发料成本按行回写 + 缺口原因三态 + 单行回填
// 断言：侧栏入口、原因列三态标签、委外单号副行、按原因给不给「回填」按钮、
// 点回填后的收敛提示、零 pageerror / 零 code≠0。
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
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `ui-shots/${name}.png`), fullPage: false })

async function login() {
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded' })
  await page.locator('input').first().fill(USER)
  await page.locator('input[type="password"]').first().fill(PASS)
  const submit = page.locator('button.submit').first()
  if (await submit.count()) {
    await submit.click()
  } else {
    await page.locator('input[type="password"]').first().press('Enter')
  }
  await page.waitForTimeout(1500)
  await page.waitForFunction(() => !!localStorage.getItem('token'), null, { timeout: 10000 })
}

/** 按「领料单号」列定位行（表格里单号是唯一键，比按行序取稳） */
const rowOf = docNo => page.locator('.el-table__body tr').filter({ hasText: docNo }).first()

try {
  await login()
  await page.goto(`${BASE}/`, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1200)

  await page.locator('.el-sub-menu__title').filter({ hasText: '生产执行' }).first().click()
  await page.waitForTimeout(500)
  const menu = flat(await page.locator('.el-menu--vertical').first().innerText())
  check('侧栏有「成本缺口」入口', menu.includes('成本缺口'))

  await page.goto(`${BASE}/execution/cost-gaps`, { waitUntil: 'domcontentloaded' })
  await page.locator('.el-card').first().waitFor({ timeout: 15000 })
  await page.waitForTimeout(1500)

  const text = await bodyText()
  check('表头有「原因」列', text.includes('原因'))
  check('口径说明写了三态含义',
    text.includes('事件失败') && text.includes('待回填') && text.includes('历史缺行成本'))
  await shot('m124-01-cost-gap-reason')

  const rows = page.locator('.el-table__body tr')
  const rowCount = await rows.count()
  const text2 = await bodyText()

  // 4 张委外发料单的成本已按行回填/指纹回填补齐，不应再挂在台账上
  const closed = ['MR202612290001', 'MR202612290004', 'MR202612300001', 'MR202612300002']
  check('已回填的 4 张委外单都已离开台账',
    closed.every(d => !text2.includes(d)), closed.filter(d => text2.includes(d)).join(','))

  if (rowCount > 0) {
    // 台账里还有行时，逐个核对「原因」列与操作列是否自洽
    const legacy = rowOf('MB202612170004')
    if (await legacy.count()) {
      const legacyText = flat(await legacy.innerText())
      check('历史缺行成本行不给「回填」按钮', !legacyText.includes('回填'), legacyText.slice(0, 100))
    }
    check('每行都标了原因（三态之一）',
      await page.locator('.el-table__body tr').evaluateAll(trs => trs.every(tr =>
        /待回填|事件失败|历史缺行成本/.test(tr.innerText))))
  } else {
    check('台账已清零，显示空态', text2.includes('没有成本缺口'), text2.slice(-80))
  }

  // 一键补齐：清零后应给 success，还有行则给 warning；两种都不能是「静默无提示」
  await page.locator('button').filter({ hasText: '一键补齐' }).first().click()
  await page.waitForTimeout(1200)
  const msg = (await page.locator('.el-message').allInnerTexts().catch(() => [])).join('|').replace(/\s+/g, '')
  check('一键补齐给出明确收敛提示',
    msg.includes('缺口已清零') || msg.includes('仍有') || msg.includes('没有需要处理'), msg || '(无消息气泡)')
  await shot('m124-02-backfill-result')

  check('零 pageerror / 零接口 code≠0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await shot('m124-99-error')
} finally {
  console.log(`\n===== M124 ${pass} OK / ${fail} FAIL =====`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
