<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keywordFilter"
        placeholder="批次号 / 供应商批号 / 来源单号"
        clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="materialId" placeholder="全部物料" clearable filterable style="width: 220px; margin-right: 12px" @change="load(1)">
        <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
      </el-select>
      <el-select v-model="expiryFilter" placeholder="全部效期" clearable style="width: 150px; margin-right: 12px" @change="load(1)">
        <el-option label="已过期" value="EXPIRED" />
        <el-option label="30 天内到期" value="NEAR_EXPIRY" />
        <el-option label="正常" value="NORMAL" />
      </el-select>
      <el-select v-model="statusFilter" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="可用" value="ACTIVE" />
        <el-option label="冻结" value="FROZEN" />
      </el-select>
      <el-button @click="load(1)">查询</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button v-if="hasPerm('base:batch:edit')" type="primary" @click="openCreate">新建批次</el-button>
    </div>

    <el-table :data="rows" v-loading="loading" border>
      <el-table-column prop="batchNo" label="批次号" width="138" fixed />
      <el-table-column label="物料" min-width="160">
        <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
      </el-table-column>
      <el-table-column prop="supplierBatchNo" label="供应商批号" width="105" />
      <el-table-column label="生产 / 失效日期" width="152">
        <template #default="{ row }">
          <div class="date-line">{{ row.productionDate || '—' }}</div>
          <div class="date-line" :style="{ color: row.expired ? '#f56c6c' : '' }">{{ row.expiryDate || '—' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="剩余天数" width="112" align="right">
        <template #default="{ row }">
          <el-tag v-if="row.remainingDays === null || row.remainingDays === undefined" size="small" type="info">无效期</el-tag>
          <el-tag v-else-if="row.expired" size="small" type="danger">过期 {{ Math.abs(row.remainingDays) }}天</el-tag>
          <el-tag v-else-if="row.nearExpiry" size="small" type="warning">{{ row.remainingDays }} 天</el-tag>
          <span v-else>{{ row.remainingDays }} 天</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="80">
        <template #default="{ row }">
          <el-tooltip :content="`检验：${INSPECTION[row.inspectionStatus || 'NONE']?.label || row.inspectionStatus}`">
            <el-tag size="small" :type="STATUS[row.status || 'ACTIVE']?.type || 'info'">
              {{ STATUS[row.status || 'ACTIVE']?.label || row.status }}
            </el-tag>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column label="可用量" width="85" align="right">
        <template #default="{ row }">
          <span v-if="row.hasStock">{{ $qty(row.qty) }}</span>
          <span v-else class="muted">未入库</span>
        </template>
      </el-table-column>
      <el-table-column label="质检/冻结" width="95" align="right">
        <template #default="{ row }">
          <span v-if="Number(row.qcQty) > 0" style="color: #e6a23c">{{ $qty(row.qcQty) }} 检</span>
          <span v-else-if="Number(row.blockedQty) > 0" style="color: #f56c6c">{{ $qty(row.blockedQty) }} 冻</span>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column label="结存金额" width="102" align="right">
        <template #default="{ row }">¥ {{ $money(row.costAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="242" fixed="right" class-name="op-col">
        <template #default="{ row }">
          <el-button link type="primary" @click="openTrace(row)">追溯</el-button>
          <el-button v-if="hasPerm('base:batch:edit')" link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="hasPerm('base:batch:edit')" link type="warning" @click="toggleStatus(row)">
            {{ row.status === 'FROZEN' ? '解冻' : '冻结' }}
          </el-button>
          <el-button v-if="hasPerm('base:batch:delete')" link type="danger" @click="handleDelete(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无批次档案。入库带批次时会自动建档</span>
      </template>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="total" :page-sizes="sizes" :page-size="pageSize" :current-page="pageNum"
      @size-change="onSizeChange"
      @current-change="load"
    />

    <!-- 新建 / 编辑 -->
    <el-dialog v-model="formVisible" :title="form.id ? '编辑批次档案' : '新建批次档案'" width="560px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="物料" required>
          <el-select v-model="form.materialId" filterable :disabled="!!form.id" style="width: 100%">
            <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="批次号" required>
          <el-input v-model="form.batchNo" :disabled="!!form.id" placeholder="如 B20261217-01（物料 + 批次号唯一）" />
        </el-form-item>
        <el-form-item label="供应商批号">
          <el-input v-model="form.supplierBatchNo" placeholder="供应商标签上的批号（SAP LICHA）" />
        </el-form-item>
        <el-form-item label="生产日期">
          <el-date-picker v-model="form.productionDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="保质期（天）">
          <el-input-number v-model="form.shelfLifeDays" :min="0" :precision="0" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="失效日期">
          <el-date-picker v-model="form.expiryDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
          <div class="hint">留空则按「生产日期 + 保质期」自动推算</div>
        </el-form-item>
        <el-form-item label="检验状态">
          <el-select v-model="form.inspectionStatus" style="width: 100%">
            <el-option v-for="(v, k) in INSPECTION" :key="k" :label="v.label" :value="k" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 追溯 -->
    <el-drawer v-model="traceVisible" :title="`批次追溯 - ${trace?.batchNo || ''}`" size="760px">
      <div v-loading="traceLoading">
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="物料">{{ trace?.materialCode }} - {{ trace?.materialName }}</el-descriptions-item>
          <el-descriptions-item label="失效日期">
            {{ trace?.expiryDate || '-' }}
          </el-descriptions-item>
          <el-descriptions-item label="供应商批号">{{ trace?.supplierBatchNo || '-' }}</el-descriptions-item>
          <el-descriptions-item label="当前结存">{{ $qty(trace?.balanceQty || 0) }} {{ trace?.unit || '' }}</el-descriptions-item>
          <el-descriptions-item label="生产日期">{{ trace?.productionDate || '-' }}</el-descriptions-item>
          <el-descriptions-item label="状态">{{ STATUS[trace?.status || 'ACTIVE']?.label || trace?.status }}</el-descriptions-item>
          <el-descriptions-item label="检验状态">{{ INSPECTION[trace?.inspectionStatus || 'NONE']?.label || '-' }}</el-descriptions-item>
          <el-descriptions-item label="建档来源" :span="2">
            {{ SOURCE[trace?.sourceType || 'MANUAL'] || '-' }}{{ trace?.sourceDocNo ? ' · ' + trace.sourceDocNo : '' }}
          </el-descriptions-item>
        </el-descriptions>

        <h4 class="section">入库来源（{{ trace?.inbound?.length || 0 }} 笔）</h4>
        <el-table :data="trace?.inbound || []" border size="small">
          <el-table-column label="时间" width="155">
            <template #default="{ row }">{{ (row.transTime || '').replace('T', ' ').slice(0, 19) }}</template>
          </el-table-column>
          <el-table-column label="类型" width="110">
            <template #default="{ row }">{{ TRANS[row.transType] || row.transType }}</template>
          </el-table-column>
          <el-table-column label="来源单号" min-width="150">
            <template #default="{ row }">
              <el-button v-if="jumpTarget(row)" link type="primary" @click="jump(row)">{{ row.bizNo }}</el-button>
              <span v-else>{{ row.bizNo || '-' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="数量" width="100" align="right">
            <template #default="{ row }">+{{ $qty(row.absQty) }}</template>
          </el-table-column>
          <el-table-column label="单价" width="100" align="right">
            <template #default="{ row }">¥ {{ $price(row.unitCost) }}</template>
          </el-table-column>
          <el-table-column label="仓库" width="90" align="right">
            <template #default="{ row }">{{ warehouseMap[row.warehouseId] || row.warehouseId }}</template>
          </el-table-column>
        </el-table>

        <h4 class="section">出库去向（{{ trace?.outbound?.length || 0 }} 笔）</h4>
        <el-table :data="trace?.outbound || []" border size="small">
          <el-table-column label="时间" width="155">
            <template #default="{ row }">{{ (row.transTime || '').replace('T', ' ').slice(0, 19) }}</template>
          </el-table-column>
          <el-table-column label="类型" width="110">
            <template #default="{ row }">{{ TRANS[row.transType] || row.transType }}</template>
          </el-table-column>
          <el-table-column label="去向单号" min-width="150">
            <template #default="{ row }">
              <el-button v-if="jumpTarget(row)" link type="primary" @click="jump(row)">{{ row.bizNo }}</el-button>
              <span v-else>{{ row.bizNo || '-' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="数量" width="100" align="right">
            <template #default="{ row }">-{{ $qty(row.absQty) }}</template>
          </el-table-column>
          <el-table-column label="单价" width="100" align="right">
            <template #default="{ row }">¥ {{ $price(row.unitCost) }}</template>
          </el-table-column>
          <el-table-column label="仓库" width="90" align="right">
            <template #default="{ row }">{{ warehouseMap[row.warehouseId] || row.warehouseId }}</template>
          </el-table-column>
        </el-table>
        <p class="hint">正反向追溯都基于库存流水，单号可点击跳到对应单据列表按单号筛出。</p>
      </div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { materialApi, type BaseData } from '@/api/base'
import { warehouseApi } from '@/api/inventory'
import {
  listBatches, getBatchTrace, createBatch, updateBatch, changeBatchStatus, removeBatch,
  type BatchRow, type BatchTrace, type BatchTraceLine
} from '@/api/batch'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { useListQuery } from '@/composables/useListQuery'

const INSPECTION: Record<string, { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  NONE: { label: '未检验', type: 'info' },
  PENDING: { label: '待检', type: 'warning' },
  PASSED: { label: '合格', type: 'success' },
  FAILED: { label: '不合格', type: 'danger' }
}

const STATUS: Record<string, { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  ACTIVE: { label: '可用', type: 'success' },
  FROZEN: { label: '冻结', type: 'warning' },
  EXPIRED: { label: '已过期', type: 'danger' }
}

const SOURCE: Record<string, string> = {
  PURCHASE: '采购入库', PRODUCTION: '生产完工', ADJUST: '盘盈调整', MANUAL: '手工建档'
}

const TRANS: Record<string, string> = {
  PUR_IN: '采购入库', PUR_RET: '采购退货', SALE_OUT: '销售出库', SALE_RET: '销售退货',
  OTHER_IN: '其他入库', OTHER_OUT: '其他出库',
  CHECK_IN: '盘盈', CHECK_OUT: '盘亏', TRANSFER_IN: '调拨入库', TRANSFER_OUT: '调拨出库',
  MES_IN: 'MES 完工入库', MES_OUT: 'MES 领料出库'
}

/** 追溯行能跳到哪些单据列表：按 bizType 收敛，未知类型不给跳转（避免跳到不存在的路由） */
const JUMP: Record<string, string> = {
  PURCHASE_RECEIVE: '/purchase/receives',
  PURCHASE_RETURN: '/purchase/returns',
  SALES_DELIVERY: '/sales/deliveries',
  SALES_RETURN: '/sales/returns',
  MES_ISSUE: '/inventory/stocks',
  MES_WORK_ORDER: '/inventory/stocks',
  INV_TRANSFER: '/inventory/transfers'
}

const router = useRouter()
const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const materials = ref<BaseData[]>([])
const warehouses = ref<BaseData[]>([])
const warehouseMap = computed(() =>
  Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))

const rows = ref<BatchRow[]>([])
const total = ref(0)
const loading = ref(false)
const exporting = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  // 物料 ID 是雪花 ID，按字符串收发避免精度丢失
  filters: { keyword: 'string', materialId: 'string', expiryStatus: 'string', status: 'string' }
})

const keywordFilter = computed<any>({
  get: () => filters.keyword,
  set: value => { filters.keyword = value }
})
const materialId = computed<any>({
  get: () => filters.materialId,
  set: value => { filters.materialId = value }
})
const expiryFilter = computed<any>({
  get: () => filters.expiryStatus,
  set: value => { filters.expiryStatus = value }
})
const statusFilter = computed<any>({
  get: () => filters.status,
  set: value => { filters.status = value }
})

const formVisible = ref(false)
const saving = ref(false)
const form = ref<BatchRow>(emptyForm())

const traceVisible = ref(false)
const traceLoading = ref(false)
const trace = ref<BatchTrace | null>(null)

function emptyForm(): BatchRow {
  return {
    materialId: undefined, batchNo: '', supplierBatchNo: '', productionDate: undefined,
    expiryDate: undefined, shelfLifeDays: undefined, inspectionStatus: 'NONE', remark: ''
  }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listBatches({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: keywordFilter.value || undefined,
      materialId: materialId.value || undefined,
      expiryStatus: expiryFilter.value || undefined,
      status: statusFilter.value || undefined
    }) as any
    rows.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

function onSizeChange(size: number) {
  changeSize(size)
  load(1)
}

function openCreate() {
  form.value = emptyForm()
  formVisible.value = true
}

function openEdit(row: BatchRow) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (!form.value.materialId) {
    ElMessage.warning('请选择物料')
    return
  }
  if (!form.value.id && !form.value.batchNo) {
    ElMessage.warning('请填写批次号')
    return
  }
  saving.value = true
  try {
    if (form.value.id) {
      // 物料与批次号不允许改（改它等于换一个批次，历史流水会失去归属）
      await updateBatch(form.value.id, {
        supplierBatchNo: form.value.supplierBatchNo,
        productionDate: form.value.productionDate,
        expiryDate: form.value.expiryDate,
        shelfLifeDays: form.value.shelfLifeDays,
        inspectionStatus: form.value.inspectionStatus,
        remark: form.value.remark
      })
    } else {
      await createBatch(form.value)
    }
    ElMessage.success('已保存')
    formVisible.value = false
    await load(form.value.id ? pageNum.value : 1)
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row: BatchRow) {
  const next = row.status === 'FROZEN' ? 'ACTIVE' : 'FROZEN'
  if (next === 'FROZEN') {
    try {
      await ElMessageBox.confirm(
        `冻结后该批次不能再出库（指定批次出库会被拒绝），确认冻结 ${row.batchNo}？`,
        '冻结批次', { type: 'warning' }
      )
    } catch {
      return
    }
  }
  await changeBatchStatus(row.id!, next)
  ElMessage.success(next === 'FROZEN' ? '已冻结' : '已解冻')
  await load(pageNum.value)
}

async function handleDelete(row: BatchRow) {
  try {
    await ElMessageBox.confirm(`删除批次档案 ${row.batchNo}？库存流水不受影响，但会失去批次的效期信息。`, '删除批次', { type: 'warning' })
  } catch {
    return
  }
  await removeBatch(row.id!)
  ElMessage.success('已删除')
  await load(pageNum.value)
}

async function openTrace(row: BatchRow) {
  traceVisible.value = true
  traceLoading.value = true
  trace.value = null
  try {
    trace.value = await getBatchTrace(row.id!) as any
  } finally {
    traceLoading.value = false
  }
}

function jumpTarget(line: BatchTraceLine) {
  return line.bizNo ? JUMP[line.bizType || ''] : undefined
}

function jump(line: BatchTraceLine) {
  const path = jumpTarget(line)
  if (!path) return
  router.push({ path, query: { keyword: line.bizNo } })
}

async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows: all } = await collectAll<BatchRow>((pageNum, pageSize) =>
      listBatches({
        pageNum, pageSize,
        keyword: keywordFilter.value || undefined,
        materialId: materialId.value || undefined,
        expiryStatus: expiryFilter.value || undefined,
        status: statusFilter.value || undefined
      }) as any)
    const columns: CsvColumn<BatchRow>[] = [
      { title: '批次号', value: row => row.batchNo || '' },
      { title: '物料编码', value: row => row.materialCode || '' },
      { title: '物料名称', value: row => row.materialName || '' },
      { title: '供应商批号', value: row => row.supplierBatchNo || '' },
      { title: '生产日期', value: row => row.productionDate || '' },
      { title: '失效日期', value: row => row.expiryDate || '' },
      { title: '剩余天数', value: row => row.remainingDays ?? '' },
      { title: '状态', value: row => STATUS[row.status || 'ACTIVE']?.label || row.status },
      { title: '可用量', value: row => row.qty ?? 0, digits: 2 },
      { title: '质检量', value: row => row.qcQty ?? 0, digits: 2 },
      { title: '冻结量', value: row => row.blockedQty ?? 0, digits: 2 },
      { title: '结存金额', value: row => row.costAmount ?? 0, digits: 2 },
      { title: '来源单号', value: row => row.sourceDocNo || '' }
    ]
    downloadCsv(stampedName('批次档案'), toCsv(columns, all))
  } finally {
    exporting.value = false
  }
}

onMounted(async () => {
  const [materialRes, warehouseRes] = await Promise.all([
    materialApi.list({ pageNum: 1, pageSize: 500 }) as any,
    warehouseApi.list({ pageNum: 1, pageSize: 200 }) as any
  ])
  materials.value = materialRes.records
  warehouses.value = warehouseRes.records
  await load(pageNum.value)
  watchUrl(() => load(pageNum.value))
})
</script>

<style scoped>
.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0;
  margin-bottom: 12px;
}
:deep(.op-col .el-button + .el-button) {
  margin-left: 8px;
}
.date-line {
  line-height: 1.5;
  font-size: 13px;
}
.muted {
  color: var(--el-text-color-placeholder);
}
.hint {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.section {
  margin: 16px 0 8px;
  font-size: 14px;
  font-weight: 600;
}
</style>
