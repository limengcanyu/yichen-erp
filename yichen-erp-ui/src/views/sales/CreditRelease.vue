<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 140px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, code) in STATUS_TEXT" :key="code" :label="label" :value="code" />
      </el-select>
      <el-input
        v-model="keyword"
        placeholder="搜索单号 / 订单号 / 客户编码 / 名称..."
        clearable
        style="width: 300px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-button @click="load(1)">搜索</el-button>
      <el-button type="primary" :disabled="!canManage" style="margin-left: auto" @click="openCreate()">
        新建放行单
      </el-button>
    </div>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 12px"
      title="放行单只管「额度超限」这一道闸：审批通过且未过期时，指定订单的下单与出库可越过额度；客户逾期照拦（逾期要放行请调整客户的逾期拦截阈值）"
    />

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="放行单号" width="150" />
      <el-table-column label="客户" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="muted">{{ row.customerCode }}</span>
          {{ row.customerName }}
        </template>
      </el-table-column>
      <el-table-column prop="orderDocNo" label="销售订单" width="150" />
      <el-table-column label="放行金额" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.releaseAmount) }}</template>
      </el-table-column>
      <el-table-column label="本单金额" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.orderAmount) }}</template>
      </el-table-column>
      <el-table-column label="占用快照" width="185" align="right">
        <template #default="{ row }">
          <el-tooltip content="建单时的敞口与额度快照；之后额度或应收再变也不改这一行" placement="top">
            <span class="muted">敞口 ¥{{ $money(row.exposureAmount) }} / 额度 ¥{{ $money(row.limitAmount) }}</span>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column label="有效期至" width="112" align="center">
        <template #default="{ row }">
          <span :class="{ expired: row.status === 'APPROVED' && row.expired }">{{ row.validUntil }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100" align="center">
        <template #default="{ row }">
          <el-tag :type="statusTag(row)" size="small" effect="plain">{{ statusText(row) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="250" align="center" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button v-if="row.status === 'DRAFT' && canManage" link type="primary" @click="edit(row)">编辑</el-button>
          <el-button v-if="row.status === 'DRAFT' && canManage" link type="primary" @click="doSubmit(row)">提交</el-button>
          <el-button v-if="row.status === 'SUBMITTED' && canAudit" link type="success" @click="doApprove(row)">审批</el-button>
          <el-button v-if="row.status === 'SUBMITTED' && canAudit" link type="danger" @click="doReject(row)">驳回</el-button>
          <el-button v-if="canClose(row) && canManage" link type="warning" @click="doClose(row)">撤销</el-button>
          <el-button v-if="canDelete(row) && canManage" link type="danger" @click="doDelete(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      style="margin-top: 12px; justify-content: flex-end"
      layout="total, sizes, prev, pager, next"
      :total="total"
      :current-page="pageNum"
      :page-size="pageSize"
      :page-sizes="[10, 20, 50]"
      @current-change="load"
      @size-change="onSizeChange"
    />

    <!-- 建单 / 编辑 -->
    <el-dialog v-model="formVisible" width="560px" :title="form.id ? '编辑放行单' : '新建放行单'" :close-on-click-modal="false">
      <el-form :model="form" label-width="106px">
        <el-form-item label="销售订单" required>
          <el-select
            v-model="form.orderId"
            filterable
            remote
            reserve-keyword
            :remote-method="searchOrders"
            :loading="orderLoading"
            placeholder="输入订单号 / 客户搜索，只选草稿或已提交的订单"
            style="width: 100%"
          >
            <el-option v-for="o in orderOptions" :key="o.id" :label="orderLabel(o)" :value="o.id!" />
          </el-select>
          <div class="hint">一张订单同时只能有一张在途（已提交/已审批）的放行单</div>
        </el-form-item>
        <el-form-item label="有效期至" required>
          <el-date-picker
            v-model="form.validUntil"
            type="date"
            value-format="YYYY-MM-DD"
            :disabled-date="disabledDate"
            style="width: 100%"
          />
          <div class="hint">最长 30 天；过期后无需人工处理，重新申请即可（旧单自动关闭）</div>
        </el-form-item>
        <el-form-item label="放行理由" required>
          <el-input
            v-model="form.reason"
            type="textarea"
            :rows="3"
            maxlength="200"
            show-word-limit
            placeholder="至少 4 个字，写清为什么这笔可以超额发货（审批人要看这个）"
          />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" maxlength="200" placeholder="选填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" title="放行单详情" size="560px">
      <template v-if="detail">
        <div class="doc-head">
          <span class="doc-head__no">{{ detail.docNo }}</span>
          <el-tag :type="statusTag(detail)" size="small" effect="plain">{{ statusText(detail) }}</el-tag>
        </div>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="客户">
            {{ detail.customerCode }} {{ detail.customerName }}
          </el-descriptions-item>
          <el-descriptions-item label="销售订单">{{ detail.orderDocNo }}</el-descriptions-item>
          <el-descriptions-item label="放行金额">¥ {{ $money(detail.releaseAmount) }}</el-descriptions-item>
          <el-descriptions-item label="本单金额">¥ {{ $money(detail.orderAmount) }}</el-descriptions-item>
          <el-descriptions-item label="建单敞口">¥ {{ $money(detail.exposureAmount) }}</el-descriptions-item>
          <el-descriptions-item label="当时额度">¥ {{ $money(detail.limitAmount) }}</el-descriptions-item>
          <el-descriptions-item label="有效期至">{{ detail.validUntil }}</el-descriptions-item>
          <el-descriptions-item label="审批时间">{{ detail.approvedAt || '—' }}</el-descriptions-item>
          <el-descriptions-item label="关闭时间">{{ detail.closedAt || '—' }}</el-descriptions-item>
          <el-descriptions-item label="关闭原因">{{ detail.closeReason || '—' }}</el-descriptions-item>
          <el-descriptions-item label="放行理由" :span="2">{{ detail.reason }}</el-descriptions-item>
          <el-descriptions-item label="备注" :span="2">{{ detail.remark || '—' }}</el-descriptions-item>
          <el-descriptions-item label="创建">{{ detail.createdTime }}</el-descriptions-item>
          <el-descriptions-item label="最近修改">{{ detail.updatedTime || '—' }}</el-descriptions-item>
        </el-descriptions>
      </template>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import {
  listCreditReleases, getCreditRelease, createCreditRelease, updateCreditRelease,
  submitCreditRelease, approveCreditRelease, rejectCreditRelease, closeCreditRelease, deleteCreditRelease,
  listSalesOrders, type CreditRelease, type SalesOrder
} from '@/api/sales'

const userStore = useUserStore()
const route = useRoute()

const canManage = computed(() => userStore.hasPermission('sales:credit-release:manage'))
const canAudit = computed(() => userStore.hasPermission('sales:credit-release:audit'))

const STATUS_TEXT: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '审批中', APPROVED: '已审批', REJECTED: '已驳回', CLOSED: '已关闭'
}

function statusText(row: CreditRelease) {
  if (row.status === 'APPROVED') return row.expired ? '已过期' : '生效中'
  return STATUS_TEXT[row.status || ''] || row.status || ''
}
function statusTag(row: CreditRelease) {
  if (row.status === 'APPROVED') return row.expired ? 'info' : 'success'
  if (row.status === 'SUBMITTED') return 'warning'
  if (row.status === 'REJECTED') return 'danger'
  return 'info'
}
function canClose(row: CreditRelease) {
  return row.status === 'APPROVED' || row.status === 'DRAFT' || row.status === 'REJECTED'
}
function canDelete(row: CreditRelease) {
  return row.status === 'DRAFT' || row.status === 'REJECTED'
}

const records = ref<CreditRelease[]>([])
const total = ref(0)
const loading = ref(false)
const pageNum = ref(1)
const pageSize = ref(20)
const status = ref<string>('')
const keyword = ref('')

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listCreditReleases({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      status: status.value || undefined,
      keyword: keyword.value || undefined
    })
    records.value = data.records || []
    total.value = Number(data.total || 0)
  } finally {
    loading.value = false
  }
}
function onSizeChange(size: number) {
  pageSize.value = size
  load(1)
}

// ---------------- 建单 ----------------
const formVisible = ref(false)
const saving = ref(false)
const orderLoading = ref(false)
const orderOptions = ref<SalesOrder[]>([])
const form = ref<{ id?: string; orderId?: string; validUntil?: string; reason: string; remark?: string }>({
  reason: ''
})

function orderLabel(o: SalesOrder) {
  return `${o.docNo} · ¥${Number(o.totalAmount || 0).toFixed(2)} · ${STATUS_TEXT[o.status || ''] || o.status}`
}

async function searchOrders(kw: string) {
  orderLoading.value = true
  try {
    const data = (await listSalesOrders({ pageNum: 1, pageSize: 20, keyword: kw || undefined })) as any
    // 只允许 DRAFT / SUBMITTED（已审批的订单不再需要放行）
    orderOptions.value = (data.records || []).filter((o: SalesOrder) =>
      o.status === 'DRAFT' || o.status === 'SUBMITTED')
  } finally {
    orderLoading.value = false
  }
}

/** 默认 +7 天，限定今天 ~ 今天+30（与后端 normalizeValidUntil 一致） */
function plusDays(n: number) {
  const d = new Date()
  d.setDate(d.getDate() + n)
  return d.toISOString().slice(0, 10)
}
function disabledDate(d: Date) {
  const today = new Date()
  today.setHours(0, 0, 0, 0)
  const max = new Date()
  max.setDate(max.getDate() + 30)
  max.setHours(23, 59, 59, 999)
  return d.getTime() < today.getTime() || d.getTime() > max.getTime()
}

function openCreate(order?: { id: string; docNo?: string; totalAmount?: number; status?: string }) {
  form.value = { orderId: order?.id, validUntil: plusDays(7), reason: '', remark: '' }
  orderOptions.value = order
    ? [{ id: order.id, docNo: order.docNo, totalAmount: order.totalAmount, status: order.status } as SalesOrder]
    : []
  if (!order) searchOrders('')
  formVisible.value = true
}

function edit(row: CreditRelease) {
  form.value = {
    id: row.id,
    orderId: row.orderId,
    validUntil: row.validUntil,
    reason: row.reason || '',
    remark: row.remark
  }
  orderOptions.value = [{ id: row.orderId, docNo: row.orderDocNo } as SalesOrder]
  formVisible.value = true
}

async function save() {
  if (!form.value.orderId) return ElMessage.warning('请选择销售订单')
  saving.value = true
  try {
    const payload = {
      orderId: form.value.orderId!,
      validUntil: form.value.validUntil,
      reason: form.value.reason,
      remark: form.value.remark
    }
    if (form.value.id) await updateCreditRelease(form.value.id, payload)
    else await createCreditRelease(payload)
    ElMessage.success('已保存草稿，提交后进入审批')
    formVisible.value = false
    load()
  } catch {
    // 校验/业务错误已由 request 拦截器弹提示，这里只需保住弹窗内容让用户改
  } finally {
    saving.value = false
  }
}

// ---------------- 动作 ----------------
async function doSubmit(row: CreditRelease) {
  try {
    await submitCreditRelease(row.id!)
    ElMessage.success('已提交，等待审批')
    load(pageNum.value)
  } catch { /* 提示已由拦截器给出 */ }
}
async function doApprove(row: CreditRelease) {
  try {
    await ElMessageBox.confirm(
      `确认放行订单 ${row.orderDocNo}，放行金额 ¥${Number(row.releaseAmount || 0).toFixed(2)}（有效期至 ${row.validUntil}）？`,
      '审批放行单', { type: 'warning' })
    await approveCreditRelease(row.id!)
    ElMessage.success('已审批，订单现在可以下单与出库')
    load(pageNum.value)
  } catch { /* 取消或失败，提示已由拦截器给出 */ }
}
async function doReject(row: CreditRelease) {
  try {
    const { value } = await ElMessageBox.prompt('驳回理由（审批意见必填）', '驳回放行单', {
      inputPlaceholder: '例如：这笔客户已经在走诉讼，不能放', inputValidator: (v: string) => (v && v.trim().length >= 2) || '至少 2 个字'
    })
    await rejectCreditRelease(row.id!, value!)
    ElMessage.success('已驳回')
    load(pageNum.value)
  } catch { /* 取消或失败，提示已由拦截器给出 */ }
}
async function doClose(row: CreditRelease) {
  try {
    const { value } = await ElMessageBox.prompt('撤销理由（必填，会记入台账）', '撤销放行单', {
      inputPlaceholder: '例如：客户已先付了一部分款，额度够了', inputValidator: (v: string) => (v && v.trim().length >= 2) || '至少 2 个字'
    })
    await closeCreditRelease(row.id!, value!)
    ElMessage.success('已撤销，订单回到额度管控')
    load(pageNum.value)
  } catch { /* 取消或失败，提示已由拦截器给出 */ }
}
async function doDelete(row: CreditRelease) {
  try {
    await ElMessageBox.confirm(`删除草稿 / 驳回状态的放行单 ${row.docNo}？`, '删除', { type: 'warning' })
    await deleteCreditRelease(row.id!)
    ElMessage.success('已删除')
    load(pageNum.value)
  } catch { /* 取消或失败，提示已由拦截器给出 */ }
}

// ---------------- 详情 ----------------
const detailVisible = ref(false)
const detail = ref<CreditRelease | null>(null)
async function openDetail(row: CreditRelease) {
  detail.value = await getCreditRelease(row.id!)
  detailVisible.value = true
}

onMounted(async () => {
  await load()
  // 订单页「申请放行」跳过来：带 orderId 直接开建单弹窗
  const orderId = route.query.orderId as string | undefined
  if (orderId && canManage.value) {
    openCreate({
      id: orderId,
      docNo: route.query.orderNo as string | undefined,
      totalAmount: route.query.amount ? Number(route.query.amount) : undefined,
      status: 'DRAFT'
    })
  }
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}
.muted {
  color: var(--el-text-color-secondary);
  margin-right: 4px;
}
.expired {
  color: var(--el-color-danger);
  text-decoration: line-through;
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.5;
  margin-top: 4px;
}
.doc-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}
.doc-head__no {
  font-size: 16px;
  font-weight: 600;
}
</style>
