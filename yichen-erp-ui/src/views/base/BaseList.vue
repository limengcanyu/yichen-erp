<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword"
        placeholder="搜索编码 / 名称..."
        clearable
        style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-button @click="load(1)">搜索</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button type="primary" @click="openCreate">新建</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column
        v-for="col in columns"
        :key="col.prop"
        :prop="col.prop"
        :label="col.label"
        :width="col.width"
        :min-width="col.minWidth"
      >
        <template v-if="col.price" #default="{ row }">
          ¥ {{ $money(row[col.prop] || 0) }}
        </template>
        <template v-else-if="col.formatter" #default="{ row }">
          {{ col.formatter?.(row[col.prop], row) }}
        </template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="90">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" :loading="isBusy('delete:' + row.id)" @click="handleDelete(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="total"
      :page-sizes="sizes"
      :page-size="pageSize"
      :current-page="pageNum"
      @size-change="onSizeChange"
      @current-change="load"
    />

    <el-dialog v-model="formVisible" :title="form.id ? '编辑' : '新建'" width="520px">
      <el-form :model="form" label-width="100px">
        <el-form-item v-for="f in formFields" :key="f.prop" :label="f.label" :required="f.required">
          <el-input-number
            v-if="f.type === 'number'"
            v-model="form[f.prop]"
            :precision="f.precision ?? 2"
            :min="0"
            style="width: 100%"
          />
          <el-select
            v-else-if="f.type === 'select'"
            v-model="form[f.prop]"
            :clearable="f.clearable !== false"
            filterable
            style="width: 100%"
            :placeholder="f.placeholder || '请选择'"
          >
            <el-option v-for="o in f.options || []" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <el-input v-else v-model="form[f.prop]" :disabled="f.prop === 'code' && !!form.id" :placeholder="f.placeholder" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { BaseData } from '@/api/base'
import { isBusy, rowLocked } from '@/utils/actionLock'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { useListQuery } from '@/composables/useListQuery'

interface Column { prop: string; label: string; width?: number; minWidth?: number; price?: boolean; formatter?: (value: any, row: any) => string }
interface FormField {
  prop: string
  label: string
  required?: boolean
  type?: string
  placeholder?: string
  precision?: number
  options?: { label: string; value: any }[]
  /** 下拉是否允许清空，默认 true；「归属业务员」这类字段传 false */
  clearable?: boolean
}

const props = defineProps<{
  api: { list: any; create: any; update: any; remove: any }
  columns: Column[]
  formFields: FormField[]
  emptyForm: Record<string, any>
  /** 导出文件名（不含时间戳），不传则用「列表」 */
  name?: string
}>()

const records = ref<BaseData[]>([])
const total = ref(0)
const loading = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  filters: { keyword: 'string' }
})

/** 保留 keyword 这个名字给模板和导出用，真实值存在 filters 里（与 URL 同步） */
const keyword = computed<string>({
  get: () => String(filters.keyword ?? ''),
  set: value => { filters.keyword = value }
})
const formVisible = ref(false)
const saving = ref(false)
const exporting = ref(false)
const form = ref<Record<string, any>>({})

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await props.api.list({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: keyword.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

/** 导出当前筛选条件下的全量（不是当前页），价格列保留两位小数 */
async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows, truncated } = await collectAll<BaseData>((pageNum, pageSize) =>
      props.api.list({ pageNum, pageSize, keyword: keyword.value || undefined })
    )
    const columns: CsvColumn<BaseData>[] = [
      ...props.columns.map(col => ({
        title: col.label,
        value: (row: BaseData) => (row as Record<string, any>)[col.prop],
        digits: col.price ? 2 : undefined
      })),
      { title: '状态', value: (row: BaseData) => (row.status === 'ENABLED' ? '启用' : '停用') }
    ]
    downloadCsv(stampedName(props.name || '列表'), toCsv(columns, rows))
    ElMessage.success(truncated ? `已导出 ${rows.length} 行（超出单次上限，余下未导出）` : `已导出 ${rows.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
  }
}

function openCreate() {
  form.value = { ...props.emptyForm }
  formVisible.value = true
}

function openEdit(row: BaseData) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  for (const f of props.formFields) {
    if (f.required && !form.value[f.prop]) {
      ElMessage.warning(`${f.label}不能为空`)
      return
    }
  }
  saving.value = true
  try {
    if (form.value.id) {
      await props.api.update(form.value.id, form.value)
    } else {
      await props.api.create(form.value)
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function handleDeleteRaw(row: BaseData) {
  await ElMessageBox.confirm(`确定删除「${row.name}」吗？`, '提示', { type: 'warning' })
  await props.api.remove(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

onMounted(() => {
  load(pageNum.value)
  // 浏览器前进/后退时按 URL 还原
  watchUrl(() => load(pageNum.value))
})

function onSizeChange(size: number) {
  changeSize(size)
  load(1)
}
</script>

<style scoped>
</style>
