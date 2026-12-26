<template>
  <el-card>
    <div class="metrics-flex">
      <div class="metric">
        <div class="metric-label">未冲抵余额合计</div>
        <div class="metric-value">¥ {{ $money(balanceTotal) }}</div>
        <div class="metric-sub">{{ balanceRows.length }} 个供应商还压着预付</div>
      </div>
      <div class="metric">
        <div class="metric-label">本期登记（筛选结果）</div>
        <div class="metric-value">¥ {{ $money(pageAmountTotal) }}</div>
        <div class="metric-sub">只算当前页 {{ records.length }} 张单</div>
      </div>
      <div class="metric">
        <div class="metric-label">已冲抵（当前页）</div>
        <div class="metric-value">¥ {{ $money(pageAppliedTotal) }}</div>
        <div class="metric-sub">冲抵进应付的「已付」，不重复计</div>
      </div>
    </div>

    <div class="toolbar">
      <el-input v-model="keyword" placeholder="搜索预付单号/委外单号..." clearable style="width: 240px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-select v-model="supplierId" placeholder="全部供应商" clearable filterable style="width: 200px" @change="load(1)">
        <el-option v-for="s in suppliers" :key="s.id" :label="s.name as string" :value="s.id!" />
      </el-select>
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px" @change="load(1)">
        <el-option label="未冲抵" value="OPEN" />
        <el-option label="部分冲抵" value="PARTIAL" />
        <el-option label="已冲完" value="CLOSED" />
        <el-option label="已作废" value="VOID" />
      </el-select>
      <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD" unlink-panels
        start-placeholder="预付起始" end-placeholder="预付截止" style="width: 250px" @change="load(1)" />
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('fin:prepayment:create')" type="primary" @click="openCreate">登记预付</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="预付单号" width="150" />
      <el-table-column label="供应商" min-width="160">
        <template #default="{ row }">{{ row.supplierName || supplierMap[row.supplierId] || row.supplierId }}</template>
      </el-table-column>
      <el-table-column prop="prepayDate" label="预付日期" width="105" />
      <el-table-column label="金额" width="115" align="right">
        <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
      </el-table-column>
      <el-table-column label="已冲抵" width="115" align="right">
        <template #default="{ row }">¥ {{ $money(row.appliedAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="未冲抵" width="115" align="right">
        <template #default="{ row }">
          <span class="remain">¥ {{ $money(Number(row.amount || 0) - Number(row.appliedAmount || 0)) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="方式" width="70">
        <template #default="{ row }">{{ METHOD[row.method] || row.method }}</template>
      </el-table-column>
      <el-table-column label="关联委外单" width="140">
        <template #default="{ row }">
          <span v-if="row.bizNo">{{ row.bizNo }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="95">
        <template #default="{ row }">
          <el-tag :type="STATUS_TYPE[row.status] || 'info'">{{ STATUS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button v-if="hasPerm('fin:prepayment:apply') && row.status !== 'VOID' && row.status !== 'CLOSED'"
            link type="primary" @click="openApply(row)">冲抵</el-button>
          <el-button v-if="hasPerm('fin:prepayment:void') && row.status === 'OPEN'"
            link type="danger" @click="doVoid(row)">作废</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total"
      :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <div class="hint">
      预付款是「付了钱还没有应付可挂」的那笔钱：登记即记账（借 1123 预付账款 / 贷 现金或银行），
      之后冲抵应付时记（借 2202 / 贷 1123）。冲抵额算进应付的「已付」，所以结算页不会多出一个数。
      关联委外单只做追溯，不限制只能冲这张单的应付。
    </div>

    <!-- 登记 -->
    <el-dialog v-model="createVisible" title="登记预付款" width="520px">
      <el-form :model="form" label-width="95px">
        <el-form-item label="供应商" required>
          <el-select v-model="form.supplierId" filterable style="width: 100%">
            <el-option v-for="s in suppliers" :key="s.id" :label="s.name as string" :value="s.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="预付金额" required>
          <el-input-number v-model="form.amount" :min="0.01" :precision="2" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="预付日期">
          <el-date-picker v-model="form.prepayDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="付款方式">
          <el-select v-model="form.method" style="width: 100%">
            <el-option label="银行转账" value="BANK" />
            <el-option label="现金" value="CASH" />
            <el-option label="其他" value="OTHER" />
          </el-select>
        </el-form-item>
        <el-form-item label="关联委外单">
          <el-select v-model="form.bizNo" clearable filterable placeholder="可不选（只做追溯）" style="width: 100%"
            @change="onPickSubcontract">
            <el-option v-for="s in subcontracts" :key="s.id" :label="`${s.docNo} · ${s.supplierName || ''}`" :value="s.docNo!" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="form.remark" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <div class="hint">预付日期决定凭证日期；落在已关账期间会被拒绝，请先反关账或改日期。</div>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">确认登记</el-button>
      </template>
    </el-dialog>

    <!-- 冲抵 -->
    <el-dialog v-model="applyVisible" title="用预付款冲抵应付" width="620px">
      <el-form label-width="95px">
        <el-form-item label="预付单">
          {{ view?.prepayment?.docNo }} · 未冲抵 ¥ {{ $money(view?.unappliedAmount || 0) }}
        </el-form-item>
        <el-form-item label="应付单" required>
          <el-select v-model="applyForm.payableId" filterable style="width: 100%" placeholder="该供应商的未结应付">
            <el-option v-for="p in view?.payables || []" :key="p.id"
              :label="`${p.docNo} · ${p.sourceNo || p.bizType} · 未结 ¥${$money(p.unpaidAmount || 0)}`" :value="p.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="冲抵金额" required>
          <el-input-number v-model="applyForm.amount" :min="0.01" :precision="2" :controls="false"
            :max="applyMax" style="width: 100%" />
        </el-form-item>
        <el-form-item label="冲抵日期">
          <el-date-picker v-model="applyForm.settleDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="applyForm.remark" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <div class="hint" v-if="!view?.payables?.length">
        该供应商当前没有未结应付。预付会先留在 1123，等收货生成应付后再来冲抵。
      </div>
      <template #footer>
        <el-button @click="applyVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveApply">确认冲抵</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" :title="`预付单详情 - ${view?.prepayment?.docNo || ''}`" size="820px">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="供应商">
          {{ view?.prepayment?.supplierName || supplierMap[view?.prepayment?.supplierId!] || view?.prepayment?.supplierId }}
        </el-descriptions-item>
        <el-descriptions-item label="预付日期">{{ view?.prepayment?.prepayDate }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="STATUS_TYPE[view?.prepayment?.status || ''] || 'info'">
            {{ STATUS[view?.prepayment?.status || ''] || view?.prepayment?.status }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="金额">¥ {{ $money(view?.prepayment?.amount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="已冲抵">¥ {{ $money(view?.appliedAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="未冲抵">¥ {{ $money(view?.unappliedAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="关联委外单">{{ view?.prepayment?.bizNo || '—' }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ view?.prepayment?.remark || '—' }}</el-descriptions-item>
      </el-descriptions>

      <div class="section-title">冲抵记录</div>
      <el-table :data="view?.applied || []" border size="small">
        <el-table-column prop="payableDocNo" label="应付单号" width="150" />
        <el-table-column prop="settleDate" label="冲抵日期" width="105" />
        <el-table-column label="金额" width="110" align="right">
          <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag v-if="row.status === 'REVERSED'" type="info" size="small">已作废</el-tag>
            <el-tag v-else type="success" size="small">正常</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="凭证号" width="140">
          <template #default="{ row }">
            <span v-if="row.voucherDocNo">{{ row.voucherDocNo }}</span>
            <el-tag v-else type="danger" size="small">未记账</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="80">
          <template #default="{ row }">
            <el-button v-if="hasPerm('fin:settle') && row.status !== 'REVERSED'"
              link type="danger" @click="doReverseApply(row)">作废</el-button>
          </template>
        </el-table-column>
        <template #empty><span class="muted">还没有冲抵记录</span></template>
      </el-table>
      <div class="hint">
        作废冲抵会生成红字凭证（借 1123 / 贷 2202），钱退回本预付单余额、不回银行——银行那笔在登记预付时就付掉了。
      </div>
      <div class="hint" v-if="view?.voidBlockedReason">{{ view.voidBlockedReason }}</div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { supplierApi, type BaseData } from '@/api/base'
import { money } from '@/utils/format'
import { reverseSettlement } from '@/api/finance'
import { listSubcontracts } from '@/api/purchaseSubcontract'
import {
  prepaymentApi, type Prepayment, type PrepaymentView, type PrepaymentBalanceRow, type PrepaymentAppliedLine
} from '@/api/prepayment'

const STATUS: Record<string, string> = { OPEN: '未冲抵', PARTIAL: '部分冲抵', CLOSED: '已冲完', VOID: '已作废' }
const STATUS_TYPE: Record<string, string> = { OPEN: 'warning', PARTIAL: 'primary', CLOSED: 'success', VOID: 'info' }
const METHOD: Record<string, string> = { CASH: '现金', BANK: '银行', OTHER: '其他' }

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<Prepayment[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const supplierId = ref<string>()
const range = ref<[string, string] | null>(null)
const loading = ref(false)
const saving = ref(false)
const suppliers = ref<BaseData[]>([])
const supplierMap = computed(() => Object.fromEntries(suppliers.value.map(s => [s.id!, s.name as string])))
const subcontracts = ref<{ id?: string; docNo?: string; supplierId?: string; supplierName?: string }[]>([])

const balanceRows = ref<PrepaymentBalanceRow[]>([])
const balanceTotal = computed(() => balanceRows.value.reduce((s, r) => s + Number(r.unappliedAmount || 0), 0))
const pageAmountTotal = computed(() => records.value.reduce((s, r) => s + Number(r.amount || 0), 0))
const pageAppliedTotal = computed(() => records.value.reduce((s, r) => s + Number(r.appliedAmount || 0), 0))

const createVisible = ref(false)
const form = ref<Partial<Prepayment>>({ method: 'BANK' })

const applyVisible = ref(false)
const applyForm = ref<{ payableId?: string; amount?: number; settleDate?: string; remark?: string }>({})
const view = ref<PrepaymentView | null>(null)
const applyMax = computed(() => {
  const unpaid = (view.value?.payables || []).find(p => p.id === applyForm.value.payableId)?.unpaidAmount
  const rest = Number(view.value?.unappliedAmount || 0)
  const cap = Math.min(rest, Number(unpaid ?? rest))
  return cap > 0 ? Number(cap.toFixed(2)) : undefined
})

const detailVisible = ref(false)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await prepaymentApi.page({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined,
      status: status.value || undefined,
      supplierId: supplierId.value,
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined
    }) as any
    records.value = data.records || []
    total.value = Number(data.total || 0)
  } finally { loading.value = false }
}

async function loadBalance() {
  balanceRows.value = await prepaymentApi.balance() as any || []
}

function openCreate() {
  form.value = { method: 'BANK', prepayDate: new Date().toISOString().slice(0, 10) }
  createVisible.value = true
}

function onPickSubcontract(docNo?: string) {
  const hit = subcontracts.value.find(s => s.docNo === docNo)
  form.value.bizType = hit ? 'SUBCONTRACT' : undefined
  form.value.bizId = hit?.id
  form.value.bizNo = hit?.docNo
  if (hit?.supplierId) form.value.supplierId = hit.supplierId
}

async function save() {
  if (saving.value) return
  if (!form.value.supplierId) { ElMessage.warning('请选择供应商'); return }
  if (!form.value.amount || form.value.amount <= 0) { ElMessage.warning('预付金额必须大于 0'); return }
  saving.value = true
  try {
    await prepaymentApi.create(form.value)
    ElMessage.success('已登记并记账')
    createVisible.value = false
    await Promise.all([load(pageNum.value), loadBalance()])
  } finally { saving.value = false }
}

async function openApply(row: Prepayment) {
  view.value = await prepaymentApi.detail(row.id!) as any
  applyForm.value = {
    settleDate: new Date().toISOString().slice(0, 10),
    amount: Number(view.value?.unappliedAmount || 0),
    payableId: view.value?.payables?.[0]?.id
  }
  applyVisible.value = true
}

async function saveApply() {
  if (saving.value) return
  if (!applyForm.value.payableId) { ElMessage.warning('请选择要冲抵的应付单'); return }
  if (!applyForm.value.amount || applyForm.value.amount <= 0) { ElMessage.warning('冲抵金额必须大于 0'); return }
  saving.value = true
  try {
    view.value = await prepaymentApi.apply(view.value!.prepayment!.id!, applyForm.value as any) as any
    ElMessage.success('已冲抵并记账')
    applyVisible.value = false
    await Promise.all([load(pageNum.value), loadBalance()])
  } finally { saving.value = false }
}

async function openDetail(row: Prepayment) {
  view.value = await prepaymentApi.detail(row.id!) as any
  detailVisible.value = true
}

async function doVoid(row: Prepayment) {
  try {
    await ElMessageBox.confirm(
      `作废预付单 ${row.docNo}（¥ ${money(row.amount)}）：系统会生成一张反向凭证（借回现金/银行、贷 1123），此操作不可撤销。`,
      '作废预付', { type: 'warning', confirmButtonText: '确认作废', cancelButtonText: '取消' })
  } catch { return }
  try {
    await prepaymentApi.void(row.id!)
    ElMessage.success('已作废，反向凭证已生成')
    await Promise.all([load(pageNum.value), loadBalance()])
  } catch (e: any) {
    // 已冲抵的单：后端返回 30002 并提示先作废冲抵，直接把提示给用户
    ElMessage.error(e?.response?.data?.message || e?.message || '作废失败')
  }
}

async function doReverseApply(line: PrepaymentAppliedLine) {
  try {
    await ElMessageBox.confirm(
      `作废这笔冲抵（¥ ${money(line.amount)}）：会生成红字凭证，钱退回本预付单余额，应付的已核销金额同时回退。不可撤销。`,
      '作废冲抵', { type: 'warning', confirmButtonText: '确认作废', cancelButtonText: '取消' })
  } catch { return }
  await reverseSettlement(line.settlementId!)
  ElMessage.success('冲抵已作废')
  view.value = await prepaymentApi.detail(view.value!.prepayment!.id!) as any
  await Promise.all([load(pageNum.value), loadBalance()])
}

onMounted(async () => {
  await Promise.all([
    load(),
    loadBalance(),
    supplierApi.list({ pageNum: 1, pageSize: 200 }).then((r: any) => { suppliers.value = r.records }),
    // 委外单列表：允许为空（无权限/无数据都不该让本页打不开）
    listSubcontracts({ pageNum: 1, pageSize: 200 })
      .then((r: any) => { subcontracts.value = r?.records || [] })
      .catch(() => { subcontracts.value = [] })
  ])
})
</script>

<style scoped>
.metrics-flex { display: flex; gap: 12px; margin-bottom: 14px; }
.metric { flex: 1; border: 1px solid var(--el-border-color-lighter); border-radius: 8px; padding: 12px 14px; }
.metric-label { font-size: 12px; color: var(--el-text-color-secondary); }
.metric-value { font-size: 20px; font-weight: 600; margin: 4px 0 2px; }
.metric-sub { font-size: 12px; color: var(--el-text-color-placeholder); }
.toolbar { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.remain { color: #e6a23c; font-weight: 600; }
.section-title { margin: 16px 0 8px; font-weight: 600; }
.hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.7; margin-top: 8px; }
.muted { color: var(--el-text-color-placeholder); }
.pager { margin-top: 12px; justify-content: flex-end; }
</style>
