import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'

/**
 * 文件下载专用 axios 实例（M92）。
 *
 * 为什么不复用 `@/api/request`：它的响应拦截器无条件读 `body.code`，
 * 而这里 `responseType: 'blob'` 拿到的是 Blob，`body.code` 恒为 undefined，
 * 结果每次下载都会被判成「请求失败」并 reject。
 */
const http = axios.create({
  baseURL: '/api',
  timeout: 120000,
  responseType: 'blob'
})

http.interceptors.request.use((config) => {
  const token = localStorage.getItem('token')
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

/** 后端出错时返回的是 JSON（被包成 Blob），必须读出来才知道是哪条业务提示 */
async function errorMessage(err: any): Promise<string> {
  const data = err?.response?.data
  if (data instanceof Blob) {
    try {
      const parsed = JSON.parse(await data.text())
      return parsed.message || '导出失败'
    } catch {
      return '导出失败'
    }
  }
  return data?.message || err?.message || '网络错误'
}

/** 从 Content-Disposition 取文件名：优先 RFC 5987 的 filename*，退回 ASCII 的 filename */
export function filenameOf(header?: string, fallback = 'export.xlsx'): string {
  if (!header) return fallback
  const star = /filename\*=(?:UTF-8'')?([^;]+)/i.exec(header)
  if (star?.[1]) {
    try {
      return decodeURIComponent(star[1].replace(/^"|"$/g, ''))
    } catch {
      /* 解码失败就走下面的普通 filename */
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(header)
  return plain?.[1] ? decodeURIComponent(plain[1]) : fallback
}

function save(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.style.display = 'none'
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  // 立刻 revoke 在部分浏览器会让下载中断，延后一点
  setTimeout(() => URL.revokeObjectURL(url), 2000)
}

/**
 * 下载一个 Excel 文件并触发浏览器保存。
 *
 * @param url    后端导出端点，相对 `/api` 的路径，如 `/v1/finance/reports/balance-sheet/export`
 * @param params 查询参数（与页面查询完全相同，空值会被 axios 自动丢弃）
 * @param fallbackName 后端没给 Content-Disposition 时的文件名
 */
export async function downloadExcel(
  url: string,
  params: Record<string, unknown> = {},
  fallbackName = 'export.xlsx'
): Promise<boolean> {
  try {
    const res = await http.get(url, { params })
    const filename = filenameOf(res.headers['content-disposition'], fallbackName)
    const blob = res.data instanceof Blob ? res.data : new Blob([res.data])
    save(blob, filename)
    ElMessage.success(`已导出 ${filename}`)
    return true
  } catch (err: any) {
    const message = await errorMessage(err)
    ElMessage.error(message)
    if (err?.response?.status === 401) {
      localStorage.removeItem('token')
      router.push('/login')
    }
    return false
  }
}
