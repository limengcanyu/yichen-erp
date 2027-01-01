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
      <el-button v-if="canBatch" :disabled="!selectedRows.length" @click="openBatch">
        批量变更{{ selectedRows.length ? `（已选 ${selectedRows.length}）` : '' }}
      </el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button v-if="canImport" @click="openImport">Excel 导入</el-button>
      <el-button type="primary" @click="openCreate">新建</el-button>
    </div>

    <el-table
      ref="tableRef"
      :data="records"
      v-loading="loading"
      border
      :row-key="canBatch ? 'id' : undefined"
      @selection-change="onSelectionChange"
    >
      <el-table-column v-if="canBatch" type="selection" width="44" :reserve-selection="false" />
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
      <el-table-column prop="status" :label="extraActions?.length ? '状态/准入' : '状态'" :width="extraActions?.length ? 150 : 90">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
          <!-- M138/M139 准入冻结：只标红，不改「启用/停用」那一格的状态语义（两者正交）。
               文案按页面传（供应商=暂停采购 / 客户=暂停发货），共用组件不写死业务词（坑 61） -->
          <el-tooltip
            v-if="row.blocked"
            :content="`${blockText}：${row.blockReason || '未填写'}${row.blockedAt ? '（' + String(row.blockedAt).slice(0, 10) + '）' : ''}`"
            placement="top"
          >
            <el-tag type="danger" effect="plain" style="margin-left: 6px">{{ blockText }}</el-tag>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column label="操作" :width="actionWidth" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button
            v-for="a in visibleActions(row)"
            :key="a.key"
            link
            :type="a.type || 'primary'"
            :loading="isBusy(a.key + ':' + row.id)"
            @click="runExtra(a, row)"
          >{{ a.label }}</el-button>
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

    <!-- M94 批量变更：选中多行 → 选字段 → 填值 → 一次提交（只改一个字段） -->
    <el-dialog v-model="batchVisible" title="批量变更" width="520px">
      <el-alert type="warning" :closable="false" show-icon style="margin-bottom: 12px">
        将把「{{ selectedRows.length }}」条{{ props.name || '记录' }}的同一个字段改成同一个值，值没变的行不会写库。
      </el-alert>

      <el-form label-width="100px">
        <el-form-item label="变更字段" required>
          <el-select v-model="batchForm.field" style="width: 100%" @change="onBatchFieldChange">
            <el-option
              v-for="f in props.batchFields || []"
              :key="f.value"
              :label="f.label"
              :value="f.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="currentBatchField?.label || '新值'" required>
          <el-select
            v-if="currentBatchField?.type === 'select'"
            v-model="batchForm.value"
            filterable
            style="width: 100%"
            :placeholder="currentBatchField?.placeholder || '请选择'"
          >
            <el-option
              v-for="o in currentBatchField?.options || []"
              :key="o.value"
              :label="o.label"
              :value="o.value"
            />
          </el-select>
          <el-input
            v-else
            v-model="batchForm.value"
            style="width: 100%"
            :placeholder="currentBatchField?.placeholder || '请输入新值'"
          />
        </el-form-item>
        <el-form-item v-if="currentBatchField?.hint" label="生效范围">
          <span class="batch-hint">{{ currentBatchField.hint }}</span>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="batchVisible = false">取消</el-button>
        <el-button type="primary" :loading="batching" @click="submitBatch">确定变更</el-button>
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

/** 批量变更支持的字段（M94）：不传就没有多选列与「批量变更」按钮 */
interface BatchField {
  value: string
  label: string
  /** select = 下拉（值恒为字符串）；不传 = 文本框 */
  type?: string
  options?: { label: string; value: string }[]
  placeholder?: string
  /** 生效范围提示（如「只影响新单默认带出」） */
  hint?: string
}

/**
 * 操作列上的额外动作（M138）：默认只有「编辑 / 删除」，传了就追加在两者之间。
 *
 * <p>`visible` 按行决定是否出现（如「暂停采购」只在未暂停时显示），
 * `confirm` 传了就先弹一句确认——写主数据状态的动作不要一点就生效。
 */
interface ExtraAction {
  key: string
  label: string
  type?: string
  /** 权限码；不传 = 谁都能点（只读类动作） */
  perm?: string
  visible?: (row: any) => boolean
  confirm?: (row: any) => string
  handler: (row: any) => Promise<any>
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
    /** M94：只有客户页提供了批量变更 */
    batchUpdate?: (ids: string[], field: string, value: string) => Promise<any>
  }
  columns: Column[]
  formFields: FormField[]
  emptyForm: Record<string, any>
  /** 导出文件名（不含时间戳），不传则用「列表」 */
  name?: string
  /** 导入按钮的权限码；不传则不显示导入按钮（M93） */
  importPerm?: string
  /** 批量变更支持的字段；不传则不显示多选列与按钮（M94） */
  batchFields?: BatchField[]
  /** 批量变更的权限码（M94） */
  batchPerm?: string
  /** 操作列额外动作；不传就只有「编辑 / 删除」（M138） */
  extraActions?: ExtraAction[]
  /** 准入冻结标签文案（M139）：供应商「暂停采购」/ 客户「暂停发货」 */
  blockLabel?: string
}>()

/** 准入冻结标签文案：供应商「暂停采购」/ 客户「暂停发货」，共用组件不写死业务词 */
const blockText = computed(() => props.blockLabel || '暂停采购')

const userStore = useUserStore()
const canImport = computed(() => !!props.importPerm && !!props.api.importExcel
  && userStore.hasPermission(props.importPerm))
const canBatch = computed(() => !!props.batchPerm && !!props.api.batchUpdate
  && (props.batchFields?.length ?? 0) > 0
  && userStore.hasPermission(props.batchPerm))

/**
 * 操作列宽度：默认 140（编辑 + 删除两个按钮）；每多一个动作加 72px（坑 59：定宽列要算总和）。
 * 按「当前页最多一行同时出现几个动作」算，而不是按传入总数——互为反动作的两两成对
 * （暂停/恢复、停用/启用）同时只会出现一个，按总数算会白占两格。
 */
const actionWidth = computed(() => {
  const list = props.extraActions || []
  if (!list.length) return 140
  let max = 0
  for (const r of records.value) max = Math.max(max, visibleActions(r).length)
  return 140 + Math.max(max, 1) * 72
})

/** 有权限且该行可见的动作；「编辑」左边的按钮顺序按传入顺序 */
function visibleActions(row: any): ExtraAction[] {
  return (props.extraActions || []).filter(a =>
    (!a.perm || userStore.hasPermission(a.perm)) && (!a.visible || a.visible(row)))
}

async function runExtra(action: ExtraAction, row: any) {
  if (action.confirm) {
    try {
      await ElMessageBox.confirm(action.confirm(row), '提示', { type: 'warning' })
    } catch {
      return
    }
  }
  await rowLocked<any>(action.key, async (r: any) => {
    await action.handler(r)
    ElMessage.success('操作成功')
    await load(pageNum.value)
  })(row)
}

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

// ---------------------------------------------------------------- 批量变更（M94）

const tableRef = ref<any>(null)
const selectedRows = ref<BaseData[]>([])
const batchVisible = ref(false)
const batching = ref(false)
const batchForm = ref<{ field: string; value: string }>({ field: '', value: '' })

const currentBatchField = computed(() =>
  (props.batchFields || []).find(f => f.value === batchForm.value.field))

function onSelectionChange(rows: BaseData[]) {
  selectedRows.value = rows
}

function openBatch() {
  batchForm.value = { field: '', value: '' }
  batchVisible.value = true
}

/** 换字段要把上一个字段的值清掉：账期填的「45」不能带到业务员选择框里 */
function onBatchFieldChange() {
  batchForm.value.value = ''
}

async function submitBatch() {
  if (batching.value || !props.api.batchUpdate) return
  const field = currentBatchField.value
  if (!field) {
    ElMessage.warning('请选择要变更的字段')
    return
  }
  if (!String(batchForm.value.value ?? '').trim()) {
    ElMessage.warning(`请填新的「${field.label}」`)
    return
  }
  // id 必须是字符串：雪花 19 位，`Number(r.id)` 会丢精度 → 后端报「客户不存在」（M94 浏览器回归抓到）
  const ids = selectedRows.value.map(r => String(r.id))
  // 20 条以上先确认：批量写主数据误操作影响面太大
  if (ids.length >= 20) {
    try {
      await ElMessageBox.confirm(`确定把 ${ids.length} 条记录的「${field.label}」改成同一个值吗？`, '批量变更', {
        type: 'warning'
      })
    } catch {
      return
    }
  }
  batching.value = true
  try {
    const result = await props.api.batchUpdate(ids, field.value, String(batchForm.value.value).trim())
    const r = result as { requested: number; updated: number; unchanged: number }
    ElMessage.success(`已更新 ${r.updated} 个，${r.unchanged} 个值未变`)
    batchVisible.value = false
    tableRef.value?.clearSelection()
    selectedRows.value = []
    await load(pageNum.value)
  } catch {
    /* 请求拦截器已统一提示（含 10001 校验、10004 客户不存在） */
  } finally {
    batching.value = false
  }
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

.batch-hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.5;
}
</style>
