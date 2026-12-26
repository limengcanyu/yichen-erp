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
      <el-button v-if="canImport" @click="openImport">Excel 导入</el-button>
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

    <!-- M93 Excel 导入：下载模板 → 选文件 → 看结果，三步在同一个弹窗里 -->
    <el-dialog v-model="importVisible" title="Excel 导入" width="760px">
      <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px">
        第一步下载模板并按表头填写；第二步选择文件。任何一行不合法，整份都不会写入。
      </el-alert>

      <div class="import-row">
        <el-button @click="downloadTemplate" :loading="downloading">下载模板</el-button>
        <span class="import-hint">表头不要改名、不要增删列；数据从第 2 行开始，最多 5000 行</span>
      </div>

      <el-upload
        :key="importKey"
        ref="uploadRef"
        class="import-upload"
        drag
        :auto-upload="false"
        :limit="1"
        accept=".xlsx"
        :on-change="onImportFileChange"
        :on-remove="() => (importFile = null)"
        :file-list="importFileList"
      >
        <div class="el-upload__text">把 .xlsx 拖到这里，或<em>点击选择</em></div>
        <template #tip>
          <div class="el-upload__tip">只支持 .xlsx（不认 .xls / .csv），单文件不超过 10MB</div>
        </template>
      </el-upload>

      <div v-if="importResult" class="import-result">
        <el-alert
          v-if="importResult.failed === 0 && importResult.dryRun"
          type="success"
          :closable="false"
          show-icon
          :title="`校验通过：${importResult.total} 行都可以导入，点「开始导入」写入`"
        />
        <el-alert
          v-else-if="importResult.failed === 0"
          type="success"
          :closable="false"
          show-icon
          :title="`导入成功：写入 ${importResult.created} 行`"
        />
        <el-alert
          v-else
          type="error"
          :closable="false"
          show-icon
          :title="`${importResult.failed} 行有问题，整份未写入（共 ${importResult.totalErrors} 条错误）`"
        >
          <template #default>
            <span v-if="importResult.errorsTruncated">
              只显示前 {{ importResult.errors.length }} 条，请先改这些再重新导入。
            </span>
          </template>
        </el-alert>

        <el-alert
          v-if="importResult.ignoredColumns?.length"
          type="warning"
          :closable="false"
          show-icon
          style="margin-top: 8px"
          :title="`已忽略未识别的列：${importResult.ignoredColumns.join('、')}`"
        />

        <el-table
          v-if="importResult.errors?.length"
          :data="importResult.errors"
          border
          size="small"
          max-height="260"
          style="margin-top: 8px"
        >
          <el-table-column prop="rowNum" label="行号" width="80" />
          <el-table-column label="列" width="150">
            <template #default="{ row }">{{ row.column || '（整行）' }}</template>
          </el-table-column>
          <el-table-column prop="message" label="原因" min-width="320" />
        </el-table>
      </div>

      <template #footer>
        <el-button @click="importVisible = false">关闭</el-button>
        <el-button :loading="importing" :disabled="!importFile" @click="doImport(true)">仅校验</el-button>
        <el-button type="primary" :loading="importing" :disabled="!importFile" @click="doImport(false)">
          开始导入
        </el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { BaseData, ImportResult } from '@/api/base'
import { isBusy, rowLocked } from '@/utils/actionLock'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { useListQuery } from '@/composables/useListQuery'
import { useUserStore } from '@/store/user'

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
  api: {
    list: any
    create: any
    update: any
    remove: any
    /** M93：只有物料 / 客户 / 供应商三个页面提供了导入能力 */
    importTemplate?: () => Promise<any>
    importExcel?: (file: File, dryRun: boolean) => Promise<any>
  }
  columns: Column[]
  formFields: FormField[]
  emptyForm: Record<string, any>
  /** 导出文件名（不含时间戳），不传则用「列表」 */
  name?: string
  /** 导入按钮的权限码；不传则不显示导入按钮（M93） */
  importPerm?: string
}>()

const userStore = useUserStore()
const canImport = computed(() => !!props.importPerm && !!props.api.importExcel
  && userStore.hasPermission(props.importPerm))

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

// ---------------------------------------------------------------- Excel 导入（M93）

const importVisible = ref(false)
const importing = ref(false)
const downloading = ref(false)
const importFile = ref<File | null>(null)
const importFileList = ref<any[]>([])
const importResult = ref<ImportResult | null>(null)
const uploadRef = ref<any>(null)
/** el-upload 每次重开都要重建：它的 <input type=file> 留着上次的文件名，
 *  再选同一个文件时浏览器不派发 change，on-change 不触发（表现为「选了文件但按钮仍灰」） */
const importKey = ref(0)

function openImport() {
  importKey.value += 1
  uploadRef.value?.clearFiles()
  importFile.value = null
  importFileList.value = []
  importResult.value = null
  importVisible.value = true
}

async function downloadTemplate() {
  if (downloading.value || !props.api.importTemplate) return
  downloading.value = true
  try {
    await props.api.importTemplate()
  } finally {
    downloading.value = false
  }
}

/** el-upload 手动模式：只留最后选中的那个文件（limit=1 已经挡了多选，这里兜住替换） */
function onImportFileChange(file: any) {
  importFile.value = file?.raw ?? null
  importFileList.value = file ? [file] : []
  importResult.value = null
}

async function doImport(dryRun: boolean) {
  if (importing.value || !importFile.value || !props.api.importExcel) return
  importing.value = true
  try {
    const result = (await props.api.importExcel(importFile.value, dryRun)) as unknown as ImportResult
    importResult.value = result
    if (result.failed === 0 && !result.dryRun) {
      ElMessage.success(`导入成功：写入 ${result.created} 行`)
      await load(1)
    } else if (result.failed === 0) {
      ElMessage.success(`校验通过：${result.total} 行都可以导入`)
    } else {
      ElMessage.warning(`${result.failed} 行有问题，整份未写入`)
    }
  } catch {
    /* 请求拦截器已统一提示（文件级错误：不是 xlsx / 缺列 / 超行数） */
  } finally {
    importing.value = false
  }
}
</script>

<style scoped>
.import-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.import-hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.import-upload {
  margin-bottom: 4px;
}

.import-result {
  margin-top: 12px;
}
</style>
