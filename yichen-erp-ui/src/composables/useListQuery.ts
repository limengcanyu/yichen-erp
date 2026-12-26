import { reactive, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQuery } from 'vue-router'

/**
 * 列表页的「筛选 + 分页」状态 ↔ URL query 双向绑定。
 *
 * 解决三件事：
 * 1. 刷新页面后筛选条件与页码不丢（URL 就是唯一真相）；
 * 2. 浏览器后退/前进能还原上一组筛选；
 * 3. 每页条数可选（10/20/50/100），并和筛选一起进 URL。
 *
 * 约定：
 * - 默认值不写进 URL（page=1、size=默认值省略），避免地址栏噪声；
 * - 每次筛选/翻页变化 push 一条历史（与 URL 一致时不写），这样浏览器「后退」能退回上一组筛选；
 * - 从 URL 回填时不再写回，否则会形成 push 循环。
 */

export type FilterKind = 'string' | 'number' | 'boolean'

export interface ListQuerySpec {
  /** 需要同步的筛选项及类型；数字型按数字回填，空字符串视为未筛选 */
  filters?: Record<string, FilterKind>
  /** 默认每页条数，默认 20 */
  defaultSize?: number
  /** 可选每页条数，默认 [10, 20, 50, 100] */
  sizes?: number[]
}

type FilterValue = string | number | boolean | undefined

function parseValue(raw: unknown, kind: FilterKind): FilterValue {
  if (raw === undefined || raw === null || raw === '') return kind === 'number' ? undefined : ''
  const text = Array.isArray(raw) ? String(raw[0]) : String(raw)
  if (kind === 'number') {
    // 雪花 ID 超过 2^53-1 时 Number 会静默丢精度（…8577 → …8600），这种值必须原样保留字符串
    if (/^-?\d{16,}$/.test(text)) return text
    const n = Number(text)
    return Number.isFinite(n) ? n : undefined
  }
  if (kind === 'boolean') return text === 'true'
  return text
}

function normalize(query: LocationQuery): Record<string, string> {
  const out: Record<string, string> = {}
  for (const [key, value] of Object.entries(query)) {
    if (typeof value === 'string' && value !== '') out[key] = value
  }
  return out
}

/** 键排序后再比较，避免对象属性顺序不同导致误判 */
function fingerprint(obj: Record<string, string>): string {
  return Object.keys(obj).sort().map(k => `${k}=${obj[k]}`).join('&')
}

function positive(raw: unknown): number | undefined {
  const n = Number(Array.isArray(raw) ? raw[0] : raw)
  return Number.isInteger(n) && n > 0 ? n : undefined
}

export function useListQuery(spec: ListQuerySpec = {}) {
  const route = useRoute()
  const router = useRouter()
  const defaultSize = spec.defaultSize ?? 20
  const sizes = spec.sizes ?? [10, 20, 50, 100]
  const kindOf = spec.filters ?? {}
  // 这个同步器只属于当前这个列表页：切走以后不能再碰别人地址栏里的参数
  // （M103 踩到：订单页「申请放行」跳到放行页带 orderId，被订单页的 watch 一次 push 清空）
  const ownerPath = route.path

  const pageNum = ref(1)
  const pageSize = ref(defaultSize)
  const filters = reactive<Record<string, FilterValue>>({})

  function applyFromQuery(query: LocationQuery) {
    for (const [key, kind] of Object.entries(kindOf)) {
      filters[key] = parseValue(query[key], kind)
    }
    const size = positive(query.size)
    pageSize.value = size && sizes.includes(size) ? size : defaultSize
    pageNum.value = positive(query.page) ?? 1
  }

  function currentQuery(): Record<string, string> {
    const out: Record<string, string> = {}
    for (const key of Object.keys(kindOf)) {
      const value = filters[key]
      // 注意：false 是有效筛选值（如「只看失败」），只有 undefined / 空串才省略
      if (value === undefined || value === '') continue
      out[key] = String(value)
    }
    if (pageNum.value > 1) out.page = String(pageNum.value)
    if (pageSize.value !== defaultSize) out.size = String(pageSize.value)
    return out
  }

  applyFromQuery(route.query)

  /** 把当前状态写回 URL；与 URL 一致时什么都不做（避免每次 load 都产生一条重复历史） */
  function syncQuery() {
    if (route.path !== ownerPath) return
    const target = currentQuery()
    if (fingerprint(target) === fingerprint(normalize(route.query))) return
    router.push({ path: ownerPath, query: target })
  }

  /** 浏览器前进/后退：URL 变了且与当前状态不一致时回填并通知调用方重新加载 */
  function watchUrl(onRestored: () => void) {
    watch(
      () => route.query,
      query => {
        // 已经离开本页（或正跳到别的路由）时不要再回填/推送，否则会覆盖目标页的 query
        if (route.path !== ownerPath) return
        if (fingerprint(normalize(query)) === fingerprint(currentQuery())) return
        applyFromQuery(query)
        onRestored()
      }
    )
  }

  /** 换每页条数：回到第 1 页 */
  function changeSize(size: number) {
    pageSize.value = size
    pageNum.value = 1
  }

  return { pageNum, pageSize, filters, sizes, defaultSize, syncQuery, watchUrl, changeSize }
}
