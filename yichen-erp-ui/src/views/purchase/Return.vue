<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="搜索退货单号..." clearable
        style="width: 200px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="待审批" value="SUBMITTED" />
        <el-option label="已审核" value="APPROVED" />
        <el-option label="已驳回" value="REJECTED" />
      </el-select>
      <el-select v-model="supplierId" placeholder="全部供应商" clearable filterable style="width: 190px; margin-right: 12px" @change="load(1)">
        <el-option v-for="s in suppliers" :key="s.id" :label="s.name as string" :value="s.id!" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('purchase:return:edit')" type="primary" style="margin-left: auto" @click="openCreate">
        新建退货单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="退货单号" min-width="150" />
      <el-table-column label="供应商" min-width="150">
        <template #default="{ row }">{{ row.supplierName || supplierMap[row.supplierId] || row.supplierId }}</template>
      </el-table-column>
      <el-table-column label="退货仓" min-width="120">
        <template #default="{ row }">{{ row.warehouseName || warehouseMap[row.warehouseId] || row.warehouseId }}</template>
      </el-table-column>
      <el-table-column label="来源入库单" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.receiveDocNos || '-' }}</template>
      </el-table-column>
      <el-table-column prop="returnDate" label="退货日期" width="115" />
      <el-table-column label="原因" width="110">
        <template #default="{ row }">{{ REASON_LABEL[row.returnReason] || '-' }}</template>
      </el-table-column>
      <el-table-column label="总数量" width="100" align="right">
        <template #default="{ row }">{{ $qty(row.totalQty || 0) }}</template>
      </el-table-column>
      <el-table-column label="总金额" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAG[row.status] || 'info'">{{ STATUS_LABEL[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('purchase:return:audit') && (row.status === 'DRAFT' || row.status === 'SUBMITTED')"
            link type="success" :loading="isBusy('return-approve:' + row.id)" @click="doApprove(row)"
          >{{ row.status === 'DRAFT' ? '审核' : '审批通过' }}</el-button>
          <el-button
            v-if="hasPerm('purchase:return:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('return-reject:' + row.id)" @click="doReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('purchase:return:delete') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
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

    <!-- 新建退货单：先选供应商，再勾可退入库行 -->
    <el-dialog v-model="formVisible" title="新建采购退货单" width="900px" top="6vh">
      <el-form label-width="90px">
        <el-row :gutter="16">
          <el-col :span="8">
            <el-form-item label="供应商" required>
              <el-select v-model="form.supplierId" placeholder="先选供应商" filterable style="width: 100%" @change="loadReturnable">
                <el-option v-for="s in suppliers" :key="s.id" :label="s.name as string" :value="s.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="退货日期">
              <el-date-picker v-model="form.returnDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="退货原因">
              <el-select v-model="form.returnReason" style="width: 100%">
                <el-option v-for="(label, code) in REASON_LABEL" :key="code" :label="label" :value="code" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>

      <el-alert
        type="info" :closable="false" show-icon
        title="退货单价与批次只能来自原入库行，退货仓必须与原入库仓一致（跨仓请先调拨）"
      />

      <div class="doc-section__title" style="margin-top: 10px">
        可退入库行 <span class="count">{{ lines.length }} 条</span>
        <el-input
          v-model="lineKeyword" placeholder="物料编码 / 名称 / 入库单号" clearable size="small"
          style="width: 240px; margin-left: 12px"
          @keyup.enter="loadReturnable()" @clear="loadReturnable()"
        />
      </div>
      <el-table :data="lines" border size="small" max-height="360">
        <el-table-column prop="receiveDocNo" label="入库单" width="145" />
        <el-table-column label="物料" min-width="180">
          <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
        </el-table-column>
        <el-table-column label="批次 / 序列号" width="165">
          <template #default="{ row }">
            <div class="cell-sub">{{ row.batchNo || '默认批' }}</div>
            <!-- 退几件就填几个号；留空则按原桶整件退回（序列号物料后端仍要求逐号） -->
            <SerialNosEditor v-model="row.serialNos" :quantity="row.quantity" />
          </template>
        </el-table-column>
        <el-table-column label="已入库" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.receivedQty) }}</template>
        </el-table-column>
        <el-table-column label="已退" width="80" align="right">
          <template #default="{ row }">{{ $qty(row.returnedQty) }}</template>
        </el-table-column>
        <el-table-column label="可退" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.returnableQty) }}</template>
        </el-table-column>
        <el-table-column label="单价" width="104" align="right">
          <template #default="{ row }">
            ¥ {{ $money(row.price) }}
            <div class="cell-sub">{{ row.taxRate ? (Number(row.taxRate) * 100).toFixed(0) + '%' : '不征税' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="本次退货" width="130">
          <template #default="{ row }">
            <el-input-number
              v-model="row.quantity" :min="0" :max="Number(row.returnableQty)" :precision="4"
              :controls="false" style="width: 100%"
            />
          </template>
        </el-table-column>
        <el-table-column label="退货金额" width="110" align="right">
          <template #default="{ row }">¥ {{ $money((row.quantity || 0) * Number(row.price)) }}</template>
        </el-table-column>
      </el-table>
      <div class="doc-total">
        <span class="doc-total__label">本次退货合计</span>
        <span class="doc-total__value">{{ $qty(formQty) }} 件 / ¥ {{ $money(formAmount) }}</span>
      </div>

      <el-form label-width="90px" style="margin-top: 8px">
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" :title="`退货单详情 - ${detail?.docNo || ''}`" size="600px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="STATUS_TAG[detail?.status || ''] || 'info'">
            {{ STATUS_LABEL[detail?.status || ''] || detail?.status }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="供应商">{{ detail?.supplierName || detail?.supplierId }}</el-descriptions-item>
        <el-descriptions-item label="退货仓">{{ detail?.warehouseName || detail?.warehouseId }}</el-descriptions-item>
        <el-descriptions-item label="退货日期">{{ detail?.returnDate }}</el-descriptions-item>
        <el-descriptions-item label="原因">{{ REASON_LABEL[detail?.returnReason || ''] || '-' }}</el-descriptions-item>
        <el-descriptions-item label="来源入库单" :span="2">{{ detail?.receiveDocNos || '-' }}</el-descriptions-item>
        <el-descriptions-item label="总数量">{{ $qty(detail?.totalQty || 0) }}</el-descriptions-item>
        <el-descriptions-item label="总金额">¥ {{ $money(detail?.totalAmount || 0) }}</el-descriptions-item>
        <!-- M144：退货按来源入库行税率冲进项税，这里给出冲回金额，便于和凭证三行对账 -->
        <el-descriptions-item label="冲回进项税">
          <span :class="{ muted: !detailTax }">{{ detailTax ? $money(detailTax) : '无（历史单）' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="不含税金额">{{ detailNet ? $money(detailNet) : '-' }}</el-descriptions-item>
        <el-descriptions-item label="审核时间" :span="2">
          {{ (detail?.auditTime || '-').replace('T', ' ').slice(0, 19) }}
        </el-descriptions-item>
        <el-descriptions-item v-if="detail?.rejectReason" label="驳回原因" :span="2">
          <span class="danger-text">{{ detail?.rejectReason }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section__title" style="margin-top: 20px">
        明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span>
        <!-- M146：行快照的口径，历史单为空按含税（V110 列默认 INCLUSIVE） -->
        <el-tag size="small" :type="detailExclusive ? 'warning' : 'info'" effect="plain" style="margin-left: auto">
          单价{{ detailExclusive ? '不含税' : '含税' }}
        </el-tag>
      </div>
      <el-table :data="detail?.items" border size="small">
        <el-table-column label="物料" min-width="170">
          <template #default="{ row }">{{ row.materialCode ? `${row.materialCode} - ${row.materialName}` : row.materialId }}</template>
        </el-table-column>
        <el-table-column label="来源入库单" width="140">
          <template #default="{ row }">{{ row.receiveDocNo || '-' }}</template>
        </el-table-column>
        <el-table-column prop="batchNo" label="批次" width="100" show-overflow-tooltip />
        <el-table-column label="数量" width="85" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="单价" width="92" align="right">
          <template #default="{ row }">
            ¥ {{ $money(row.price) }}
            <div class="cell-sub">{{ row.taxRate ? (Number(row.taxRate) * 100).toFixed(0) + '%' : '不征税' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="金额" width="112" align="right">
          <template #default="{ row }">
            ¥ {{ $money(row.amount) }}
            <div v-if="row.taxAmount != null" class="cell-sub">税 {{ $money(row.taxAmount) }}</div>
          </template>
        </el-table-column>
      </el-table>

      <ApprovalTrace biz-type="PURCHASE_RETURN" :biz-id="detail?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { supplierApi, type BaseData } from '@/api/base'
import { warehouseApi } from '@/api/inventory'
import {
  listReturns, getReturn, listReturnableLines, createReturn, approveReturn, rejectReturn, deleteReturn,
  type PurchaseReturn, type ReturnableLine
} from '@/api/purchase'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'
import SerialNosEditor from '@/components/SerialNosEditor.vue'

/** 退货原因：与后端 PurchaseReturnService.REASONS 一致（不在范围内的值后端会拒） */
const REASON_LABEL: Record<string, string> = {
  QUALITY: '质量不合格',
  OVER_DELIVERY: '超量交货',
  WRONG_ITEM: '发错货',
  PRICE: '价格异议',
  OTHER: '其他'
}
const STATUS_LABEL: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '待审批', APPROVED: '已审核', REJECTED: '已驳回'
}
const STATUS_TAG: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger'
}

/** 可退行 + 本次退货数量（只在前端存在的编辑态） */
type DraftLine = ReturnableLine & { quantity?: number }

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<PurchaseReturn[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const supplierId = ref<string | undefined>()
const loading = ref(false)

const suppliers = ref<BaseData[]>([])
const warehouses = ref<BaseData[]>([])
const supplierMap = computed(() => Object.fromEntries(suppliers.value.map(s => [s.id!, s.name as string])))
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))

const formVisible = ref(false)
const saving = ref(false)
const lines = ref<DraftLine[]>([])
const lineKeyword = ref('')
const form = ref<{
  supplierId?: string; returnDate?: string; returnReason?: string; remark?: string
}>({})

const formQty = computed(() => lines.value.reduce((s, it) => s + (it.quantity || 0), 0))
const formAmount = computed(() => lines.value.reduce((s, it) => s + (it.quantity || 0) * Number(it.price || 0), 0))

const detailVisible = ref(false)
const detail = ref<PurchaseReturn | null>(null)

/** 详情合计（M144）：退货明细逐行带 tax_amount / net_amount，汇总即冲回进项税与不含税金额 */
const detailItems = computed<any[]>(() => (detail.value as any)?.items || [])
/** M146 单价口径：出库/入库/退货头没有 tax_mode 列，口径看行快照；历史行空 → 含税 */
const detailExclusive = computed(() => ((detail.value as any)?.items?.[0]?.taxMode) === 'EXCLUSIVE')
const detailTax = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.taxAmount) || 0), 0))
const detailNet = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.netAmount) || 0), 0))

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listReturns({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined, status: status.value || undefined,
      supplierId: supplierId.value
    })
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [sRes, wRes] = await Promise.all([
    supplierApi.list({ pageNum: 1, pageSize: 200 }),
    warehouseApi.list({ pageNum: 1, pageSize: 100 })
  ]) as any[]
  suppliers.value = sRes.records
  warehouses.value = wRes.records
}

function openCreate() {
  form.value = {
    supplierId: undefined,
    returnDate: new Date().toISOString().slice(0, 10),
    returnReason: 'QUALITY',
    remark: ''
  }
  lines.value = []
  lineKeyword.value = ''
  formVisible.value = true
}

async function loadReturnable() {
  if (!form.value.supplierId) {
    lines.value = []
    return
  }
  const rows = await listReturnableLines(form.value.supplierId, lineKeyword.value || undefined)
  lines.value = rows.map(r => ({ ...r, quantity: 0 }))
  if (rows.length === 0) {
    ElMessage.info('该供应商没有可退的入库行（只列已审核入库单里未退完的行）')
  }
}

async function save() {
  if (saving.value) return
  if (!form.value.supplierId) {
    ElMessage.warning('请先选择供应商')
    return
  }
  const picked = lines.value.filter(it => (it.quantity || 0) > 0)
  if (picked.length === 0) {
    ElMessage.warning('请至少填写一条退货数量大于 0 的明细')
    return
  }
  // 一张退货单只能一个仓库：行来自不同入库仓时后端会拒，这里先给出明确提示
  const warehouseIds = new Set(picked.map(it => it.warehouseId))
  if (warehouseIds.size > 1) {
    ElMessage.warning('选中的行来自不同入库仓，请按仓库拆成多张退货单（跨仓请先调拨）')
    return
  }
  saving.value = true
  try {
    await createReturn({
      supplierId: form.value.supplierId,
      warehouseId: picked[0].warehouseId,
      returnDate: form.value.returnDate,
      returnReason: form.value.returnReason,
      remark: form.value.remark,
      items: picked.map(it => ({
        receiveItemId: it.receiveItemId,
        quantity: it.quantity!,
        serialNos: it.serialNos || undefined
      }))
    })
    ElMessage.success('退货单已保存')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function doApproveRaw(row: PurchaseReturn) {
  // 取消会 reject，必须显式判断，否则「点取消也提示已审核」
  const ok = await ElMessageBox.confirm(
    `确认审核退货单「${row.docNo}」吗？审核后库存将减少、应付同步冲减`,
    '提示', { type: 'warning' }
  ).catch(() => null)
  if (!ok) return
  await approveReturn(row.id!)
  ElMessage.success('已审核，库存与应付已冲减')
  await load(pageNum.value)
}
const doApprove = rowLocked<any>('return-approve', doApproveRaw)

async function doReject(row: PurchaseReturn) {
  const input = await ElMessageBox.prompt(
    `驳回退货单「${row.docNo}」，请填写驳回原因`, '驳回', { inputPlaceholder: '驳回原因' }
  ).catch(() => null) as any
  if (!input) return
  await rejectReturn(row.id!, input.value)
  ElMessage.success('已驳回')
  await load(pageNum.value)
}

async function handleDeleteRaw(row: PurchaseReturn) {
  await ElMessageBox.confirm(`确定删除退货单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteReturn(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}
const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: PurchaseReturn) {
  const resp = await getReturn(row.id!)
  detail.value = { ...resp.order, items: resp.items }
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
.cell-sub {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.danger-text {
  color: var(--el-color-danger);
}
</style>
