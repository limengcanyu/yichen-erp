<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="搜索单据号..." clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已审核" value="APPROVED" />
      </el-select>
      <el-input
        v-model="orderNo" placeholder="来源销售订单..." clearable
        style="width: 180px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('sales:delivery:edit')" type="primary" style="margin-left: auto" @click="openCreate">
        生成出库单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="出库单号" min-width="150" />
      <el-table-column label="销售订单" width="150">
        <template #default="{ row }">
          <el-button v-if="row.orderNo" link type="primary" @click="gotoOrder(row)">{{ row.orderNo }}</el-button>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="deliveryDate" label="出库日期" width="120" />
      <el-table-column label="客户" min-width="140">
        <template #default="{ row }">{{ customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="仓库" min-width="110">
        <template #default="{ row }">{{ warehouseMap[row.warehouseId] || row.warehouseId }}</template>
      </el-table-column>
      <el-table-column label="总数量" width="110" align="right">
        <template #default="{ row }">{{ $money(row.totalQty || 0) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'APPROVED' ? 'success' : 'info'">
            {{ row.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="auditTime" label="审核时间" width="160">
        <template #default="{ row }">{{ (row.auditTime || '-').replace('T', ' ').slice(0, 19) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="200" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('sales:delivery:audit') && row.status === 'DRAFT'"
            link type="success" :loading="isBusy('delivery-approve:' + row.id)" @click="doApprove(row)"
          >审核出库</el-button>
          <el-button
            v-if="hasPerm('sales:delivery:delete') && row.status === 'DRAFT'"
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

    <!-- 生成出库单 -->
    <el-dialog v-model="formVisible" title="从销售订单生成出库单" width="760px" top="6vh">
      <div class="doc-section__title">单据信息</div>
      <el-form label-width="90px">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="销售订单" required>
              <el-select v-model="form.orderId" placeholder="选择已审核的销售订单" filterable style="width: 100%" @change="loadOrderItems">
                <el-option v-for="o in approvedOrders" :key="o.id" :label="`${o.docNo}（¥${$money(o.totalAmount)}）`" :value="o.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="出库仓库" required>
              <el-select v-model="form.warehouseId" style="width: 100%">
                <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>

      <div class="doc-section__title" style="margin-top: 6px">出库明细 <span class="count">{{ form.items.length }} 条</span></div>
      <el-table :data="form.items" border size="small">
        <el-table-column label="物料" min-width="180">
          <template #default="{ row }">{{ materialMap[row.materialId!] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="订单数量" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.orderQty) }}</template>
        </el-table-column>
        <el-table-column label="已发" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.deliveredQty || 0) }}</template>
        </el-table-column>
        <el-table-column label="可发" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.orderQty - (row.deliveredQty || 0)) }}</template>
        </el-table-column>
        <el-table-column label="批次 / 序列号" width="180">
          <template #default="{ row }">
            <el-select
              v-model="row.batchNo" clearable filterable allow-create default-first-option size="small"
              placeholder="自动（FIFO）" style="width: 100%" @focus="refreshBatches(row)"
            >
              <el-option
                v-for="b in batchOptions[row.materialId!] || []" :key="b.batchNo"
                :label="`${b.batchNo}（余 ${$qty(b.quantity)}）`" :value="b.batchNo"
              />
            </el-select>
            <!-- 序列号物料出库必须逐件指定（禁止跨批自动分配），填了就以它为准 -->
            <SerialNosEditor v-model="row.serialNos" :quantity="row.quantity" />
          </template>
        </el-table-column>
        <el-table-column label="本次出库" width="150">
          <template #default="{ row }">
            <el-input-number
              v-model="row.quantity" :min="0" :precision="4" :controls="false"
              :max="Number(row.orderQty - (row.deliveredQty || 0))" style="width: 100%"
            />
          </template>
        </el-table-column>
      </el-table>
      <div class="doc-total">
        <span class="doc-total__label">本次出库总数量</span>
        <span class="doc-total__value">{{ $money(formTotal) }}</span>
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
    <el-drawer v-model="detailVisible" :title="`出库单详情 - ${detail?.docNo || ''}`" size="720px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="detail?.status === 'APPROVED' ? 'success' : 'info'">
            {{ detail?.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="销售订单">{{ detail?.orderNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="客户">{{ customerMap[detail?.customerId!] || detail?.customerId }}</el-descriptions-item>
        <el-descriptions-item label="仓库">{{ warehouseMap[detail?.warehouseId!] || detail?.warehouseId }}</el-descriptions-item>
        <el-descriptions-item label="出库日期">{{ detail?.deliveryDate }}</el-descriptions-item>
        <el-descriptions-item label="总数量">{{ $money(detail?.totalQty || 0) }}</el-descriptions-item>
        <!-- M145：合计口径 = 含税；不含税与销项税分列，便于和凭证收入组三行对账 -->
        <el-descriptions-item label="含税金额">{{ $money(detailGross) }}</el-descriptions-item>
        <el-descriptions-item label="其中税额">
          <span :class="{ muted: !detailTax }">{{ detailTax ? $money(detailTax) : '无（历史单）' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="不含税金额">{{ detailNet ? $money(detailNet) : '-' }}</el-descriptions-item>
        <el-descriptions-item label="备注">{{ detail?.remark || '-' }}</el-descriptions-item>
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
          <template #default="{ row }">{{ materialMap[row.materialId] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="批次" width="130">
          <template #default="{ row }">{{ row.serialNos || row.batchNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="数量" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="单价" width="84" align="right">
          <template #default="{ row }">
            {{ $money(row.price) }}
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

      <ApprovalTrace biz-type="SALES_DELIVERY" :biz-id="detail?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import { materialApi, customerApi, type BaseData } from '@/api/base'
import { listStocks, warehouseApi } from '@/api/inventory'
import {
  listSalesOrders, getSalesOrder, listDeliveries, getDelivery, createDelivery, approveDelivery, deleteDelivery,
  type SalesDelivery
} from '@/api/sales'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'
import SerialNosEditor from '@/components/SerialNosEditor.vue'

interface OrderRow { id?: number; docNo?: string; totalAmount?: number; status?: string }
interface DraftItem {
  orderItemId?: string; materialId?: string; orderQty: number; deliveredQty?: number; quantity?: number
  /** M16-B：出库批次，空 = 按 DEFAULT 优先 → 建账最早自动分配（FIFO） */
  batchNo?: string | null
  /** 序列号清单（M65）：物料 tracking=SERIAL 时必填，个数必须等于本次出库数量 */
  serialNos?: string
}

const router = useRouter()
const userStore = useUserStore()

/** 来源列点击：跳销售订单列表并带上关键字 */
function gotoOrder(row: SalesDelivery) {
  if (!row.orderNo) return
  router.push({ path: '/sales/orders', query: { keyword: row.orderNo } })
}
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<SalesDelivery[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const orderNo = ref('')
const loading = ref(false)

const customers = ref<BaseData[]>([])
const warehouses = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const approvedOrders = ref<OrderRow[]>([])
const customerMap = computed(() => Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))
const materialMap = computed(() => Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

const formVisible = ref(false)
const saving = ref(false)
const form = ref<{ orderId?: string; warehouseId?: string; remark?: string; items: DraftItem[] }>({ items: [] })
const formTotal = computed(() => form.value.items.reduce((s, it) => s + (it.quantity || 0), 0))

const detailVisible = ref(false)
const detail = ref<SalesDelivery | null>(null)

/**
 * 详情合计（M145）：明细逐行有 net_amount / tax_amount，前端汇总即可。
 * 含税金额 = Σ 行金额（历史行兜底就是它自己）。
 */
const detailItems = computed<any[]>(() => (detail.value as any)?.items || [])
/** M146 单价口径：出库/入库/退货头没有 tax_mode 列，口径看行快照；历史行空 → 含税 */
const detailExclusive = computed(() => ((detail.value as any)?.items?.[0]?.taxMode) === 'EXCLUSIVE')
const detailTax = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.taxAmount) || 0), 0))
const detailNet = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.netAmount) || 0), 0))
const detailGross = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.amount) || 0), 0))

/** 批次下拉：按「物料 + 仓库」拉台账，未填批次 = 审核时 FIFO 自动分配 */
const batchOptions = ref<Record<string, Array<{ batchNo: string; quantity: number }>>>({})
async function refreshBatches(row: DraftItem) {
  if (!row.materialId || !form.value.warehouseId) return
  const data = await listStocks({
    pageNum: 1, pageSize: 100, materialId: row.materialId, warehouseId: form.value.warehouseId
  }) as any
  batchOptions.value[row.materialId] = (data.records || [])
    .filter((r: any) => Number(r.quantity) > 0 || r.batchNo === row.batchNo)
    .map((r: any) => ({ batchNo: r.batchNo, quantity: Number(r.quantity) }))
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listDeliveries({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined, status: status.value || undefined,
      orderNo: orderNo.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [cRes, wRes, mRes, oRes] = await Promise.all([
    customerApi.list({ pageNum: 1, pageSize: 200 }),
    warehouseApi.list({ pageNum: 1, pageSize: 100 }),
    materialApi.list({ pageNum: 1, pageSize: 200 }),
    listSalesOrders({ pageNum: 1, pageSize: 100, status: 'APPROVED' })
  ]) as any[]
  customers.value = cRes.records
  warehouses.value = wRes.records
  materials.value = mRes.records
  approvedOrders.value = oRes.records
}

async function openCreate() {
  if (approvedOrders.value.length === 0) {
    ElMessage.warning('没有已审核的销售订单可出库')
    return
  }
  form.value = { orderId: undefined, warehouseId: warehouses.value[0]?.id, remark: '', items: [] }
  formVisible.value = true
}

async function loadOrderItems(orderId: string) {
  const resp = await getSalesOrder(orderId) as any
  form.value.items = (resp.items || []).map((it: any) => ({
    orderItemId: it.id,
    materialId: it.materialId,
    orderQty: Number(it.quantity),
    deliveredQty: Number(it.deliveredQty || 0),
    quantity: Math.max(0, Number(it.quantity) - Number(it.deliveredQty || 0)),
    batchNo: null
  }))
}

async function save() {
  if (saving.value) return
  if (!form.value.orderId || !form.value.warehouseId) {
    ElMessage.warning('请选择销售订单和仓库')
    return
  }
  const items = form.value.items.filter(it => (it.quantity || 0) > 0)
    .map(it => ({ ...it, batchNo: it.batchNo || null }))
  if (items.length === 0) {
    ElMessage.warning('请至少填写一条出库数量大于 0 的明细')
    return
  }
  saving.value = true
  try {
    await createDelivery({ ...form.value, items } as any)
    ElMessage.success('出库单已保存')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function doApproveRaw(row: SalesDelivery) {
  await ElMessageBox.confirm(`确认审核出库单「${row.docNo}」吗？审核后库存将扣减`, '提示', { type: 'warning' })
  await approveDelivery(row.id!)
  ElMessage.success('已出库')
  await load(pageNum.value)
}

const doApprove = rowLocked<any>('delivery-approve', doApproveRaw)

async function handleDeleteRaw(row: SalesDelivery) {
  await ElMessageBox.confirm(`确定删除出库单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteDelivery(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: SalesDelivery) {
  const resp = await getDelivery(row.id!) as any
  detail.value = { ...resp.delivery, items: resp.items }
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
</style>
