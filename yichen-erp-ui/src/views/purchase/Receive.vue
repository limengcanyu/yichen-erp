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
        v-model="orderNo" placeholder="来源采购订单..." clearable
        style="width: 180px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('purchase:receive:edit')" type="primary" style="margin-left: auto" @click="openCreate">
        生成入库单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="入库单号" min-width="150" />
      <el-table-column label="采购订单" width="150">
        <template #default="{ row }">
          <el-button v-if="row.orderNo" link type="primary" @click="gotoOrder(row)">{{ row.orderNo }}</el-button>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="receiveDate" label="入库日期" width="120" />
      <el-table-column label="供应商" min-width="140">
        <template #default="{ row }">{{ supplierMap[row.supplierId] || row.supplierId }}</template>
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
            v-if="hasPerm('purchase:receive:audit') && row.status === 'DRAFT'"
            link type="success" :loading="isBusy('receive-approve:' + row.id)" @click="doApprove(row)"
          >审核入库</el-button>
          <el-button
            v-if="hasPerm('purchase:receive:delete') && row.status === 'DRAFT'"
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

    <!-- 生成入库单 -->
    <el-dialog v-model="formVisible" title="从采购订单生成入库单" width="760px" top="6vh">
      <div class="doc-section__title">单据信息</div>
      <el-form label-width="90px">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="采购订单" required>
              <el-select v-model="form.orderId" placeholder="选择已审核的采购订单" filterable style="width: 100%" @change="loadOrderItems">
                <el-option v-for="o in approvedOrders" :key="o.id" :label="`${o.docNo}（¥${$money(o.totalAmount)}）`" :value="o.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="入库仓库" required>
              <el-select v-model="form.warehouseId" style="width: 100%">
                <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>

      <div class="doc-section__title" style="margin-top: 6px">入库明细 <span class="count">{{ form.items.length }} 条</span></div>
      <el-table :data="form.items" border size="small">
        <el-table-column label="物料" min-width="180">
          <template #default="{ row }">{{ materialMap[row.materialId!] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="订单数量" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.orderQty) }}</template>
        </el-table-column>
        <el-table-column label="已收" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.receivedQty || 0) }}</template>
        </el-table-column>
        <el-table-column label="可收" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.orderQty - (row.receivedQty || 0)) }}</template>
        </el-table-column>
        <el-table-column label="本次入库" width="150">
          <template #default="{ row }">
            <el-input-number
              v-model="row.quantity" :min="0" :precision="4" :controls="false"
              :max="Number(row.orderQty - (row.receivedQty || 0))" style="width: 100%"
            />
          </template>
        </el-table-column>
        <!-- 批次与序列号同格：一行可能 100 台整机，序列号单独占一列会把别的列挤没（坑 59） -->
        <el-table-column label="批次 / 序列号" width="170">
          <template #default="{ row }">
            <el-input v-model="row.batchNo" size="small" placeholder="批次（不填入默认批）" maxlength="64" clearable />
            <SerialNosEditor v-model="row.serialNos" :quantity="row.quantity" />
          </template>
        </el-table-column>
        <!-- 批次属性（M16-C）：填了才会进批次档案，FEFO 与过期守卫才有数据可用 -->
        <el-table-column label="供应商批号" width="140">
          <template #default="{ row }">
            <el-input v-model="row.supplierBatchNo" placeholder="选填" maxlength="64" clearable />
          </template>
        </el-table-column>
        <el-table-column label="生产日期" width="150">
          <template #default="{ row }">
            <el-date-picker v-model="row.productionDate" type="date" value-format="YYYY-MM-DD"
                            placeholder="选填" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="失效日期" width="150">
          <template #default="{ row }">
            <el-date-picker v-model="row.expiryDate" type="date" value-format="YYYY-MM-DD"
                            placeholder="选填" style="width: 100%" />
          </template>
        </el-table-column>
      </el-table>
      <div class="doc-total">
        <span class="doc-total__label">本次入库总数量</span>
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
    <el-drawer v-model="detailVisible" :title="`入库单详情 - ${detail?.docNo || ''}`" size="560px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="detail?.status === 'APPROVED' ? 'success' : 'info'">
            {{ detail?.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="采购订单">{{ detail?.orderNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="供应商">{{ supplierMap[detail?.supplierId!] || detail?.supplierId }}</el-descriptions-item>
        <el-descriptions-item label="仓库">{{ warehouseMap[detail?.warehouseId!] || detail?.warehouseId }}</el-descriptions-item>
        <el-descriptions-item label="入库日期">{{ detail?.receiveDate }}</el-descriptions-item>
        <el-descriptions-item label="总数量">{{ $money(detail?.totalQty || 0) }}</el-descriptions-item>
        <!-- M144：合计口径 = 含税；不含税与进项税分列，便于和凭证三行对账 -->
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
        <el-table-column label="物料" min-width="160">
          <template #default="{ row }">{{ materialMap[row.materialId] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="数量" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="单价" width="96" align="right">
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
        <el-table-column prop="batchNo" label="批次 / 序列号" width="180" />
        <el-table-column prop="expiryDate" label="失效日期" width="105" />
      </el-table>

      <ApprovalTrace biz-type="PURCHASE_RECEIVE" :biz-id="detail?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import { materialApi, supplierApi, type BaseData } from '@/api/base'
import SerialNosEditor from '@/components/SerialNosEditor.vue'
import { warehouseApi } from '@/api/inventory'
import {
  listOrders, getOrder, listReceives, getReceive, createReceive, approveReceive, deleteReceive,
  type PurchaseReceive
} from '@/api/purchase'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

interface OrderRow { id?: number; docNo?: string; totalAmount?: number; status?: string }
interface DraftItem {
  orderItemId?: string; materialId?: string; orderQty: number; receivedQty?: number; quantity?: number
  /** 批次号（M16，可空）：空 = 落 DEFAULT 桶，与历史行为一致 */
  batchNo?: string
  /** 序列号清单（M65）：物料 tracking=SERIAL 时必填，个数必须等于本次入库数量 */
  serialNos?: string
  /** 批次属性（M16-C）：随入库一起落到批次档案 */
  supplierBatchNo?: string
  productionDate?: string
  expiryDate?: string
}

const router = useRouter()
const userStore = useUserStore()

/** 来源列点击：跳采购订单列表并带上关键字 */
function gotoOrder(row: PurchaseReceive) {
  if (!row.orderNo) return
  router.push({ path: '/purchase/orders', query: { keyword: row.orderNo } })
}
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<PurchaseReceive[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const orderNo = ref('')
const loading = ref(false)

const suppliers = ref<BaseData[]>([])
const warehouses = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const approvedOrders = ref<OrderRow[]>([])
const supplierMap = computed(() => Object.fromEntries(suppliers.value.map(s => [s.id!, s.name as string])))
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))
const materialMap = computed(() => Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

const formVisible = ref(false)
const saving = ref(false)
const form = ref<{ orderId?: string; warehouseId?: string; remark?: string; items: DraftItem[] }>({ items: [] })
const formTotal = computed(() => form.value.items.reduce((s, it) => s + (it.quantity || 0), 0))

const detailVisible = ref(false)
const detail = ref<PurchaseReceive | null>(null)

/**
 * 详情合计（M144）：明细里逐行有 net_amount / tax_amount，前端汇总即可。
 * 含税金额 = Σ金额（后端明细有 amount，兜底用 net + tax）。
 */
const detailItems = computed<any[]>(() => (detail.value as any)?.items || [])
/** M146 单价口径：出库/入库/退货头没有 tax_mode 列，口径看行快照；历史行空 → 含税 */
const detailExclusive = computed(() => ((detail.value as any)?.items?.[0]?.taxMode) === 'EXCLUSIVE')
const detailTax = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.taxAmount) || 0), 0))
const detailNet = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.netAmount) || 0), 0))
const detailGross = computed(() => detailItems.value.reduce((s, it) => s + (Number(it.amount) || 0), 0))

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listReceives({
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
  const [sRes, wRes, mRes, oRes] = await Promise.all([
    supplierApi.list({ pageNum: 1, pageSize: 200 }),
    warehouseApi.list({ pageNum: 1, pageSize: 100 }),
    materialApi.list({ pageNum: 1, pageSize: 200 }),
    listOrders({ pageNum: 1, pageSize: 100, status: 'APPROVED' })
  ]) as any[]
  suppliers.value = sRes.records
  warehouses.value = wRes.records
  materials.value = mRes.records
  approvedOrders.value = oRes.records
}

async function openCreate() {
  if (approvedOrders.value.length === 0) {
    ElMessage.warning('没有已审核的采购订单可入库')
    return
  }
  form.value = { orderId: undefined, warehouseId: warehouses.value[0]?.id, remark: '', items: [] }
  formVisible.value = true
}

async function loadOrderItems(orderId: string) {
  const resp = await getOrder(orderId) as any
  form.value.items = (resp.items || []).map((it: any) => ({
    orderItemId: it.id,
    materialId: it.materialId,
    orderQty: Number(it.quantity),
    receivedQty: Number(it.receivedQty || 0),
    quantity: Math.max(0, Number(it.quantity) - Number(it.receivedQty || 0))
  }))
}

async function save() {
  if (saving.value) return
  if (!form.value.orderId || !form.value.warehouseId) {
    ElMessage.warning('请选择采购订单和仓库')
    return
  }
  const items = form.value.items.filter(it => (it.quantity || 0) > 0)
  if (items.length === 0) {
    ElMessage.warning('请至少填写一条入库数量大于 0 的明细')
    return
  }
  saving.value = true
  try {
    await createReceive({ ...form.value, items } as any)
    ElMessage.success('入库单已保存')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function doApproveRaw(row: PurchaseReceive) {
  await ElMessageBox.confirm(`确认审核入库单「${row.docNo}」吗？审核后库存将增加`, '提示', { type: 'warning' })
  await approveReceive(row.id!)
  ElMessage.success('已入库')
  await load(pageNum.value)
}

const doApprove = rowLocked<any>('receive-approve', doApproveRaw)

async function handleDeleteRaw(row: PurchaseReceive) {
  await ElMessageBox.confirm(`确定删除入库单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteReceive(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: PurchaseReceive) {
  const resp = await getReceive(row.id!) as any
  detail.value = { ...resp.receive, items: resp.items }
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
</style>
