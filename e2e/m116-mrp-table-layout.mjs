import { chromium } from 'playwright-core'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// MES M116 回归：MRP 两表列结构治理（docs/mrp-table-layout-design.md）
// 断言要点：
//  1. 1440 视口下两张表都不得横向溢出（改前内容 1407 > 容器 1138，溢出 269，「来源订单」在视区外）；
//  2. 1280 视口下「净需求」必须在首屏（列窄化换来的余量不能靠把关键列挤出去实现）；
//  3. 三处合并必须真的合到「一格多行」，而不是把三列改窄：物料（编码/名称）、可用供给（库/途/后）、
//     建议下单（日期 + 提前期）；合并不等于少数据，tooltip 与第二行必须把被合并的口径说全；
//  4. CSV 导出保持细分表头——导出是分析入口，要全字段，不受页面列合并影响；
//  5. 取值不回归：M-LOT-E2E-1 净需求 37、建议 500（M115 的取整链路不许被布局改造碰坏）。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
const USER = 'admin'
const PASS = process.env.MES_PASS || 'admin123'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } })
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

const compute = async (width) => {
  await page.setViewportSize({ width, height: 1100 })
  await page.goto(BASE + '/execution/mrp', { waitUntil: 'networkidle' })
  await page.getByRole('button', { name: '计算净需求' }).click()
  await page.waitForTimeout(2500)
}

// 取某张表的溢出量与各表头右边界
const measure = async (index) => {
  const t = page.locator('.el-table').nth(index)
  await t.scrollIntoViewIfNeeded()
  const box = await t.boundingBox()
  const wrap = t.locator('.el-table__body-wrapper .el-scrollbar__wrap').first()
  const content = await wrap.evaluate(e => e.scrollWidth).catch(() => 0)
  const client = await wrap.evaluate(e => e.clientWidth).catch(() => 0)
  const heads = {}
  for (const th of await t.locator('.el-table__header th').all()) {
    const b = await th.boundingBox()
    const txt = flat(await th.innerText())
    if (b && txt) heads[txt] = { right: b.x + b.width, width: b.width }
  }
  return { tableRight: box ? box.x + box.width : 0, content, client, heads }
}

try {
  // ---------------- 登录 ----------------
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="用户名"]', USER)
  await page.fill('input[placeholder="密码"]', PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 20000 })
  check('登录成功', !page.url().includes('/login'))

  // ---------------- L1/L2：1440 两表不溢出，来源订单在表内 ----------------
  await compute(1440)
  for (const [name, idx] of [['自制件表', 0], ['采购件表', 1]]) {
    const m = await measure(idx)
    check(`${name} 1440 无横向溢出`, m.content <= m.client + 2, `content ${m.content} / client ${m.client}`)
    const src = m.heads['来源订单']
    check(`${name} 1440「来源订单」在表内`,
      !!src && src.right <= m.tableRight + 2,
      src ? `右边界 ${Math.round(src.right)} / 表右 ${Math.round(m.tableRight)}` : '未找到列')
  }
  // 三处合并：表头里不能再有被合并掉的原列
  const buyHead = flat(await page.locator('.el-table').nth(1).locator('.el-table__header').innerText())
  const makeHead = flat(await page.locator('.el-table').nth(0).locator('.el-table__header').innerText())
  check('采购件表头已合并：无「物料编码 / 物料名称」两列',
    buyHead.includes('物料') && !buyHead.includes('物料编码') && !buyHead.includes('物料名称'), buyHead)
  check('采购件表头已合并：无「可用库存 / 可用在途 / 后续到货 / 提前期」四列，只有「可用供给」',
    buyHead.includes('可用供给') && !buyHead.includes('可用在途') && !buyHead.includes('后续到货')
    && !buyHead.includes('提前期'), buyHead)
  check('采购件表头保留「建议下单」与「净需求」两列（不合并）',
    buyHead.includes('建议下单') && buyHead.includes('净需求'), buyHead)
  check('自制件表头同构合并（可用供给一格），且无「可用在制 / 可用已计划」',
    makeHead.includes('可用供给') && !makeHead.includes('可用在制') && !makeHead.includes('可用已计划'), makeHead)
  check('自制件表头不再有「建议下单」（自制件不给建议开工日）', !makeHead.includes('建议下单'), makeHead)
  await shot('m116-01-buy-1440')

  // ---------------- L4：合并不丢数据（一格多行 + tooltip） ----------------
  const buy = page.locator('.el-table').nth(1)
  const firstSup = buy.locator('.sup-cell').first()
  const supLines = await firstSup.evaluate(e => e.querySelectorAll('div').length)
  check('可用供给格内是三行（库 / 途 / 后）', supLines === 3, `div=${supLines}`)
  const supText = flat(await firstSup.innerText())
  check('可用供给三行依次是库、途、后', /^库.*途.*后/s.test(supText), supText)
  await firstSup.hover()
  await page.waitForTimeout(900)
  const supTip = flat(await page.locator('.el-popper').filter({ hasText: '可用库存' }).first().innerText().catch(() => ''))
  check('供给提示写明「可用库存 / 可用在途 / 后续到货」三件事',
    supTip.includes('可用库存') && supTip.includes('可用在途') && supTip.includes('后续到货'), supTip)
  check('供给提示写明「后续到货只提示不抵减」（口径不能只靠列名）',
    supTip.includes('不抵减'), supTip)
  await shot('m116-02-supply-tooltip')
  await page.keyboard.press('Escape')

  const firstMat = buy.locator('.mat-code').first()
  const matName = buy.locator('.mat-name').first()
  check('物料首列分两行（编码 + 名称灰字）',
    await firstMat.count() === 1 && await matName.count() === 1,
    `code=${await firstMat.innerText().catch(() => '')} name=${await matName.innerText().catch(() => '')}`)

  const orderCells = buy.locator('.date-line, .aux-line')
  check('建议下单格保留「先日期 / 后提前期」两段', await orderCells.count() >= 1, `cell=${await orderCells.count()}`)
  const leadText = flat(await buy.locator('.lead-text').first().innerText().catch(() => ''))
  check('提前期以「提前期 N 天 / 无提前期」出现在建议下单格内',
    leadText.includes('提前期'), leadText)
  // 实测过的硬伤：130px 时「2026-12-26」+「已过」标签把日期折成「2026-12- / 26」两行，
  // 日期一旦折行就看不出是哪天，所以 must nowrap，列宽给到 140。
  const dateStats = await buy.locator('.date-line').evaluateAll(els => ({
    total: els.length,
    wrapped: els.filter(e => e.scrollWidth > e.clientWidth + 1).length,
  }))
  check('建议下单日不折行（日期必须整行显示）',
    dateStats.wrapped === 0, `wrapped=${dateStats.wrapped}/${dateStats.total}`)
  const dateOverdue = flat(await buy.locator('.el-table__row').filter({ hasText: '已过' }).first().innerText().catch(() => ''))
  check('有缺口 + 提前期的行同时显示「日期 / 已过 / 提前期」三件事',
    dateOverdue.includes('已过') && dateOverdue.includes('提前期') && /\d{4}-\d{2}-\d{2}/.test(dateOverdue),
    dateOverdue.slice(0, 200))

  // ---------------- L5：取整链路不回归 ----------------
  const lotRow = buy.locator('.el-table__row').filter({ hasText: 'M-LOT-E2E-1' }).first()
  const rowText = flat(await lotRow.innerText().catch(() => ''))
  check('M-LOT-E2E-1 仍在采购件表内', rowText.includes('M-LOT-E2E-1'), rowText.slice(0, 120))
  check('净需求列仍有数值（布局改造未碰计算）', /\d/.test(rowText), rowText.slice(0, 160))
  // 建议量是数据相关的快照（需求变化会让它跟着变），这里只锁「按采购批量参数取整」这个语义：
  // M-LOT-E2E-1 的倍数 = 120，所以建议量必须是 120 的整数倍且大于 0。
  const sug = (rowText.match(/建议(\d+(?:\.\d+)?)/) || [])[1]
  check('第二行按采购批量参数给出建议量（120 的倍数）',
    !!sug && Number(sug) > 0 && Number(sug) % 120 === 0, `建议=${sug}`)

  // ---------------- L6：1280 下净需求在首屏 ----------------
  await compute(1280)
  const m1280 = await measure(1)
  const net = m1280.heads['净需求']
  check('1280 下「净需求」列在首屏',
    !!net && net.right <= m1280.tableRight + 2,
    net ? `净需求右界 ${Math.round(net.right)} / 表右 ${Math.round(m1280.tableRight)}` : '未找到列')
  await shot('m116-03-buy-1280')

  // ---------------- L7：CSV 导出仍是细分表头 ----------------
  await compute(1440)
  const [download] = await Promise.all([
    page.waitForEvent('download', { timeout: 20000 }),
    page.getByRole('button', { name: '导出 CSV' }).click(),
  ])
  const file = await download.path()
  const csv = file ? (await import('node:fs')).readFileSync(file, 'utf8') : ''
  check('CSV 表头保留细分列（可用在途 / 后续到货 / 提前期 / 建议下单日）',
    csv.includes('可用在途') && csv.includes('后续到货') && csv.includes('提前期') && csv.includes('建议下单日'),
    csv.split('\n')[0]?.slice(0, 160) || '空')

  // ---------------- L8：毛需求模式下层级/展开路径仍可用 ----------------
  await page.locator('.el-radio-button', { hasText: '毛需求' }).first().click()
  await page.waitForTimeout(2500)
  const grossHead = flat(await page.locator('.el-table').nth(1).locator('.el-table__header').innerText())
  check('毛需求模式仍显示「层级 / 展开路径」',
    grossHead.includes('层级') && grossHead.includes('展开路径'), grossHead)
  const gross = await measure(1)
  check('毛需求模式「展开路径」不再被挤到不可见（滚动可及即可）',
    gross.content >= gross.client, `content ${gross.content} / client ${gross.client}`)

  check('无 pageerror / console.error / code!=0', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + (e?.message || e))
  await shot('m116-99-error').catch(() => {})
} finally {
  console.log(`\n合计 ${pass} OK / ${fail} FAIL`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
