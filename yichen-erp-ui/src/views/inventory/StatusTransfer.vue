<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="搜索转移单号..." clearable
        style="width: 200px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 120px; margin-right: 12px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已审核" value="APPROVED" />
      </el-select>
      <el-select v-model="direction" placeholder="全部方向" clearable style="width: 170px; margin-right: 12px" @change="load(1)">
        <el-option v-for="d in DIRECTION_OPTIONS" :key="d.value" :label="d.label" :value="d.value" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button
        v-if="hasPerm('inv:status:edit')"
        type="primary" style="margin-left: auto" @click="openCreate"
      >新建状态转移单</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="转移单号" min-width="150" />
      <el-table-column label="转移方向" min-width="170">
        <template #default="{ row }">
          <el-tag size="small" :type="STATUS_TAGS[row.fromStatus]?.type || 'info'">{{ statusLabel(row.fromStatus) }}</el-tag>
          <span style="margin: 0 6px">→</span>
          <el-tag size="small" :type="STATUS_TAGS[row.toStatus]?.type || 'info'">{{ statusLabel(row.toStatus) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'APPROVED' ? 'success' : 'info'">
            {{ row.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="制单时间" width="160">
        <template #default="{ row }">{{ (row.createdTime || '-').replace('T', ' ').slice(0, 19) }}</template>
      </el-table-column>
      <el-table-column label="审核时间" width="160">
        <template #default="{ row }">{{ (row.auditTime || '-').replace('T', ' ').slice(0, 19) }}</template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('inv:status:audit') && row.status === 'DRAFT'"
            link type="success" :loading="isBusy('status-approve:' + row.id)" @click="doApprove(row)"
          >审核</el-button>
          <el-button
            v-if="hasPerm('inv:status:delete') && row.status === 'DRAFT'"
            link type="danger" :loading="isBusy('delete:' + row.id)" @click="handleDelete(row)"
          >删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination
      class="pager" layout="total, prev, pager, next"
      :total="total" :page-size="pageSize" :current-page="pageNum"
      @current-change="load"
    />

    <!-- 新建状态转移单 -->
    <el-dialog v-model="formVisible" title="新建库存状态转移单" width="780px" top="6vh">
      <div class="doc-section__title">单据信息</div>
      <el-form label-width="90px">
        <el-row :gutter="16">
          <el-col :span="10">
            <el-form-item label="转出状态" required>
              <el-select v-model="form.fromStatus" style="width: 100%" @change="onFromChange">
                <el-option v-for="s in STATUS_OPTIONS" :key="s.value" :label="s.label" :value="s.value" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="10">
            <el-form-item label="转入状态" required>
              <el-select v-model="form.toStatus" style="width: 100%">
                <el-option
                  v-for="s in STATUS_OPTIONS" :key="s.value"
                  :label="s.label" :value="s.value" :disabled="s.value === form.fromStatus"
                />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" placeholder="如：来料检验合格放行 / 客户投诉冻结" />
        </el-form-item>
      </el-form>

      <div class="doc-section__title" style="margin-top: 6px">
        转移明细 <span class="count">{{ form.items.length }} 条</span>
      </div>
      <el-table :data="form.items" border size="small">
        <el-table-column label="物料" min-width="200">
          <template #default="{ row }">
            <el-select v-model="row.materialId" filterable style="width: 100%">
              <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="仓库" width="150">
          <template #default="{ row }">
            <el-select v-model="row.warehouseId" style="width: 100%">
              <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="批次" width="150">
          <template #default="{ row }">
            <el-input v-model="row.batchNo" placeholder="默认批" maxlength="64" clearable />
          </template>
        </el-table-column>
        <el-table-column label="源状态现有" width="120" align="right">
          <template #default="{ row }">
            {{ $qty(stockQtyOf(row.materialId, row.warehouseId, form.fromStatus, row.batchNo)) }}
          </template>
        </el-table-column>
        <el-table-column label="转移数量" width="150">
          <template #default="{ row }">
            <el-input-number v-model="row.quantity" :min="0" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="64" align="center">
          <template #default="{ $index }">
            <el-button link type="danger" @click="form.items.splice($index, 1)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <button type="button" class="doc-add" @click="addRow">
        <el-icon><Plus /></el-icon>
        添加物料
      </button>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" :title="`状态转移单详情 - ${detail?.transfer?.docNo || ''}`" size="620px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.transfer?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="detail?.transfer?.status === 'APPROVED' ? 'success' : 'info'">
            {{ detail?.transfer?.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="转出状态">{{ statusLabel(detail?.transfer?.fromStatus) }}</el-descriptions-item>
        <el-descriptions-item label="转入状态">{{ statusLabel(detail?.transfer?.toStatus) }}</el-descriptions-item>
        <el-descriptions-item label="制单时间">
          {{ (detail?.transfer?.createdTime || '-').replace('T', ' ').slice(0, 19) }}
        </el-descriptions-item>
        <el-descriptions-item label="审核时间">
          {{ (detail?.transfer?.auditTime || '-').replace('T', ' ').slice(0, 19) }}
        </el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.transfer?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section__title" style="margin-top: 20px">
        明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span>
      </div>
      <el-table :data="detail?.items" border size="small">
        <el-table-column label="物料" min-width="180">
          <template #default="{ row }">{{ materialLabel(row) }}</template>
        </el-table-column>
        <el-table-column label="仓库" width="120">
          <template #default="{ row }">{{ row.warehouseName || warehouseMap[row.warehouseId] || row.warehouseId }}</template>
        </el-table-column>
        <el-table-column label="批次" width="150">
          <template #default="{ row }">{{ row.batchNo || 'DEFAULT' }}</template>
        </el-table-column>
        <el-table-column label="数量" width="110" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="源状态现有" width="120" align="right">
          <template #default="{ row }">{{ row.sourceQty == null ? '-' : $qty(row.sourceQty) }}</template>
        </el-table-column>
      </el-table>

      <ApprovalTrace biz-type="INV_STATUS_TRANSFER" :biz-id="detail?.transfer?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { materialApi, type BaseData } from '@/api/base'
import {
  warehouseApi, listStocks, listStockTransfers, getStockTransfer, createStockTransfer,
  approveStockTransfer, deleteStockTransfer, type InvStatusTransfer, type InvStock
} from '@/api/inventory'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

/** 三状态口径与后端 InventoryService 一致（SAP LABST / INSME / SPEME） */
const STATUS_OPTIONS = [
  { value: 'UNRESTRICTED', label: '非限制使用' },
  { value: 'QC', label: '质检库存' },
  { value: 'BLOCKED', label: '冻结库存' }
]
const STATUS_TAGS: Record<string, { type: 'success' | 'warning' | 'danger' | 'info' }> = {
  UNRESTRICTED: { type: 'success' },
  QC: { type: 'warning' },
  BLOCKED: { type: 'danger' }
}
const DIRECTION_OPTIONS = [
  { value: 'UNRESTRICTED>QC', label: '非限制 → 质检' },
  { value: 'UNRESTRICTED>BLOCKED', label: '非限制 → 冻结' },
  { value: 'QC>UNRESTRICTED', label: '质检 → 非限制' },
  { value: 'QC>BLOCKED', label: '质检 → 冻结' },
  { value: 'BLOCKED>UNRESTRICTED', label: '冻结 → 非限制' },
  { value: 'BLOCKED>QC', label: '冻结 → 质检' }
]

function statusLabel(code?: string) {
  return STATUS_OPTIONS.find(s => s.value === code)?.label || code || '-'
}

const route = useRoute()
const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<InvStatusTransfer[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const direction = ref('')
const loading = ref(false)

const warehouses = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))
const materialMap = computed(() => Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

/** 台账快照，用于新建单据时显示「源状态现有数量」 */
const stockMap = ref<Record<string, InvStock>>({})

const formVisible = ref(false)
const saving = ref(false)
interface DraftItem {
  materialId?: number; warehouseId?: number; quantity?: number
  /** 批次（M16，可空）：空 = DEFAULT 桶；同一物料仓库不同批次要分两行 */
  batchNo?: string
}
const form = ref<{ fromStatus: string; toStatus: string; remark?: string; items: DraftItem[] }>({
  fromStatus: 'QC', toStatus: 'UNRESTRICTED', items: []
})

const detailVisible = ref(false)
const detail = ref<any>(null)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const [fromStatus, toStatus] = direction.value ? direction.value.split('>') : [undefined, undefined]
    const data = await listStockTransfers({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined,
      status: status.value || undefined,
      fromStatus, toStatus
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [wRes, mRes] = await Promise.all([
    warehouseApi.list({ pageNum: 1, pageSize: 100 }),
    materialApi.list({ pageNum: 1, pageSize: 200 })
  ]) as any[]
  warehouses.value = wRes.records
  materials.value = mRes.records
}

/** 取某物料在某仓的指定状态数量（台账未建行则为 0） */
function stockQtyOf(materialId?: number, warehouseId?: number, statusCode?: string, batchNo?: string) {
  if (!materialId || !warehouseId) return 0
  const batch = (batchNo || '').trim() || 'DEFAULT'
  const stock = stockMap.value[`${warehouseId}-${materialId}-${batch}`]
  if (!stock) return 0
  if (statusCode === 'QC') return Number(stock.qcQty || 0)
  if (statusCode === 'BLOCKED') return Number(stock.blockedQty || 0)
  return Number(stock.quantity || 0)
}

function materialLabel(row: any) {
  if (row.materialCode || row.materialName) return `${row.materialCode || ''} ${row.materialName || ''}`.trim()
  return materialMap.value[row.materialId] || row.materialId
}

function addRow() { form.value.items.push({ warehouseId: warehouses.value[0]?.id }) }

/** 切换转出状态后，明细里「源状态现有」数量随之变化，无需重拉台账 */
function onFromChange() {
  if (form.value.toStatus === form.value.fromStatus) {
    form.value.toStatus = STATUS_OPTIONS.find(s => s.value !== form.value.fromStatus)?.value || 'UNRESTRICTED'
  }
}

async function refreshStockMap() {
  // M16 起台账按「物料+仓库+批次」分行：键必须带批次，否则 A 批次的量会被算进 B 批次，
  // 用户看到的「源状态现有」与提交后的 30001 对不上
  const data = await listStocks({ pageNum: 1, pageSize: 500 }) as any
  const byBatch: Record<string, InvStock> = {}
  for (const s of (data.records as InvStock[])) {
    const batch = (s.batchNo || 'DEFAULT').trim() || 'DEFAULT'
    byBatch[`${s.warehouseId}-${s.materialId}-${batch}`] = s
  }
  stockMap.value = byBatch
}

async function openCreate() {
  form.value = { fromStatus: 'QC', toStatus: 'UNRESTRICTED', remark: '', items: [{}] }
  await refreshStockMap()
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  const f = form.value
  if (!f.fromStatus || !f.toStatus) { ElMessage.warning('请选择转出和转入状态'); return }
  if (f.fromStatus === f.toStatus) { ElMessage.warning('转出和转入状态不能相同'); return }
  const items = f.items
    .filter(it => it.materialId && it.warehouseId && (it.quantity || 0) > 0)
    .map(it => ({
      materialId: it.materialId!, warehouseId: it.warehouseId!, quantity: it.quantity!,
      batchNo: (it.batchNo || '').trim() || undefined
    }))
  if (items.length === 0) { ElMessage.warning('请至少填写一条数量大于 0 的明细'); return }
  saving.value = true
  try {
    await createStockTransfer({ fromStatus: f.fromStatus, toStatus: f.toStatus, remark: f.remark, items })
    ElMessage.success('状态转移单已保存')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function doApproveRaw(row: InvStatusTransfer) {
  await ElMessageBox.confirm(
    `确认审核状态转移单「${row.docNo}」吗？审核后「${statusLabel(row.fromStatus)}」的数量会转入「${statusLabel(row.toStatus)}」`,
    '提示', { type: 'warning' })
  await approveStockTransfer(row.id!)
  ElMessage.success('状态转移已生效')
  await load(pageNum.value)
}

const doApprove = rowLocked<any>('status-approve', doApproveRaw)

async function handleDeleteRaw(row: InvStatusTransfer) {
  await ElMessageBox.confirm(`确定删除状态转移单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteStockTransfer(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: InvStatusTransfer) {
  detailVisible.value = true
  detail.value = await getStockTransfer(row.id!)
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
  // 从库存台账「状态转移」跳进来时带物料/仓库（雪花 ID 是字符串，勿转 Number 丢精度），
  // 直接把新单打开并预填一行，省掉手工再选一遍
  const { materialId, warehouseId } = route.query
  if (materialId || warehouseId) {
    await openCreate()
    form.value.items = [{
      materialId: (materialId as any) || undefined,
      warehouseId: (warehouseId as any) || warehouses.value[0]?.id,
      quantity: undefined
    }]
  }
})
</script>

<style scoped>
</style>
