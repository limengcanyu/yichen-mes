#!/usr/bin/env node
/**
 * 雪花 id 精度门禁（M68）。
 *
 * <p>后端 `JacksonConfig` 把 Long/long 全局配成 `ToStringSerializer`，**所有 id 一律以字符串下发**。
 * 前端一旦把 id 当数字处理就会丢精度（19 位超 JS 安全整数 2^53），且多半是**静默失败**：
 * 拉详情拿到 0 → 后端回 10004 → 被 `catch {}` 吞掉，或者 `row.id === 1` 恒 false 让内置角色删不掉。
 *
 * <p>本脚本只拦「确定是 id」的写法，误报会让门禁被绕过，所以不做「所有 Number 都不许用」：
 * `Number(row.quantity)` / `Number(price)` / `Number(data.total)` 都是合法用法。
 *
 * <p>相比 ERP 同款门禁（M95）本脚本多两条（ERP 的 AGENTS 196 教训）：
 * R5 替换后残留的退化联合类型；R6 `src/api` 里仍把 id 声明成 number。
 *
 * 用法：`node scripts/check-id-precision.mjs`（由 `prebuild` 在 `npm run build` 前自动执行）。
 * 退出码：有命中 = 1，干净 = 0。
 */
import fs from 'node:fs'
import path from 'node:path'

const ROOT = path.resolve(process.cwd(), 'src')
const SKIP_EXT = new Set(['.md', '.json', '.css', '.scss', '.png', '.jpg', '.svg'])
const SKIP_DIR = new Set(['node_modules', 'dist', '.git'])

/**
 * 判断一个表达式是否「id 形」：`row.id`、`r.id`、`selectedId`、`row.materialId`、`materialIds`。
 * 刻意排除 `row.paid`（以 "aid" 结尾但不是 id）、`row.qty`、`row.quantity`——后两类转数字是对的。
 */
function isIdLike(expr) {
  const s = expr.trim()
  if (!s) return false
  if (/(?:^|\.)i?[dD]s?$/.test(s) && /(?:^|\.)[A-Za-z_$]i?[dD]s?$/.test(s)) return true
  if (/(?:^|\.)[a-z][A-Za-z_$]*Ids?$/.test(s)) return true
  if (/^(?:[A-Za-z_$][\w$]*\.)*id$/.test(s)) return true
  return false
}

/** 声明形态的 id 名：`id`、`orderId`、`materialIds`（用于 R6 的 `xxx: number` 判定） */
const isIdName = name => /^(?:id|ids|[a-z][A-Za-z0-9_$]*Ids?)$/.test(name) && !/^(?:paid|valid|grid)$/.test(name)

const RULES = [
  {
    id: 'R1',
    why: 'Number(<…id>) 会把 19 位雪花截成 double',
    hit(line) {
      for (const m of line.matchAll(/Number\(\s*([^()]*?)\s*\)/g)) {
        if (isIdLike(m[1])) return m[0]
      }
      return null
    }
  },
  {
    id: 'R2',
    why: 'parseInt/parseFloat(<…id>) 同样丢精度（且 parseInt 还会截断）',
    hit(line) {
      for (const m of line.matchAll(/parse(?:Int|Float)\(\s*([^()]*?)\s*[,)]/g)) {
        if (isIdLike(m[1])) return m[0]
      }
      return null
    }
  },
  {
    id: 'R3',
    why: 'id 与数字字面量严格比较恒为 false（后端下发的是字符串）',
    hit(line) {
      for (const m of line.matchAll(/([\w$.]+)\s*(===|!==)\s*(-?\d+(?:\.\d+)?)\b/g)) {
        if (isIdLike(m[1])) return m[0]
      }
      for (const m of line.matchAll(/(?:^|[=(,:]\s*)(-?\d+(?:\.\d+)?)\s*(===|!==)\s*([\w$.]+)/g)) {
        if (isIdLike(m[3])) return m[0].trim()
      }
      return null
    }
  },
  {
    id: 'R4',
    why: '一元加号 +<…id> 隐式转数字',
    hit(line) {
      for (const m of line.matchAll(/(?:^|[=(,:]\s*)\+\s*([\w$.]+)/g)) {
        if (isIdLike(m[1])) return m[0].trim()
      }
      return null
    }
  },
  {
    id: 'R5',
    why: '退化联合类型（批量替换的残留），应写成单个 string',
    hit(line) {
      if (/:\s*string\s*\|\s*string\b/.test(line)) return line.trim()
      if (/:\s*string\s*\|\s*number\s*\|\s*string\b/.test(line)) return line.trim()
      return null
    }
  }
]

/** R6 只扫 src/api：id 入参/字段必须声明成 string（雪花 id 是字符串） */
function checkApiDecl(file, line) {
  if (!/[\\/]api[\\/]/.test(file)) return null
  // (id: number) / (id: number | string) / id?: number / materialIds?: number[]
  const re = /(?:^|[\s({,<])([A-Za-z_$][\w$]*)(\??)\s*:\s*(number(\[\])?(?:\s*\|\s*(?:number|string)(\[\])?)*)/g
  for (const m of line.matchAll(re)) {
    const name = m[1]
    if (!isIdName(name)) continue
    const type = m[3].replace(/\s+/g, '')
    // 纯 number 或含 number 的联合/数组（id 不该出现 number）
    if (type === 'number' || type === 'number[]' || type.startsWith('number|') || type.startsWith('number[]|')) {
      return `${name}: ${type}`
    }
    if (/\bnumber\b/.test(type)) return `${name}: ${type}`
  }
  return null
}

/** 注释行跳过：源码注释里会引用 `Number(row.id)` 当反例 */
const isComment = line => /^\s*(\/\/|\*|\/\*)/.test(line)

function walk(dir, out) {
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    if (ent.isDirectory()) {
      if (!SKIP_DIR.has(ent.name)) walk(path.join(dir, ent.name), out)
    } else if (!SKIP_EXT.has(path.extname(ent.name))) {
      out.push(path.join(dir, ent.name))
    }
  }
  return out
}

const files = fs.existsSync(ROOT) ? walk(ROOT, []) : []
const violations = []

for (const file of files) {
  const rel = path.relative(process.cwd(), file)
  const lines = fs.readFileSync(file, 'utf8').split('\n')
  lines.forEach((line, i) => {
    if (isComment(line)) return
    for (const rule of RULES) {
      const snippet = rule.hit(line)
      if (snippet) {
        violations.push({ rel, line: i + 1, rule: rule.id, why: rule.why, snippet: snippet.slice(0, 90) })
        return
      }
    }
    const apiHit = checkApiDecl(file, line)
    if (apiHit) {
      violations.push({
        rel, line: i + 1, rule: 'R6',
        why: 'api 层把 id 声明成 number，与后端「id 一律字符串」的契约不符',
        snippet: apiHit.slice(0, 90)
      })
    }
  })
}

if (violations.length === 0) {
  console.log(`雪花 id 精度检查通过（扫描 ${files.length} 个文件，0 处）`)
  process.exit(0)
}

console.error('雪花 id 精度检查失败：以下写法会把 19 位 id 当数字处理（后端下发的是字符串）：\n')
for (const v of violations) {
  console.error(`  ${v.rel}:${v.line}  [${v.rule}] ${v.snippet}`)
  console.error(`      ${v.why}`)
}
console.error(`\n共 ${violations.length} 处。正解：直接用 id，或 String(x.id)；不要把 id 转数字。`)
process.exit(1)
