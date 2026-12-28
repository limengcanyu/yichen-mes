import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M117 回归：MRP 自制件生产批量取整（docs/mrp-make-lot-sizing-design.md）
// 断言要点：
//  1. 自制件的「建议开工量」与「净需求」必须同时对得上：净需求是缺口事实、建议量才是要开的工；
//     M-MKL-E2E-1 净需求 77、最小生产 60 / 舍入 10 → 先舍入 80（80 > 60 不再抬）→ 建议 80、多产 3；
//  2. 与采购侧互不污染：自制取整不写采购的汇总计数，采购表里不能出现自制件的「建议」行；
//  3. 「建议」仍写在「净需求」格内第二行，**没有新增列**——M116 刚把 14 列压到 9 列，加列会再溢出。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1100 }, acceptDownloads: true })
page.setDefaultTimeout(15000)
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => {
  if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200))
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
const SHOT_DIR = path.dirname(fileURLToPath(import.meta.url))
const shot = async name => page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: false })

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="用户名"]', USER)
  await page.fill('input[placeholder="密码"]', PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 20000 })
  check('登录成功', !page.url().includes('/login'))

  // ---------------- MRP 净需求 ----------------
  await page.goto(BASE + '/execution/mrp', { waitUntil: 'networkidle' })
  await page.getByRole('button', { name: '计算净需求' }).click()
  await page.waitForTimeout(2500)

  const makeTable = page.locator('.el-table').nth(0)
  const buyTable = page.locator('.el-table').nth(1)
  const makeHeader = flat(await makeTable.locator('.el-table__header').innerText())
  check('自制件表头无独立「建议开工量」列（合并进净需求格内）',
    !makeHeader.includes('建议开工量'), makeHeader.slice(0, 120))
  check('自制件表头仍有「净需求」列', makeHeader.includes('净需求'))

  // 自制件汇总条
  const makeAlert = flat(await page.locator('.el-alert').filter({ hasText: '生产批量取整' }).first().innerText().catch(() => ''))
  check('出现「有行按生产批量取整」汇总条', makeAlert.includes('生产批量取整'), makeAlert.slice(0, 90))
  check('汇总条写明多产 3', makeAlert.includes('多产3'), makeAlert.slice(0, 140))
  check('汇总条写明按最小生产量 / 舍入倍数取整',
    makeAlert.includes('最小生产量') && makeAlert.includes('生产舍入倍数'), makeAlert.slice(0, 160))

  // 目标行
  const makeRow = makeTable.locator('.el-table__row').filter({ hasText: 'M-MKL-E2E-1' }).first()
  const hasMakeRow = await makeRow.count() > 0
  check('自制件里出现 M-MKL-E2E-1 行', hasMakeRow)
  const makeRowText = hasMakeRow ? flat(await makeRow.innerText()) : ''
  check('净需求仍是 77（未被取整改写）', makeRowText.includes('77'), makeRowText.slice(0, 160))
  check('第二行显示「建议 80」', makeRowText.includes('建议80'), makeRowText.slice(0, 200))
  check('自制表只有这一行带「建议」字样（取整标签不串行）',
    await makeTable.locator('.lot-line').count() === 1,
    `lot-line=${await makeTable.locator('.lot-line').count()}`)
  await shot('m117-01-make-lot')

  // 悬浮提示：净需求 / 最小生产 / 舍入 / 多产 四件事
  await makeRow.locator('.lot-line').first().hover()
  await page.waitForTimeout(900)
  const tipText = flat(await page.locator('.el-popper').filter({ hasText: '最小生产' }).first().innerText().catch(() => ''))
  check('取整提示含「净需求 77」', tipText.includes('净需求77'), tipText.slice(0, 120))
  check('取整提示含「最小生产 60」', tipText.includes('最小生产60'), tipText.slice(0, 140))
  check('取整提示含「舍入 10」', tipText.includes('舍入10'), tipText.slice(0, 140))
  check('取整提示含「多产 3」', tipText.includes('多产3'), tipText.slice(0, 140))
  await shot('m117-02-make-lot-tooltip')
  await page.keyboard.press('Escape')

  // 互不污染：采购表里不能出现自制件的取整行，采购汇总条数字不变（1 行 / 多买 463）
  // 采购行是否取整取决于当批数据（M-LOT-E2E-1 落单后净需求已被工单抵掉，可能一行都没有），
  // 所以这里不锁「一定有几行」，只锁「两张表各自自洽、彼此不串」：
  //   采购表没有 .lot-line ⇔ 没有采购取整汇总条；且采购汇总条里不能出现自制的「多产」字样。
  const buyLotRows = await buyTable.locator('.lot-line').count()
  const buyAlertHas = await page.locator('.el-alert').filter({ hasText: '采购批量取整' }).count() > 0
  const buyAlert = buyAlertHas
    ? flat(await page.locator('.el-alert').filter({ hasText: '采购批量取整' }).first().innerText())
    : ''
  check('采购表取整行与采购汇总条自洽（不混入自制行）',
    (buyLotRows === 0) === !buyAlertHas, `lot-line=${buyLotRows} alert=${buyAlertHas}`)
  check('采购汇总条里没有自制的「多产」字样', !buyAlert.includes('多产'), buyAlert.slice(0, 140))

  // 净需求列仍在首屏（M116 的列宽结论不能被这一版推翻）
  const netHeader = makeTable.locator('th').filter({ hasText: '净需求' }).first()
  const netBox = await netHeader.boundingBox()
  const tableBox = await makeTable.boundingBox()
  check('自制表净需求列仍在可视区',
    !!netBox && !!tableBox && netBox.x + netBox.width <= tableBox.x + tableBox.width + 2,
    netBox ? `净需求右边界 ${Math.round(netBox.x + netBox.width)} / 表右 ${Math.round(tableBox.x + tableBox.width)}` : 'no box')

  // 导出表头：两类件共用「建议下单/开工量」，自制行也要有值
  const [download] = await Promise.all([
    page.waitForEvent('download', { timeout: 15000 }),
    page.getByRole('button', { name: /导出/ }).first().click()
  ])
  const csvPath = await download.path()
  const fs = await import('node:fs')
  const csv = fs.readFileSync(csvPath, 'utf8')
  const head = csv.split(/\r?\n/)[0]
  check('CSV 表头是「建议下单/开工量」', flat(head).includes('建议下单/开工量'), head.slice(0, 160))
  // 同一物料可能有多行（交期不同），要求存在任一行建议量 = 80
  const makeLines = csv.split(/\r?\n/).filter(l => l.includes('M-MKL-E2E-1'))
  check('CSV 自制行填了建议量 80', makeLines.some(l => /,80,/.test(l)), makeLines.join(' | ').slice(0, 300))

  // 落单确认文案：两类件各自按建议量
  await page.getByRole('button', { name: /落单（/ }).click()
  await page.waitForTimeout(800)
  const boxText = flat(await page.locator('.el-message-box').first().innerText().catch(() => ''))
  check('落单确认写明「自制工单按建议开工量」', boxText.includes('按建议开工量'), boxText.slice(0, 200))
  await shot('m117-03-release-confirm')
  await page.locator('.el-message-box').getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(500)

  check('无 pageerror / console.error / code!=0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + (e?.message || e))
  await shot('m117-99-error').catch(() => {})
} finally {
  console.log(`\n合计 ${pass} OK / ${fail} FAIL`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
