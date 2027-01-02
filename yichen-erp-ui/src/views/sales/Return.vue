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
        <el-option label="已作废" value="CLOSED" />
      </el-select>
      <el-select v-model="customerId" placeholder="全部客户" clearable filterable style="width: 190px; margin-right: 12px" @change="load(1)">
        <el-option v-for="c in customers" :key="c.id" :label="c.name as string" :value="c.id!" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('sales:return:edit')" type="primary" style="margin-left: auto" @click="openCreate">
        新建退货单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="退货单号" min-width="150" />
      <el-table-column label="客户" min-width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.customerName || customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="退货仓" min-width="120">
        <template #default="{ row }">{{ row.warehouseName || warehouseMap[row.warehouseId] || row.warehouseId }}</template>
      </el-table-column>
      <el-table-column label="来源出库单" min-width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.deliveryDocNo || '-' }}</template>
      </el-table-column>
      <el-table-column prop="returnDate" label="退货日期" width="115" />
      <el-table-column label="原因" width="110">
        <template #default="{ row }">{{ REASON_LABEL[row.returnReason] || '-' }}</template>
      </el-table-column>
      <el-table-column label="总数量" width="95" align="right">
        <template #default="{ row }">{{ $qty(row.totalQty || 0) }}</template>
      </el-table-column>
      <el-table-column label="退货金额" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="退货成本" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalCost || 0) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAG[row.status] || 'info'">{{ STATUS_LABEL[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="240" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('sales:return:audit') && (row.status === 'DRAFT' || row.status === 'SUBMITTED')"
            link type="success" :loading="isBusy('return-approve:' + row.id)" @click="doApprove(row)"
          >{{ row.status === 'DRAFT' ? '审核' : '审批通过' }}</el-button>
          <el-button
            v-if="hasPerm('sales:return:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('return-reject:' + row.id)" @click="doReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('sales:return:audit') && row.status === 'APPROVED'"
            link type="info" :loading="isBusy('return-close:' + row.id)" @click="doClose(row)"
          >作废</el-button>
          <el-button
            v-if="hasPerm('sales:return:delete') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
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

    <!-- 新建退货单：先选来源出库单（一张单只挂一张出库单），再勾可退行 -->
    <el-dialog v-model="formVisible" title="新建销售退货单" width="920px" top="6vh">
      <el-form label-width="100px">
        <el-row :gutter="16">
          <el-col :span="10">
            <el-form-item label="来源出库单" required>
              <el-select
                v-model="form.deliveryId" placeholder="选择已审核出库单（可输单号过滤）"
                filterable style="width: 100%" @change="loadReturnable"
              >
                <el-option
                  v-for="d in deliveries" :key="d.id!" :value="d.id!"
                  :label="`${d.docNo}（${customerMap[d.customerId!] || d.customerId}）`"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="7">
            <el-form-item label="退货日期">
              <el-date-picker v-model="form.returnDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="7">
            <el-form-item label="退货原因">
              <el-select v-model="form.returnReason" style="width: 100%">
                <el-option v-for="(label, code) in REASON_LABEL" :key="code" :label="label" :value="code" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row v-if="pickedDelivery" :gutter="16">
          <el-col :span="10">
            <el-form-item label="客户">
              <span class="readonly">{{ customerMap[pickedDelivery.customerId!] || pickedDelivery.customerId }}</span>
            </el-form-item>
          </el-col>
          <el-col :span="14">
            <el-form-item label="退货仓">
              <span class="readonly">{{ warehouseMap[pickedDelivery.warehouseId!] || pickedDelivery.warehouseId }}</span>
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>

      <el-alert
        type="info" :closable="false" show-icon
        title="退货单价与批次只能来自原出库行：售价冲应收与收入，成本回冲存货与主营业务成本；退到别的仓请先调拨"
      />

      <div class="doc-section__title" style="margin-top: 10px">
        可退出库行 <span class="count">{{ lines.length }} 条</span>
        <el-input
          v-model="lineKeyword" placeholder="物料编码 / 名称" clearable size="small"
          style="width: 240px; margin-left: 12px"
          @keyup.enter="loadReturnable()" @clear="loadReturnable()"
        />
      </div>
      <el-table :data="lines" border size="small" max-height="360">
        <el-table-column prop="deliveryDocNo" label="出库单" width="145" />
        <el-table-column label="物料" min-width="180">
          <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
        </el-table-column>
        <el-table-column label="批次 / 序列号" width="165">
          <template #default="{ row }">
            <div class="cell-sub">{{ row.batchNo || '默认批' }}</div>
            <!-- 原出库行若逐件出，批次串就是序列号串；退几件就填几个号（留空则按原桶整件回补） -->
            <SerialNosEditor v-model="row.serialNos" :quantity="row.quantity" />
          </template>
        </el-table-column>
        <el-table-column label="已出库" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.outboundQty) }}</template>
        </el-table-column>
        <el-table-column label="已退" width="80" align="right">
          <template #default="{ row }">{{ $qty(row.returnedQty) }}</template>
        </el-table-column>
        <el-table-column label="可退" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.returnableQty) }}</template>
        </el-table-column>
        <el-table-column label="售价" width="95" align="right">
          <template #default="{ row }">¥ {{ $money(row.price) }}</template>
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

      <el-form label-width="100px" style="margin-top: 8px">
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
    <el-drawer v-model="detailVisible" :title="`退货单详情 - ${detail?.docNo || ''}`" size="920px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="STATUS_TAG[detail?.status || ''] || 'info'">
            {{ STATUS_LABEL[detail?.status || ''] || detail?.status }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="客户">{{ detail?.customerName || detail?.customerId }}</el-descriptions-item>
        <el-descriptions-item label="退货仓">{{ detail?.warehouseName || detail?.warehouseId }}</el-descriptions-item>
        <el-descriptions-item label="来源出库单">{{ detail?.deliveryDocNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="退货日期">{{ detail?.returnDate }}</el-descriptions-item>
        <el-descriptions-item label="原因">{{ REASON_LABEL[detail?.returnReason || ''] || '-' }}</el-descriptions-item>
        <el-descriptions-item label="总数量">{{ $qty(detail?.totalQty || 0) }}</el-descriptions-item>
        <el-descriptions-item label="退货金额（冲应收）">
          ¥ {{ $money(detail?.totalAmount || 0) }}
          <!-- M145：冲应收的是含税合计，销项税按来源出库行税率反向冲减 -->
          <span class="cell-sub">含税 · 其中销项税 ¥ {{ $money(detailTax) }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="退货成本（回冲 COGS）">¥ {{ $money(detail?.totalCost || 0) }}</el-descriptions-item>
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
        <el-table-column label="物料" min-width="150">
          <template #default="{ row }">{{ row.materialCode ? `${row.materialCode} - ${row.materialName}` : row.materialId }}</template>
        </el-table-column>
        <el-table-column prop="batchNo" label="批次" width="100" show-overflow-tooltip />
        <el-table-column label="数量" width="80" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="售价" width="86" align="right">
          <template #default="{ row }">
            ¥ {{ $money(row.price) }}
            <div class="cell-sub">{{ row.taxRate ? (Number(row.taxRate) * 100).toFixed(0) + '%' : '不征税' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="金额" width="96" align="right">
          <template #default="{ row }">
            ¥ {{ $money(row.amount) }}
            <div v-if="row.netAmount != null" class="cell-sub">净 {{ $money(row.netAmount) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="税额" width="90" align="right">
          <template #default="{ row }">
            <span v-if="row.taxAmount != null">{{ $money(row.taxAmount) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="成本单价" width="96" align="right">
          <template #default="{ row }">{{ row.unitCost === null || row.unitCost === undefined ? '-' : '¥ ' + $money(row.unitCost) }}</template>
        </el-table-column>
        <el-table-column label="成本金额" width="104" align="right">
          <template #default="{ row }">{{ row.costAmount === null || row.costAmount === undefined ? '-' : '¥ ' + $money(row.costAmount) }}</template>
        </el-table-column>
      </el-table>

      <ApprovalTrace biz-type="SALES_RETURN" :biz-id="detail?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { customerApi, type BaseData } from '@/api/base'
import { warehouseApi } from '@/api/inventory'
import {
  listSalesReturns, getSalesReturn, listSalesReturnableLines, createSalesReturn,
  approveSalesReturn, rejectSalesReturn, closeSalesReturn, deleteSalesReturn,
  listDeliveries, type SalesReturn, type SalesReturnableLine, type SalesDelivery
} from '@/api/sales'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'
import SerialNosEditor from '@/components/SerialNosEditor.vue'

/** 退货原因：与后端 SalesReturnService.REASONS 一致（不在范围内的值后端会拒） */
const REASON_LABEL: Record<string, string> = {
  QUALITY: '质量不合格',
  WRONG_ITEM: '发错货',
  OVER_DELIVERY: '超量发货',
  PRICE: '价格异议',
  OTHER: '其他'
}
const STATUS_LABEL: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '待审批', APPROVED: '已审核', REJECTED: '已驳回', CLOSED: '已作废'
}
const STATUS_TAG: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger', CLOSED: 'info'
}

/** 可退行 + 本次退货数量（只在前端存在的编辑态） */
type DraftLine = SalesReturnableLine & { quantity?: number }

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<SalesReturn[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const customerId = ref<string | undefined>()
const loading = ref(false)

const customers = ref<BaseData[]>([])
const warehouses = ref<BaseData[]>([])
const customerMap = computed(() => Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))

const formVisible = ref(false)
const saving = ref(false)
const deliveries = ref<SalesDelivery[]>([])
const lines = ref<DraftLine[]>([])
const lineKeyword = ref('')
const form = ref<{
  deliveryId?: string; returnDate?: string; returnReason?: string; remark?: string
}>({})

/** 选中出库单：客户与仓库由它决定，不给用户改（跨客户/跨仓要拆单） */
const pickedDelivery = computed(() => deliveries.value.find(d => d.id === form.value.deliveryId) || null)

const formQty = computed(() => lines.value.reduce((s, it) => s + (it.quantity || 0), 0))
const formAmount = computed(() => lines.value.reduce((s, it) => s + (it.quantity || 0) * Number(it.price || 0), 0))

const detailVisible = ref(false)
const detail = ref<SalesReturn | null>(null)
/** M146 单价口径：出库/入库/退货头没有 tax_mode 列，口径看行快照；历史行空 → 含税 */
const detailExclusive = computed(() => ((detail.value as any)?.items?.[0]?.taxMode) === 'EXCLUSIVE')

/** 详情销项税合计（M145）：逐行有 tax_amount 时才有值，历史行（未拆分）合计为 0 */
const detailTax = computed(() =>
  ((detail.value as any)?.items || []).reduce((sum: number, it: any) => sum + (Number(it.taxAmount) || 0), 0))

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listSalesReturns({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined, status: status.value || undefined,
      customerId: customerId.value
    })
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [cRes, wRes, dRes] = await Promise.all([
    customerApi.list({ pageNum: 1, pageSize: 200 }),
    warehouseApi.list({ pageNum: 1, pageSize: 100 }),
    listDeliveries({ pageNum: 1, pageSize: 200, status: 'APPROVED' })
  ]) as any[]
  customers.value = cRes.records
  warehouses.value = wRes.records
  deliveries.value = dRes.records || []
}

function openCreate() {
  form.value = {
    deliveryId: undefined,
    returnDate: new Date().toISOString().slice(0, 10),
    returnReason: 'QUALITY',
    remark: ''
  }
  lines.value = []
  lineKeyword.value = ''
  formVisible.value = true
}

async function loadReturnable() {
  if (!form.value.deliveryId) {
    lines.value = []
    return
  }
  const rows = await listSalesReturnableLines(form.value.deliveryId, lineKeyword.value || undefined)
  lines.value = rows.map(r => ({ ...r, quantity: 0 }))
  if (rows.length === 0) {
    ElMessage.info('该出库单没有可退的行（只列已审核出库单里未退完的行）')
  }
}

async function save() {
  if (saving.value) return
  if (!form.value.deliveryId || !pickedDelivery.value) {
    ElMessage.warning('请先选择来源出库单')
    return
  }
  const picked = lines.value.filter(it => (it.quantity || 0) > 0)
  if (picked.length === 0) {
    ElMessage.warning('请至少填写一条退货数量大于 0 的明细')
    return
  }
  saving.value = true
  try {
    await createSalesReturn({
      deliveryId: form.value.deliveryId,
      customerId: pickedDelivery.value.customerId,
      warehouseId: pickedDelivery.value.warehouseId,
      returnDate: form.value.returnDate,
      returnReason: form.value.returnReason,
      remark: form.value.remark,
      items: picked.map(it => ({
        deliveryItemId: it.deliveryItemId,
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

async function doApproveRaw(row: SalesReturn) {
  // 取消会 reject，必须显式判断，否则「点取消也提示已审核」
  const ok = await ElMessageBox.confirm(
    `确认审核退货单「${row.docNo}」吗？审核后库存回增、应收冲减，收入与成本同步回冲`,
    '提示', { type: 'warning' }
  ).catch(() => null)
  if (!ok) return
  await approveSalesReturn(row.id!)
  ElMessage.success('已审核，库存、应收与凭证已处理')
  await load(pageNum.value)
}
const doApprove = rowLocked<any>('return-approve', doApproveRaw)

async function doReject(row: SalesReturn) {
  const input = await ElMessageBox.prompt(
    `驳回退货单「${row.docNo}」，请填写驳回原因`, '驳回', { inputPlaceholder: '驳回原因' }
  ).catch(() => null) as any
  if (!input) return
  await rejectSalesReturn(row.id!, input.value)
  ElMessage.success('已驳回')
  await load(pageNum.value)
}

async function doCloseRaw(row: SalesReturn) {
  const ok = await ElMessageBox.confirm(
    `作废退货单「${row.docNo}」？作废只置状态，不回滚已发生的库存、应收与凭证（要回滚请做反向业务）`,
    '提示', { type: 'warning' }
  ).catch(() => null)
  if (!ok) return
  await closeSalesReturn(row.id!)
  ElMessage.success('已作废')
  await load(pageNum.value)
}
const doClose = rowLocked<any>('return-close', doCloseRaw)

async function handleDeleteRaw(row: SalesReturn) {
  await ElMessageBox.confirm(`确定删除退货单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteSalesReturn(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}
const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: SalesReturn) {
  const resp = await getSalesReturn(row.id!)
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
.readonly {
  color: var(--el-text-color-regular);
}
</style>
