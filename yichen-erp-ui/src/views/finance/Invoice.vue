<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="invoiceType" placeholder="全部类型" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="销项发票" value="OUTPUT" />
        <el-option label="进项发票" value="INPUT" />
      </el-select>
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已开票" value="ISSUED" />
        <el-option label="已作废" value="VOID" />
      </el-select>
      <el-select v-model="direction" placeholder="全部方向" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="正常票" value="NORMAL" />
        <el-option label="红字票" value="RED" />
      </el-select>
      <el-input v-if="invoiceType === 'INPUT'" v-model="purchaseOrderNo" placeholder="来源采购订单号..." clearable
        style="width: 200px; margin-right: 12px" @keyup.enter="load(1)" @clear="load(1)" />
      <el-input v-model="keyword" placeholder="搜索发票单号/税局号码..." clearable style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-button @click="load(1)">查询</el-button>
      <el-button v-if="hasPerm('fin:invoice:issue')" type="primary" style="margin-left: auto" @click="openCreate">登记发票</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="发票单号" min-width="155" />
      <el-table-column label="类型" width="100">
        <template #default="{ row }">
          <el-tag :type="row.invoiceType === 'OUTPUT' ? 'primary' : 'success'">{{ row.invoiceType === 'OUTPUT' ? '销项' : '进项' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="方向" width="90">
        <template #default="{ row }">
          <el-tag v-if="row.direction === 'RED'" type="danger">红字</el-tag>
          <span v-else class="muted">正常</span>
        </template>
      </el-table-column>
      <el-table-column label="原发票" min-width="155">
        <template #default="{ row }">{{ row.originalDocNo || '-' }}</template>
      </el-table-column>
      <el-table-column prop="sourceNo" label="来源单据" min-width="150" />
      <el-table-column label="采购订单" min-width="150">
        <template #default="{ row }">
          <el-link v-if="row.purchaseOrderNo" type="primary" @click="goPurchaseOrder(row.purchaseOrderNo)">
            {{ row.purchaseOrderNo }}
          </el-link>
          <span v-else>-</span>
        </template>
      </el-table-column>
      <el-table-column label="往来单位" min-width="140">
        <template #default="{ row }">{{ partnerName(row) }}</template>
      </el-table-column>
      <el-table-column label="价税合计" width="130" align="right">
        <template #default="{ row }">
          <span :class="{ 'red-amount': row.direction === 'RED' }">
            {{ row.direction === 'RED' ? '-' : '' }}¥ {{ $money(row.amount || 0) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="价差" width="120" align="right">
        <template #default="{ row }">
          <span v-if="!row.priceDiffAmount">—</span>
          <span v-else :class="row.priceDiffAmount > 0 ? 'diff-up' : 'diff-down'">
            {{ row.priceDiffAmount > 0 ? '+' : '-' }}¥ {{ $money(Math.abs(row.priceDiffAmount)) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column prop="invoiceNo" label="税局发票号码" min-width="170" />
      <el-table-column prop="invoiceDate" label="开票日期" width="120" />
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ISSUED' ? 'success' : row.status === 'VOID' ? 'danger' : 'info'">
            {{ STATUS[row.status] || row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="230" fixed="right">
        <template #default="{ row }">
          <el-button v-if="hasPerm('fin:invoice:issue') && row.status === 'DRAFT'" link type="primary" @click="openIssue(row)">开票</el-button>
          <el-button v-if="hasPerm('fin:invoice:red') && row.status === 'ISSUED' && row.direction !== 'RED'"
            link type="warning" @click="openRed(row)">红冲</el-button>
          <el-tooltip v-if="row.status === 'ISSUED' && !isCurrentMonth(row.invoiceDate)" content="跨月发票只能红冲，不能作废" placement="top">
            <span><el-button link disabled>作废</el-button></span>
          </el-tooltip>
          <el-button v-else-if="hasPerm('fin:invoice:void') && row.status === 'ISSUED'" link type="danger"
            :loading="isBusy('invoice-void:' + row.id)" @click="voidRow(row)">作废</el-button>
          <el-button link @click="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total"
      :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <el-dialog v-model="createVisible" title="登记发票草稿" :width="byLine ? '940px' : '520px'">
      <el-form :model="createForm" label-width="100px">
        <el-form-item label="发票类型" required>
          <el-select v-model="createForm.invoiceType" style="width: 100%" @change="createForm.targetId = undefined">
            <el-option label="销项发票（关联应收）" value="OUTPUT" />
            <el-option label="进项发票（关联应付）" value="INPUT" />
          </el-select>
        </el-form-item>
        <el-form-item label="关联单据" required>
          <el-select v-model="createForm.targetId" filterable style="width: 100%" placeholder="选择应收单/应付单">
            <el-option v-for="item in targetOptions" :key="item.id" :value="item.id"
              :label="`${item.docNo} / ${item.partnerName} / 可开 ¥${$money(item.remaining)}`" />
          </el-select>
        </el-form-item>
        <el-form-item label="可开额度">
          <span class="amount">¥ {{ $money(selectedRemaining) }}</span>
        </el-form-item>
        <el-form-item v-if="createForm.invoiceType === 'INPUT' && createForm.targetId" label="按入库行登记">
          <el-switch v-model="byLine" @change="onByLineChange" />
          <span class="muted" style="margin-left: 8px">按入库单行带出数量，行级核销（订单行 → 入库行 → 发票行）</span>
        </el-form-item>
        <el-form-item v-if="byLine" label="入库行">
          <el-table :data="receiveLines" size="small" border style="width: 100%">
            <el-table-column label="物料" min-width="150">
              <template #default="{ row }">{{ materialLabel(row.materialId) }}</template>
            </el-table-column>
            <el-table-column label="入库" width="76" align="right">
              <template #default="{ row }">{{ $qty(row.quantity) }}</template>
            </el-table-column>
            <el-table-column label="已开票" width="76" align="right">
              <template #default="{ row }">{{ $qty(row.invoicedQty || 0) }}</template>
            </el-table-column>
            <el-table-column label="本次数量" width="130">
              <template #default="{ row }">
                <el-input-number v-model="row.editableQty" :min="0" :max="openQty(row)" :precision="4"
                  :controls="false" size="small" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="单价" width="120">
              <template #default="{ row }">
                <el-input-number v-model="row.editablePrice" :min="0" :precision="4"
                  :controls="false" size="small" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="金额" width="110" align="right">
              <template #default="{ row }">¥ {{ $money((row.editableQty || 0) * (row.editablePrice || 0)) }}</template>
            </el-table-column>
          </el-table>
        </el-form-item>
        <el-form-item v-if="byLine" label="行合计">
          <span class="amount">¥ {{ $money(lineTotal) }}</span>
        </el-form-item>
        <el-form-item v-else label="发票金额" required>
          <el-input-number v-model="createForm.amount" :min="0.01" :precision="2" :max="selectedRemaining > 0 ? selectedRemaining : undefined"
            :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="createForm.remark" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <el-alert title="此处登记业务草稿；开票时才需要填写税局发票号码。收入/成本凭证已由出入库审核生成，不会重复记账。"
        type="info" :closable="false" show-icon />
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveCreate">保存草稿</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="issueVisible" title="发票开票" width="520px">
      <el-form :model="issueForm" label-width="110px">
        <el-form-item label="发票单号">{{ current?.docNo }}</el-form-item>
        <el-form-item label="价税合计">¥ {{ $money(current?.amount || 0) }}</el-form-item>
        <el-form-item label="税局发票号码" required>
          <el-input v-model="issueForm.invoiceNo" maxlength="64" placeholder="请输入真实发票号码" />
        </el-form-item>
        <el-form-item label="发票抬头"><el-input v-model="issueForm.invoiceTitle" maxlength="200" /></el-form-item>
        <el-form-item label="纳税人识别号"><el-input v-model="issueForm.taxNo" maxlength="64" /></el-form-item>
        <el-form-item label="开票日期">
          <el-date-picker v-model="issueForm.invoiceDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item v-if="isInputSettleable" label="少开结清">
          <el-checkbox v-model="issueForm.finalSettle">本次开票后不再补开，差额入 1404 材料成本差异</el-checkbox>
        </el-form-item>
        <el-alert v-if="settleHint" type="warning" :closable="false" show-icon :title="settleHint" style="margin-bottom: 8px" />
      </el-form>
      <template #footer>
        <el-button @click="issueVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveIssue">确认开票</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="redVisible" title="开具红字发票" width="760px">
      <el-alert type="info" :closable="false" show-icon
        title="红字发票只冲金额：不改原发票状态、不生成凭证、不动退货单。跨月冲销必须走红字，不能作废原票。" />
      <el-descriptions :column="3" border size="small" style="margin-top: 12px">
        <el-descriptions-item label="原发票号">{{ redForm.original?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="原发票金额">¥ {{ $money(redForm.original?.amount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="本次红冲">¥ {{ $money(redTotal) }}</el-descriptions-item>
      </el-descriptions>
      <el-table v-if="redForm.rows.length" :data="redForm.rows" border size="small" style="margin-top: 12px">
        <el-table-column label="物料" min-width="150">
          <template #default="{ row }">{{ materialLabel(row.materialId) }}</template>
        </el-table-column>
        <el-table-column label="原数量" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.maxQty) }}</template>
        </el-table-column>
        <el-table-column label="红冲数量" width="130">
          <template #default="{ row }">
            <el-input-number v-model="row.quantity" :min="0" :max="row.maxQty" :precision="4"
              :controls="false" size="small" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="原单价" width="110" align="right">
          <template #default="{ row }">{{ $price(row.price) }}</template>
        </el-table-column>
        <el-table-column label="红冲金额" width="120" align="right">
          <template #default="{ row }">¥ {{ $money((row.quantity || 0) * (row.price || 0)) }}</template>
        </el-table-column>
      </el-table>
      <el-alert v-else type="warning" :closable="false" show-icon style="margin-top: 12px"
        title="原发票是按总额登记的（没有明细行），将整单全额红冲。" />
      <el-form label-width="90px" style="margin-top: 12px">
        <el-form-item label="备注"><el-input v-model="redForm.remark" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="redVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="redForm.rows.length > 0 && redTotal <= 0" @click="saveRed">生成红字草稿</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="detailVisible" :title="`发票详情 - ${current?.docNo || ''}`" size="520px">
      <el-descriptions :column="1" border>
        <el-descriptions-item label="发票类型">{{ current?.invoiceType === 'OUTPUT' ? '销项发票' : '进项发票' }}</el-descriptions-item>
        <el-descriptions-item label="方向">
          <el-tag v-if="current?.direction === 'RED'" type="danger">红字发票</el-tag>
          <span v-else>正常发票</span>
        </el-descriptions-item>
        <el-descriptions-item v-if="current?.originalDocNo" label="原发票号">{{ current?.originalDocNo }}</el-descriptions-item>
        <el-descriptions-item v-if="current?.purchaseOrderNo" label="来源采购订单">{{ current?.purchaseOrderNo }}</el-descriptions-item>
        <el-descriptions-item label="来源单据">{{ current?.sourceNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="往来单位">{{ current ? partnerName(current) : '-' }}</el-descriptions-item>
        <el-descriptions-item label="价税合计">¥ {{ $money(current?.amount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="价差（1404）">
          <span v-if="!current?.priceDiffAmount">—</span>
          <span v-else :class="current.priceDiffAmount > 0 ? 'diff-up' : 'diff-down'">
            {{ current.priceDiffAmount > 0 ? '超支 +' : '节约 ' }}¥ {{ $money(Math.abs(current.priceDiffAmount)) }}
          </span>
        </el-descriptions-item>
        <el-descriptions-item label="税局发票号码">{{ current?.invoiceNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="发票抬头">{{ current?.invoiceTitle || '-' }}</el-descriptions-item>
        <el-descriptions-item label="纳税人识别号">{{ current?.taxNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="开票日期">{{ current?.invoiceDate || '-' }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ STATUS[current?.status || ''] || current?.status }}</el-descriptions-item>
        <el-descriptions-item label="备注">{{ current?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <template v-if="current?.items?.length">
        <div class="doc-section" style="margin-top: 18px">
          <div class="doc-section__title">发票明细 <span class="count">{{ current.items.length }} 行</span></div>
          <el-table :data="current.items" border size="small">
            <el-table-column prop="lineNo" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="150">
              <template #default="{ row }">{{ materialLabel(row.materialId) }}</template>
            </el-table-column>
            <el-table-column label="数量" width="90" align="right">
              <template #default="{ row }">{{ $qty(row.quantity) }}</template>
            </el-table-column>
            <el-table-column label="单价" width="90" align="right">
              <template #default="{ row }">{{ $price(row.price) }}</template>
            </el-table-column>
            <el-table-column label="金额" width="110" align="right">
              <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
            </el-table-column>
          </el-table>
        </div>
      </template>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { customerApi, supplierApi, materialApi, type BaseData } from '@/api/base'
import {
  listInvoices, listInvoiceReceiveLines, listReceivables, listPayables, createInvoice, issueInvoice, voidInvoice, getInvoice,
  createRedInvoice, type InvoiceRecord, type ArapRecord, type ReceiveLine
} from '@/api/finance'
import { isBusy, rowLocked } from '@/utils/actionLock'

const STATUS: Record<string, string> = { DRAFT: '草稿', ISSUED: '已开票', VOID: '已作废' }
const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<InvoiceRecord[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const invoiceType = ref('')
const status = ref('')
const keyword = ref('')
const purchaseOrderNo = ref('')
const direction = ref('')
const loading = ref(false)
const saving = ref(false)
const receivables = ref<ArapRecord[]>([])
const payables = ref<ArapRecord[]>([])
const customers = ref<BaseData[]>([])
const suppliers = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])

/** 进项按入库行开票（M12-K-B） */
type EditableLine = ReceiveLine & { editableQty?: number; editablePrice?: number }
const byLine = ref(false)
const receiveLines = ref<EditableLine[]>([])

const customerMap = computed(() => Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))
const materialMap = computed(() => Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))
const lineTotal = computed(() => receiveLines.value.reduce((sum, r) => sum + (r.editableQty || 0) * (r.editablePrice || 0), 0))
const supplierMap = computed(() => Object.fromEntries(suppliers.value.map(s => [s.id!, s.name as string])))

interface TargetOption { id: string; docNo: string; partnerName: string; remaining: number }
const targetOptions = computed<TargetOption[]>(() => {
  const source = createForm.value.invoiceType === 'OUTPUT' ? receivables.value : payables.value
  return source.map(item => ({
    id: item.id!,
    docNo: item.docNo || '',
    partnerName: createForm.value.invoiceType === 'OUTPUT'
      ? (customerMap.value[item.customerId!] || String(item.customerId))
      : (supplierMap.value[item.supplierId!] || String(item.supplierId)),
    remaining: Math.max(0, Number(item.amount || 0) - Number(item.invoicedAmount || 0))
  })).filter(item => item.remaining > 0)
})
const selectedRemaining = computed(() => targetOptions.value.find(item => item.id === createForm.value.targetId)?.remaining || 0)

const createVisible = ref(false)
const createForm = ref<{ invoiceType: 'OUTPUT' | 'INPUT'; targetId?: string; amount?: number; remark?: string }>({ invoiceType: 'OUTPUT' })
const issueVisible = ref(false)
const issueForm = ref<{ invoiceNo: string; invoiceTitle?: string; taxNo?: string; invoiceDate?: string; finalSettle?: boolean }>({ invoiceNo: '' })
/** M104：进项发票可以声明「少开结清」，把发票额与应付剩余额的差额一次结进 1404 */
const isInputSettleable = computed(() => current.value?.invoiceType === 'INPUT')
const settleHint = computed(() => {
  if (!isInputSettleable.value || !issueForm.value.finalSettle) return ''
  return '本次为最后一张发票：发票额低于应付剩余额时差额记 1404 节约；高于剩余额时按超支记（容差为应付额的 10%）。'
})
const current = ref<InvoiceRecord | null>(null)
const detailVisible = ref(false)

const router = useRouter()

function goPurchaseOrder(orderNo: string) {
  router.push({ path: '/purchase/orders', query: { keyword: orderNo } })
}

function partnerName(row: InvoiceRecord) {
  return row.invoiceType === 'OUTPUT'
    ? (customerMap.value[row.partnerId!] || String(row.partnerId || '-'))
    : (supplierMap.value[row.partnerId!] || String(row.partnerId || '-'))
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listInvoices({
      pageNum: pageNum.value, pageSize,
      invoiceType: invoiceType.value || undefined, status: status.value || undefined, keyword: keyword.value || undefined,
      direction: (direction.value || undefined) as any,
      purchaseOrderNo: invoiceType.value === 'INPUT' ? (purchaseOrderNo.value || undefined) : undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally { loading.value = false }
}

function materialLabel(id?: number) {
  return (id != null && materialMap.value[id]) || String(id ?? '-')
}

/** 入库行剩余可开票数量 */
function openQty(row: EditableLine) {
  return Math.max(0, Number(row.quantity || 0) - Number(row.invoicedQty || 0))
}

async function loadReceiveLines() {
  if (!createForm.value.targetId) { receiveLines.value = []; return }
  try {
    const rows = await listInvoiceReceiveLines(createForm.value.targetId) as unknown as ReceiveLine[]
    receiveLines.value = (rows || []).map(r => ({
      ...r,
      editableQty: 0,
      editablePrice: Number(r.price || 0)
    }))
  } catch {
    receiveLines.value = []
  }
}

function onByLineChange(value: boolean | string | number) {
  if (value) {
    loadReceiveLines()
  } else {
    receiveLines.value = []
  }
}

function openCreate() {
  createForm.value = { invoiceType: 'OUTPUT' }
  byLine.value = false
  receiveLines.value = []
  createVisible.value = true
}

async function saveCreate() {
  if (saving.value) return
  if (!createForm.value.targetId) { ElMessage.warning('请选择关联应收单或应付单'); return }
  if (byLine.value) {
    const items = receiveLines.value
      .filter(r => (r.editableQty || 0) > 0)
      .map(r => ({ receiveItemId: r.receiveItemId, quantity: r.editableQty!, price: r.editablePrice }))
    if (!items.length) { ElMessage.warning('请至少填写一行的开票数量'); return }
    if (lineTotal.value <= 0) { ElMessage.warning('行合计必须大于 0'); return }
    if (lineTotal.value > selectedRemaining.value) { ElMessage.warning('行合计超过可开额度'); return }
    saving.value = true
    try {
      await createInvoice({
        invoiceType: 'INPUT', targetId: createForm.value.targetId!, remark: createForm.value.remark, items
      })
      ElMessage.success('发票草稿登记成功（按入库行）')
      createVisible.value = false
      byLine.value = false
      receiveLines.value = []
      await Promise.all([load(pageNum.value), loadTargets()])
    } finally { saving.value = false }
    return
  }
  if (!createForm.value.amount || createForm.value.amount <= 0) { ElMessage.warning('发票金额必须大于 0'); return }
  if (createForm.value.amount > selectedRemaining.value) { ElMessage.warning('发票金额超过可开额度'); return }
  saving.value = true
  try {
    await createInvoice(createForm.value as any)
    ElMessage.success('发票草稿登记成功')
    createVisible.value = false
    await Promise.all([load(pageNum.value), loadTargets()])
  } finally { saving.value = false }
}

function openIssue(row: InvoiceRecord) {
  current.value = row
  issueForm.value = { invoiceNo: '', finalSettle: false }
  issueVisible.value = true
}

async function saveIssue() {
  if (saving.value) return
  if (!issueForm.value.invoiceNo.trim()) { ElMessage.warning('请输入税局发票号码'); return }
  saving.value = true
  try {
    await issueInvoice(current.value!.id!, { ...issueForm.value, invoiceNo: issueForm.value.invoiceNo.trim() })
    ElMessage.success('开票成功')
    issueVisible.value = false
    await Promise.all([load(pageNum.value), loadTargets()])
  } finally { saving.value = false }
}

async function voidRowRaw(row: InvoiceRecord) {
  try {
    await ElMessageBox.confirm(`确认作废发票 ${row.invoiceNo || row.docNo}？作废后将释放关联单据的开票额度。`, '发票作废', { type: 'warning' })
  } catch { return }
  saving.value = true
  try {
    await voidInvoice(row.id!)
    ElMessage.success('发票已作废')
    await Promise.all([load(pageNum.value), loadTargets()])
  } finally { saving.value = false }
}

const voidRow = rowLocked<any>('invoice-void', voidRowRaw)

/** 红冲（M46）：按原发票行填数量，默认全额 */
const redVisible = ref(false)
const redForm = ref<{
  original?: InvoiceRecord
  rows: { originalItemId: string; materialId?: string; quantity: number; price: number; maxQty: number }[]
  remark?: string
}>({ rows: [] })
const redTotal = computed(() => redForm.value.rows.reduce((sum, r) => sum + Number(r.quantity || 0) * Number(r.price || 0), 0))

function isCurrentMonth(date?: string) {
  if (!date) return false
  const now = new Date()
  const ym = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`
  return date.slice(0, 7) === ym
}

async function openRed(row: InvoiceRecord) {
  let detail = row
  if (!row.items?.length) {
    try {
      detail = { ...row, ...(await getInvoice(row.id!) as unknown as InvoiceRecord) }
    } catch { /* 明细拉取失败按整单红冲 */ }
  }
  redForm.value = {
    original: detail,
    rows: (detail.items || []).map(it => ({
      originalItemId: it.id!,
      materialId: it.materialId,
      quantity: Number(it.quantity || 0),
      price: Number(it.price || 0),
      maxQty: Number(it.quantity || 0)
    })),
    remark: ''
  }
  redVisible.value = true
}

async function saveRed() {
  if (saving.value) return
  const original = redForm.value.original
  if (!original?.id) return
  const body: Parameters<typeof createRedInvoice>[0] = {
    originalInvoiceId: original.id,
    remark: redForm.value.remark || undefined
  }
  if (redForm.value.rows.length) {
    if (redTotal.value <= 0) { ElMessage.warning('红冲数量必须大于 0'); return }
    body.amount = Number(redTotal.value.toFixed(4))
    body.items = redForm.value.rows.map(r => ({
      originalItemId: r.originalItemId,
      quantity: Number(r.quantity || 0),
      amount: Number((Number(r.quantity || 0) * r.price).toFixed(4))
    })).filter(it => it.quantity > 0)
  }
  saving.value = true
  try {
    await createRedInvoice(body)
    ElMessage.success('红字发票草稿已生成，请点「开票」填写税局号码')
    redVisible.value = false
    await load(pageNum.value)
  } finally { saving.value = false }
}

async function openDetail(row: InvoiceRecord) {
  current.value = row
  detailVisible.value = true
  // 列表行不含明细，打开抽屉后再拉详情补 items（失败只丢明细，不影响基础信息）
  if (!row.items?.length) {
    try {
      const detail = (await getInvoice(row.id!)) as unknown as InvoiceRecord
      if (current.value?.id === row.id) current.value = { ...row, ...detail }
    } catch { /* 明细拉取失败静默 */ }
  }
}

async function loadMaterials() {
  const res = await materialApi.list({ pageNum: 1, pageSize: 300 }) as any
  materials.value = res.records || []
}

async function loadTargets() {
  const [ar, ap, cs, ss] = await Promise.all([
    listReceivables({ pageNum: 1, pageSize: 200 }),
    listPayables({ pageNum: 1, pageSize: 200 }),
    customerApi.list({ pageNum: 1, pageSize: 200 }),
    supplierApi.list({ pageNum: 1, pageSize: 200 })
  ]) as any[]
  receivables.value = ar.records || []
  payables.value = ap.records || []
  customers.value = cs.records || []
  suppliers.value = ss.records || []
}

onMounted(() => Promise.all([load(), loadTargets(), loadMaterials()]))
</script>

<style scoped>
.amount { color: var(--el-color-primary); font-weight: 600; }
.red-amount { color: var(--el-color-danger); }

.diff-up {
  color: var(--el-color-danger);
}

.diff-down {
  color: var(--el-color-success);
}
</style>
