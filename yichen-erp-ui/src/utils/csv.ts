/**
 * CSV 导出：Excel 友好（UTF-8 BOM + CRLF），数字保留业务精度但不加千分位。
 *
 * 约定：
 * 1. 表格里展示的千分位只服务于肉眼，导出必须是裸数字，否则 Excel 里无法求和；
 * 2. 逗号、引号、换行一律按 RFC 4180 转义，避免一行里夹了备注就整表错列；
 * 3. 分页拉取由 collectAll 负责，导出的是"当前筛选条件下的全量"，不是当前页。
 */

export interface CsvColumn<T> {
  title: string
  /** 取值函数；返回 null/undefined 导出为空字符串 */
  value: (row: T) => unknown
  /** 数字保留小数位（不传则原样输出） */
  digits?: number
}

const BOM = '\uFEFF'

function escapeCell(input: unknown, digits?: number): string {
  if (input === null || input === undefined) return ''
  let text: string
  if (typeof input === 'number' || (typeof input === 'string' && /^-?\d+(\.\d+)?$/.test(input))) {
    const n = Number(input)
    text = Number.isFinite(n) ? (digits === undefined ? String(n) : n.toFixed(digits)) : String(input)
  } else if (typeof input === 'boolean') {
    text = input ? '是' : '否'
  } else {
    text = String(input)
  }
  // 时间统一成 Excel 可识别的 "YYYY-MM-DD HH:mm:ss"
  text = text.replace(/^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})(\.\d+)?$/, '$1 $2')
  return /[",\r\n]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text
}

export function toCsv<T>(columns: CsvColumn<T>[], rows: T[]): string {
  const header = columns.map(c => escapeCell(c.title)).join(',')
  const body = rows.map(row => columns.map(c => escapeCell(c.value(row), c.digits)).join(','))
  return BOM + [header, ...body].join('\r\n') + '\r\n'
}

export function downloadCsv(filename: string, csv: string): void {
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename.endsWith('.csv') ? filename : `${filename}.csv`
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  URL.revokeObjectURL(url)
}

export interface CollectOptions {
  /** 每页条数，默认 200（与后端开放接口分页上限一致，业务接口一般允许） */
  pageSize?: number
  /** 最多翻多少页，兜底防止误拉百万行，默认 50 页（1 万行） */
  maxPages?: number
}

export interface CollectResult<T> {
  rows: T[]
  truncated: boolean
  total: number
}

/**
 * 按分页把全量数据拉下来。任一页失败直接抛出，由调用方提示，避免导出半截文件。
 */
export async function collectAll<T>(
  fetchPage: (pageNum: number, pageSize: number) => Promise<{ records: T[]; total: number | string }>,
  options: CollectOptions = {}
): Promise<CollectResult<T>> {
  const pageSize = options.pageSize ?? 200
  const maxPages = options.maxPages ?? 50
  const rows: T[] = []
  let total = 0
  for (let page = 1; page <= maxPages; page++) {
    const data = await fetchPage(page, pageSize)
    const records = data?.records ?? []
    total = Number(data?.total ?? 0)
    rows.push(...records)
    if (records.length < pageSize || rows.length >= total) {
      return { rows, truncated: false, total }
    }
  }
  return { rows, truncated: rows.length < total, total }
}

/** 文件名带时间戳，避免同一目录下多次导出互相覆盖 */
export function stampedName(base: string): string {
  const d = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  return `${base}-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}${p(d.getHours())}${p(d.getMinutes())}.csv`
}
