<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="搜索处置单号..." clearable
        style="width: 200px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="disposalType" placeholder="全部方式" clearable style="width: 140px; margin-right: 12px" @change="load(1)">
        <el-option v-for="t in TYPE_OPTIONS" :key="t.value" :label="t.label" :value="t.value" />
      </el-select>
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option v-for="s in STATUS_OPTIONS" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button
        v-if="hasPerm('inv:disposal:edit')"
        type="primary" style="margin-left: auto" @click="openCreate"
      >新建处置单</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="处置单号" min-width="150" />
      <el-table-column label="处置方式" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="TYPE_TAGS[row.disposalType] || 'info'">{{ typeLabel(row.disposalType) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="仓库" width="140">
        <template #default="{ row }">{{ warehouseMap[row.warehouseId] || '-' }}</template>
      </el-table-column>
      <el-table-column prop="reason" label="处置原因" min-width="220" show-overflow-tooltip />
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="STATUS_TAGS[row.status]?.type || 'info'">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="制单时间" width="160">
        <template #default="{ row }">{{ fmt(row.createdTime) }}</template>
      </el-table-column>
      <el-table-column label="审核时间" width="160">
        <template #default="{ row }">{{ fmt(row.auditTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="280" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('inv:disposal:edit') && row.status === 'DRAFT'"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="hasPerm('inv:disposal:audit') && (row.status === 'DRAFT' || row.status === 'SUBMITTED')"
            link type="success" :loading="isBusy('approve:' + row.id)" @click="doApprove(row)"
          >审核</el-button>
          <el-button
            v-if="hasPerm('inv:disposal:audit') && row.status === 'SUBMITTED'"
            link type="danger" :loading="isBusy('reject:' + row.id)" @click="doReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('inv:disposal:edit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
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

    <!-- 新建 / 编辑处置单 -->
    <el-dialog
      v-model="formVisible" :title="editingId ? '编辑序列号处置单' : '新建序列号处置单'"
      width="900px" top="5vh" :close-on-click-modal="false"
    >
      <div class="doc-section__title">单据信息</div>
      <el-form label-width="92px">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="处置方式" required>
              <el-radio-group v-model="form.disposalType">
                <el-radio-button v-for="t in TYPE_OPTIONS" :key="t.value" :value="t.value">{{ t.label }}</el-radio-button>
              </el-radio-group>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="处置仓库" required>
              <el-select v-model="form.warehouseId" style="width: 100%" @change="onWarehouseChange">
                <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="处置原因" required>
          <el-input
            v-model="form.reason" maxlength="200" show-word-limit
            :placeholder="form.disposalType === 'SCRAP' ? '为什么报废（会写进档案原因与出库未清说明）' : '凭什么让步接收（谁批准、影响范围）'"
          />
        </el-form-item>
        <el-alert
          v-if="form.disposalType === 'SCRAP'"
          type="warning" :closable="false" show-icon style="margin-bottom: 12px"
          title="报废会真的出库：逐件扣减库存并记一张「借 6602 管理费用 / 贷 1405 库存商品」凭证，档案置为已报废终态"
        />
        <el-alert
          v-else
          type="info" :closable="false" show-icon style="margin-bottom: 12px"
          title="让步接收不动库存：只把档案放行（冻结 → 可用），检验结论仍是不合格"
        />
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="200" />
        </el-form-item>
      </el-form>

      <div class="doc-section__title" style="margin-top: 6px">
        处置明细 <span class="count">{{ form.items.length }} 件</span>
        <el-button link type="primary" style="margin-left: 12px" @click="openPicker">从不合格件里选</el-button>
      </div>
      <el-table :data="form.items" border size="small">
        <el-table-column label="物料" min-width="200">
          <template #default="{ row }">{{ row.materialCode || '' }} {{ row.materialName || '' }}</template>
        </el-table-column>
        <el-table-column label="序列号" width="170">
          <template #default="{ row }">{{ row.serialNo }}</template>
        </el-table-column>
        <el-table-column label="在库" width="80">
          <template #default="{ row }">{{ row.onHandQty ?? '-' }}</template>
        </el-table-column>
        <el-table-column label="检验说明" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.inspectionNote || '-' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="80">
          <template #default="{ $index }">
            <el-button link type="danger" @click="form.items.splice($index, 1)">移除</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span>还没有明细，点「从不合格件里选」添加</span>
        </template>
      </el-table>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 不合格件选择器 -->
    <el-drawer v-model="pickerVisible" title="选择要处置的不合格件" size="760px">
      <div class="toolbar" style="margin-bottom: 10px">
        <el-input
          v-model="pickerKeyword" placeholder="序列号关键字" clearable style="width: 200px; margin-right: 12px"
          @keyup.enter="loadCandidates" @clear="loadCandidates"
        />
        <el-button @click="loadCandidates">搜索</el-button>
      </div>
      <el-alert
        type="info" :closable="false" show-icon style="margin-bottom: 10px"
        title="只列检验结论为不合格、仍在库、且没被别的处置单占用的件"
      />
      <el-table :data="candidates" border size="small" @selection-change="onPick">
        <el-table-column type="selection" width="44" />
        <el-table-column label="物料" min-width="180">
          <template #default="{ row }">{{ row.materialCode }} {{ row.materialName }}</template>
        </el-table-column>
        <el-table-column prop="serialNo" label="序列号" width="150" />
        <el-table-column prop="warehouseName" label="所在仓" width="120" />
        <el-table-column prop="onHandQty" label="在库" width="70" />
        <el-table-column prop="inspectionNote" label="检验说明" min-width="180" show-overflow-tooltip />
        <template #empty>
          <span>暂无不合格件</span>
        </template>
      </el-table>
      <div style="margin-top: 12px; text-align: right">
        <el-button @click="pickerVisible = false">取消</el-button>
        <el-button type="primary" @click="confirmPick">加入明细（{{ picked.length }}）</el-button>
      </div>
    </el-drawer>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" title="处置单详情" size="820px">
      <template v-if="detail">
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="单号">{{ detail.disposal.docNo }}</el-descriptions-item>
          <el-descriptions-item label="处置方式">
            <el-tag size="small" :type="TYPE_TAGS[detail.disposal.disposalType] || 'info'">
              {{ detail.disposalTypeName || typeLabel(detail.disposal.disposalType) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag size="small" :type="STATUS_TAGS[detail.disposal.status]?.type || 'info'">
              {{ statusLabel(detail.disposal.status) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="仓库">{{ detail.warehouseName || '-' }}</el-descriptions-item>
          <el-descriptions-item label="制单时间">{{ fmt(detail.disposal.createdTime) }}</el-descriptions-item>
          <el-descriptions-item label="审核时间">{{ fmt(detail.disposal.auditTime) }}</el-descriptions-item>
          <el-descriptions-item label="处置原因" :span="2">{{ detail.disposal.reason }}</el-descriptions-item>
          <el-descriptions-item label="合计成本">{{ money(detail.totalCostAmount) }}</el-descriptions-item>
          <el-descriptions-item label="备注" :span="3">{{ detail.disposal.remark || '-' }}</el-descriptions-item>
        </el-descriptions>

        <div class="doc-section__title" style="margin-top: 14px">处置明细</div>
        <el-table :data="detail.items" border size="small">
          <el-table-column prop="serialNo" label="序列号" width="170" />
          <el-table-column label="物料" min-width="200">
            <template #default="{ row }">{{ materialMap[row.materialId] || row.materialId }}</template>
          </el-table-column>
          <el-table-column label="成本" width="120" align="right">
            <template #default="{ row }">{{ row.costAmount == null ? '-' : money(row.costAmount) }}</template>
          </el-table-column>
          <el-table-column prop="remark" label="备注" min-width="160" show-overflow-tooltip />
        </el-table>

        <ApprovalTrace biz-type="INV_SERIAL_DISPOSAL" :biz-id="detail.disposal.id" />
      </template>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { materialApi, type BaseData } from '@/api/base'
import {
  warehouseApi, listSerialDisposals, getSerialDisposal, listDisposalCandidates,
  createSerialDisposal, updateSerialDisposal, approveSerialDisposal, rejectSerialDisposal,
  deleteSerialDisposal, type InvSerialDisposal, type SerialDisposalCandidate
} from '@/api/inventory'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'
import TableSkeleton from '@/components/TableSkeleton.vue'

const TYPE_OPTIONS = [
  { value: 'SCRAP', label: '报废' },
  { value: 'CONCEDE', label: '让步接收' }
]
const TYPE_TAGS: Record<string, 'danger' | 'warning' | 'success' | 'info'> = {
  SCRAP: 'danger',
  CONCEDE: 'warning'
}
const STATUS_OPTIONS = [
  { value: 'DRAFT', label: '草稿' },
  { value: 'SUBMITTED', label: '待审批' },
  { value: 'APPROVED', label: '已审核' },
  { value: 'REJECTED', label: '已驳回' }
]
const STATUS_TAGS: Record<string, { type: 'success' | 'warning' | 'danger' | 'info' }> = {
  DRAFT: { type: 'info' },
  SUBMITTED: { type: 'warning' },
  APPROVED: { type: 'success' },
  REJECTED: { type: 'danger' }
}

function typeLabel(code?: string) {
  return TYPE_OPTIONS.find(t => t.value === code)?.label || code || '-'
}

function statusLabel(code?: string) {
  return STATUS_OPTIONS.find(s => s.value === code)?.label || code || '-'
}

function fmt(value?: string) {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}

function money(value?: number) {
  if (value == null) return '¥0.00'
  return '¥' + Number(value).toFixed(2)
}

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<InvSerialDisposal[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const disposalType = ref('')
const loading = ref(false)

const warehouses = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))
const materialMap = computed(() => Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

const formVisible = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
interface DraftItem {
  serialId: number
  serialNo: string
  materialId?: number
  materialCode?: string
  materialName?: string
  onHandQty?: number
  inspectionNote?: string
}
const form = ref<{ disposalType: string; warehouseId?: number; reason: string; remark?: string; items: DraftItem[] }>({
  disposalType: 'SCRAP', reason: '', items: []
})

const pickerVisible = ref(false)
const pickerKeyword = ref('')
const candidates = ref<SerialDisposalCandidate[]>([])
const picked = ref<SerialDisposalCandidate[]>([])

const detailVisible = ref(false)
const detail = ref<any>(null)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listSerialDisposals({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined,
      status: status.value || undefined,
      disposalType: disposalType.value || undefined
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

function openCreate() {
  editingId.value = null
  form.value = {
    disposalType: 'SCRAP', warehouseId: warehouses.value[0]?.id, reason: '', remark: '', items: []
  }
  formVisible.value = true
}

async function openEdit(row: InvSerialDisposal) {
  const data = await getSerialDisposal(row.id!) as any
  editingId.value = row.id!
  form.value = {
    disposalType: data.disposal.disposalType,
    warehouseId: data.disposal.warehouseId,
    reason: data.disposal.reason,
    remark: data.disposal.remark || '',
    items: (data.items || []).map((it: any) => ({
      serialId: it.serialId, serialNo: it.serialNo, materialId: it.materialId,
      materialCode: materialMap.value[it.materialId] || '', inspectionNote: ''
    }))
  }
  formVisible.value = true
}

/** 换仓库：明细里的件是按仓扣的，换仓后已选的件可能不在新仓，直接清空避免审到一半报 30001 */
function onWarehouseChange() {
  if (form.value.items.length > 0) {
    form.value.items = []
    ElMessage.info('换仓后已清空明细，请重新选择该仓的不合格件')
  }
}

async function openPicker() {
  pickerKeyword.value = ''
  picked.value = []
  pickerVisible.value = true
  await loadCandidates()
}

async function loadCandidates() {
  candidates.value = await listDisposalCandidates({
    warehouseId: form.value.warehouseId,
    keyword: pickerKeyword.value || undefined
  }) as any
}

function onPick(rows: SerialDisposalCandidate[]) {
  picked.value = rows
}

function confirmPick() {
  const exist = new Set(form.value.items.map(it => it.serialId))
  for (const c of picked.value) {
    if (exist.has(c.serialId!)) continue
    form.value.items.push({
      serialId: c.serialId!, serialNo: c.serialNo || '', materialId: c.materialId,
      materialCode: c.materialCode, materialName: c.materialName,
      onHandQty: c.onHandQty, inspectionNote: c.inspectionNote
    })
  }
  if (picked.value.length === 0) ElMessage.warning('还没有勾选任何件')
  pickerVisible.value = false
}

async function save() {
  if (saving.value) return
  const f = form.value
  if (!f.warehouseId) { ElMessage.warning('请选择处置仓库'); return }
  if (!f.reason || !f.reason.trim()) { ElMessage.warning('处置原因不能为空'); return }
  if (f.items.length === 0) { ElMessage.warning('请至少选择一件要处置的序列号'); return }
  const payload = {
    disposalType: f.disposalType,
    warehouseId: f.warehouseId!,
    reason: f.reason.trim(),
    remark: (f.remark || '').trim() || undefined,
    items: f.items.map(it => ({ serialId: it.serialId }))
  }
  saving.value = true
  try {
    if (editingId.value) {
      await updateSerialDisposal(editingId.value, payload)
      ElMessage.success('处置单已更新')
    } else {
      await createSerialDisposal(payload)
      ElMessage.success('处置单已保存')
    }
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function doApproveRaw(row: InvSerialDisposal) {
  await ElMessageBox.confirm(
    row.disposalType === 'SCRAP'
      ? `确认审核处置单「${row.docNo}」吗？报废会立刻逐件出库并记账（借 6602 / 贷 1405），档案置为已报废，不可撤销`
      : `确认审核处置单「${row.docNo}」吗？让步接收会把不合格件放行（档案转可用），检验结论仍为不合格`,
    '提示', { type: 'warning' })
  await approveSerialDisposal(row.id!)
  ElMessage.success('处置已生效')
  await load(pageNum.value)
}

const doApprove = rowLocked<any>('approve', doApproveRaw)

async function doReject(row: InvSerialDisposal) {
  const { value } = await ElMessageBox.prompt('请填写驳回原因（会记进审批记录）', '驳回处置单', {
    inputType: 'textarea',
    inputValidator: (v: string) => (v && v.trim() ? true : '驳回原因必填')
  })
  await rejectSerialDisposal(row.id!, value)
  ElMessage.success('已驳回')
  await load(pageNum.value)
}

async function handleDeleteRaw(row: InvSerialDisposal) {
  await ElMessageBox.confirm(`确定删除处置单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteSerialDisposal(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: InvSerialDisposal) {
  detailVisible.value = true
  detail.value = await getSerialDisposal(row.id!)
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
</style>
