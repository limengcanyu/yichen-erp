#!/usr/bin/env node
/**
 * 雪花 id 精度门禁（M95）。
 *
 * <p>后端 `JacksonConfig` 把 Long/long 全局配成 `ToStringSerializer`，所有 id 都以**字符串**下发；
 * 前端一旦把 id 当数字处理就会丢精度（19 位超 JS 安全整数 2^53），且多半是**静默失败**：
 * M94 批量变更报「客户不存在」、M95 成本重估详情永远 10004 却被 `catch` 吞掉、
 * 内置角色 `row.id === 1` 恒 false 导致删除按钮不禁用。
 *
 * <p>本脚本只拦「确定是 id」的 4 类写法，误报会让门禁被绕过，所以不做「所有 Number 都不许用」：
 * `Number(row.quantity)` / `Number(price)` / `Number(data.total)` 都是合法用法。
 *
 * 用法：`node scripts/check-id-precision.mjs`（由 `prebuild` 自动在 `npm run build` 前执行）。
 * 退出码：有命中 = 1，干净 = 0。
 */
import fs from 'node:fs'
import path from 'node:path'

const ROOT = path.resolve(process.cwd(), 'src')
const SKIP_EXT = new Set(['.md', '.json', '.css', '.scss', '.png', '.jpg', '.svg'])
const SKIP_DIR = new Set(['node_modules', 'dist', '.git'])

/**
 * 判断一个表达式是否「id 形」：`row.id`、`r.id`、`selectedId`、`row.materialId`、`materialIds`。
 *
 * <p>刻意排除 `row.paid`（以 "aid" 结尾但不是 id）、`row.qty`、`row.quantity`：
 * 后两类是金额/数量，转数字是正确的。
 */
function isIdLike(expr) {
  const s = expr.trim()
  if (!s) return false
  if (/(?:^|\.)i?[dD]s?$/.test(s) && /(?:^|\.)[A-Za-z_$]i?[dD]s?$/.test(s)) return true
  // 任何以大写 Id / Ids 结尾的驼峰名：materialId / salesmanIds / orderId
  if (/(?:^|\.)[a-z][A-Za-z_$]*Ids?$/.test(s)) return true
  // 纯 id / Id / ids（无前缀的点号访问）：`Number(id)`
  if (/^(?:[A-Za-z_$][\w$]*\.)*id$/.test(s)) return true
  return false
}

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
  }
]

/** 注释行跳过：AGENTS.md 与源码注释里会引用 `Number(row.id)` 当反例 */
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
        break // 一行只报第一条，避免同一处刷屏
      }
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
