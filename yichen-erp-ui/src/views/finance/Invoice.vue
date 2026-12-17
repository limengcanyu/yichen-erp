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
        <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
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
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button v-if="hasPerm('fin:invoice:issue') && row.status === 'DRAFT'" link type="primary" @click="openIssue(row)">开票</el-button>
          <el-button v-if="hasPerm('fin:invoice:void') && row.status === 'ISSUED'" link type="danger" :loading="isBusy('invoice-void:' + row.id)" @click="voidRow(row)">作废</el-button>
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

    <el-dialog v-model="createVisible" title="登记发票草稿" width="520px">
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
        <el-form-item label="发票金额" required>
          <el-input-number v-model="createForm.amount" :min="0.01" :max="selectedRemaining" :precision="2"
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
      </el-form>
      <template #footer>
        <el-button @click="issueVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveIssue">确认开票</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="detailVisible" :title="`发票详情 - ${current?.docNo || ''}`" size="520px">
      <el-descriptions :column="1" border>
        <el-descriptions-item label="发票类型">{{ current?.invoiceType === 'OUTPUT' ? '销项发票' : '进项发票' }}</el-descriptions-item>
        <el-descriptions-item v-if="current?.purchaseOrderNo" label="来源采购订单">{{ current?.purchaseOrderNo }}</el-descriptions-item>
        <el-descriptions-item label="来源单据">{{ current?.sourceNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="往来单位">{{ current ? partnerName(current) : '-' }}</el-descriptions-item>
        <el-descriptions-item label="价税合计">¥ {{ $money(current?.amount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="税局发票号码">{{ current?.invoiceNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="发票抬头">{{ current?.invoiceTitle || '-' }}</el-descriptions-item>
        <el-descriptions-item label="纳税人识别号">{{ current?.taxNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="开票日期">{{ current?.invoiceDate || '-' }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ STATUS[current?.status || ''] || current?.status }}</el-descriptions-item>
        <el-descriptions-item label="备注">{{ current?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { customerApi, supplierApi, type BaseData } from '@/api/base'
import {
  listInvoices, listReceivables, listPayables, createInvoice, issueInvoice, voidInvoice,
  type InvoiceRecord, type ArapRecord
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
const loading = ref(false)
const saving = ref(false)
const receivables = ref<ArapRecord[]>([])
const payables = ref<ArapRecord[]>([])
const customers = ref<BaseData[]>([])
const suppliers = ref<BaseData[]>([])

const customerMap = computed(() => Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))
const supplierMap = computed(() => Object.fromEntries(suppliers.value.map(s => [s.id!, s.name as string])))

interface TargetOption { id: number; docNo: string; partnerName: string; remaining: number }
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
const createForm = ref<{ invoiceType: 'OUTPUT' | 'INPUT'; targetId?: number; amount?: number; remark?: string }>({ invoiceType: 'OUTPUT' })
const issueVisible = ref(false)
const issueForm = ref<{ invoiceNo: string; invoiceTitle?: string; taxNo?: string; invoiceDate?: string }>({ invoiceNo: '' })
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
      purchaseOrderNo: invoiceType.value === 'INPUT' ? (purchaseOrderNo.value || undefined) : undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally { loading.value = false }
}

function openCreate() {
  createForm.value = { invoiceType: 'OUTPUT' }
  createVisible.value = true
}

async function saveCreate() {
  if (saving.value) return
  if (!createForm.value.targetId) { ElMessage.warning('请选择关联应收单或应付单'); return }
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
  issueForm.value = { invoiceNo: '' }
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

function openDetail(row: InvoiceRecord) {
  current.value = row
  detailVisible.value = true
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

onMounted(() => Promise.all([load(), loadTargets()]))
</script>

<style scoped>
.amount { color: var(--el-color-primary); font-weight: 600; }
</style>
