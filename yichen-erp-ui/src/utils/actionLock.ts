import { ref } from 'vue'

/**
 * 行操作去重锁。
 *
 * 表单弹窗里的「保存」按钮带 :loading，Element Plus 会自动禁用；
 * 但表格里的提交/审核/删除是 link 按钮，连点时 confirm 弹窗关闭后
 * 两个请求可能都发出去。这里按「动作 + 行 ID」加锁，锁覆盖整个异步过程
 * （包括 confirm 与成功后的列表刷新），并给模板提供 isBusy(key) 做视觉反馈。
 */
const locks = ref<Record<string, boolean>>({})

export function isBusy(key: string): boolean {
  return locks.value[key] === true
}

/** 直接按 key 执行一段只能单飞的异步逻辑。 */
export async function runLocked<T>(key: string, task: () => Promise<T>): Promise<T | undefined> {
  if (isBusy(key)) return undefined
  locks.value[key] = true
  try {
    return await task()
  } finally {
    locks.value[key] = false
  }
}

/**
 * 包装以「行对象」为首参的异步处理函数，返回带锁的新函数。
 * 其余参数（如 doAction 的 API 函数、成功文案）原样透传。
 */
export function rowLocked<T extends { id?: number | string }>(
  action: string,
  fn: (row: T, ...rest: any[]) => Promise<any>
) {
  return (row: T, ...rest: any[]): Promise<any> => {
    const key = `${action}:${row?.id}`
    if (isBusy(key)) return Promise.resolve(undefined)
    locks.value[key] = true
    try {
      return Promise.resolve(fn(row, ...rest)).finally(() => {
        locks.value[key] = false
      })
    } catch (err) {
      locks.value[key] = false
      return Promise.reject(err)
    }
  }
}
