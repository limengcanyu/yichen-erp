<template>
  <el-card>
    <!-- 排程区：到期应收按客户分组 -->
    <div class="metrics-flex">
      <div class="metric">
        <div class="metric-label">待收合计（筛选结果）</div>
        <div class="metric-value">¥ {{ $money(candidates?.totalUnsettled || 0) }}</div>
        <div class="metric-sub">截至 {{ candidates?.asOf || today }}，{{ candidates?.dueCount || 0 }} 张未结</div>
      </div>
      <div class="metric">
        <div class="metric-label">其中已逾期</div>
        <div class="metric-value danger">{{ candidates?.overdueCount || 0 }} 张</div>
        <div class="metric-sub">
          逾期天数按到期日算，越早越靠前{{ hideOverdue ? '（当前被隐藏）' : '' }}
        </div>
      </div>
      <div class="metric">
        <div class="metric-label">涉及客户</div>
        <div class="metric-value">{{ groups.length }} 家</div>
        <div class="metric-sub">一批只能是一家：一笔到账说不清跨了几家</div>
      </div>
    </div>

    <div class="toolbar">
      <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD" unlink-panels
        start-placeholder="到期起始" end-placeholder="到期截止" style="width: 250px" @change="loadCandidates" />
      <el-checkbox v-model="hideOverdue" @change="loadCandidates">隐藏逾期</el-checkbox>
      <el-button @click="loadCandidates">刷新排程</el-button>
      <div class="spacer" />
      <el-input v-model="keyword" placeholder="搜索批号/客户..." clearable style="width: 220px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已执行" value="POSTED" />
        <el-option label="已作废" value="VOID" />
      </el-select>
    </div>

    <!-- 客户分组：每组独立选择，点「建批」只带这一组 -->
    <div v-loading="candLoading" class="groups">
      <el-empty v-if="!candLoading && !groups.length" description="这段时间没有到期未结的应收" />
      <div v-for="g in groups" :key="g.customerId" class="group">
        <div class="group-head">
          <div class="group-title">
            <span class="name">{{ g.customerName || g.customerId }}</span>
            <el-tag size="small" type="info">{{ g.rows.length }} 张</el-tag>
            <span class="amount">¥ {{ $money(g.totalUnsettled || 0) }}</span>
          </div>
          <div class="group-right">
            <el-button v-if="hasPerm('fin:receipt-run:manage')" type="primary" size="small" plain
              :disabled="!selectedOf(g).length" @click="openCreate(g)">
              建收款批（{{ selectedOf(g).length }} 张 / ¥ {{ $money(selectedTotalOf(g)) }}）
            </el-button>
          </div>
        </div>
        <el-table :data="g.rows" border size="small" @selection-change="(rows: any[]) => onSelect(g.customerId, rows)">
          <el-table-column type="selection" width="42" />
          <el-table-column prop="docNo" label="应收单号" width="150" />
          <el-table-column label="来源" min-width="140">
            <template #default="{ row }">
              <span v-if="row.bizNo">{{ row.bizNo }}</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column prop="dueDate" label="到期日" width="100" />
          <el-table-column label="逾期" width="80" align="right">
            <template #default="{ row }">
              <span v-if="row.overdueDays > 0" class="overdue">{{ row.overdueDays }} 天</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="应收额" width="110" align="right">
            <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
          </el-table-column>
          <el-table-column label="未结" width="110" align="right">
            <template #default="{ row }">
              <span class="remain">¥ {{ $money(row.unsettledAmount || 0) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="建议收款" width="110" align="right">
            <template #default="{ row }">¥ {{ $money(row.suggestedAmount || 0) }}</template>
          </el-table-column>
          <el-table-column label="催收 / 承诺" min-width="180">
            <template #default="{ row }">
              <span class="muted">催 {{ row.collectCount || 0 }} 次</span>
              <span v-if="row.promiseStatus === 'PENDING'" class="promise-pending">
                · 承诺 {{ row.promiseDate }}（{{ row.promiseDays === 0 ? '今天' : '剩 ' + row.promiseDays + ' 天' }}）
              </span>
              <span v-else-if="row.promiseStatus === 'BROKEN'" class="overdue">
                · 已超承诺 {{ row.promiseDays }} 天
              </span>
              <span v-else-if="row.promiseStatus === 'KEPT'" class="promise-kept">· 承诺已兑现</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <div class="hint">
      一次客户到账 = 一张收款批：整批出 <b>1 张凭证</b>（借现金或银行合计一行 / 贷 1122 每张应收一行），
      核销仍逐张落核销流水并带批次号，所以应收台账看得到「这一张收了多少」。
      批里的核销行不能单独作废——凭证归属整批，要退就作废整批。
    </div>

    <!-- 收款批台账 -->
    <div class="section-title">收款批台账</div>
    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="批号" width="150" />
      <el-table-column label="客户" min-width="160">
        <template #default="{ row }">{{ row.customerName || row.customerId }}</template>
      </el-table-column>
      <el-table-column label="方式" width="80">
        <template #default="{ row }">{{ METHOD[row.method] || row.method }}</template>
      </el-table-column>
      <el-table-column prop="receiptDate" label="收款日" width="105" />
      <el-table-column prop="itemCount" label="笔数" width="70" align="right" />
      <el-table-column label="金额" width="120" align="right">
        <template #default="{ row }"><b>¥ {{ $money(row.totalAmount || 0) }}</b></template>
      </el-table-column>
      <el-table-column label="状态" width="95">
        <template #default="{ row }">
          <el-tag :type="STATUS_TYPE[row.status] || 'info'">{{ STATUS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="凭证号" width="150">
        <template #default="{ row }">
          <span v-if="row.voucherNo">{{ row.voucherNo }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button v-if="hasPerm('fin:receipt-run:manage') && row.status === 'DRAFT'"
            link type="primary" @click="doPost(row)">执行</el-button>
          <el-button v-if="hasPerm('fin:receipt-run:manage') && row.status === 'DRAFT'"
            link type="danger" @click="doDelete(row)">删除</el-button>
          <el-button v-if="hasPerm('fin:receipt-run:manage') && row.status === 'POSTED'"
            link type="danger" @click="doVoid(row)">作废</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>还没有收款批</span>
      </template>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total"
      :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <!-- 建批 -->
    <el-dialog v-model="createVisible" title="建收款批" width="760px">
      <el-form label-width="95px">
        <el-form-item label="客户">
          <span class="strong">{{ creating?.customerName || creating?.customerId }}</span>
        </el-form-item>
        <el-form-item label="收款方式" required>
          <el-radio-group v-model="form.method">
            <el-radio v-for="m in methods" :key="m" :value="m">{{ METHOD[m] || m }}</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="收款日" required>
          <el-date-picker v-model="form.receiptDate" type="date" value-format="YYYY-MM-DD"
            :disabled-date="(d: Date) => d.getTime() > Date.now()" style="width: 180px" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" maxlength="200" placeholder="可不填" />
        </el-form-item>
      </el-form>

      <el-table :data="form.items" border size="small">
        <el-table-column prop="receivableDocNo" label="应收单号" width="150" />
        <el-table-column prop="dueDate" label="到期日" width="105" />
        <el-table-column label="未结" width="120" align="right">
          <template #default="{ row }">¥ {{ $money(row.unsettledAmount || 0) }}</template>
        </el-table-column>
        <el-table-column label="本次收款" width="160" align="right">
          <template #default="{ row }">
            <el-input-number v-model="row.amount" :min="0.01" :max="Number(row.unsettledAmount || 0)"
              :precision="2" :controls="false" size="small" style="width: 140px" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="80">
          <template #default="{ $index }">
            <el-button link type="danger" @click="form.items.splice($index, 1)">移除</el-button>
          </template>
        </el-table-column>
        <template #empty><span class="muted">没有选中任何应收</span></template>
      </el-table>
      <div class="sum-line">
        合计 <b>¥ {{ $money(formTotal) }}</b>（{{ form.items.length }} 笔）
      </div>
      <div class="hint">
        改成小于未结额就是部分收款，核销后该应收转为「部分核销」；收款日不能晚于今天——
        批是「钱已经到账」的凭证载体，不是收款计划。
      </div>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" title="收款批详情" size="720px">
      <template v-if="view">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="批号">{{ view.docNo }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="STATUS_TYPE[view.status!] || 'info'">{{ STATUS[view.status!] || view.status }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="客户">{{ view.customerName || view.customerId }}</el-descriptions-item>
          <el-descriptions-item label="收款方式">{{ METHOD[view.method!] || view.method }}</el-descriptions-item>
          <el-descriptions-item label="收款日">{{ view.receiptDate }}</el-descriptions-item>
          <el-descriptions-item label="凭证号">{{ view.voucherNo || '—' }}</el-descriptions-item>
          <el-descriptions-item label="笔数">{{ view.itemCount }}</el-descriptions-item>
          <el-descriptions-item label="金额">¥ {{ $money(view.totalAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="备注" :span="2">{{ view.remark || '—' }}</el-descriptions-item>
        </el-descriptions>

        <div class="section-title">明细（{{ (view.items || []).length }} 笔）</div>
        <el-table :data="view.items || []" border size="small">
          <el-table-column prop="receivableDocNo" label="应收单号" width="150" />
          <el-table-column prop="dueDate" label="到期日" width="105" />
          <el-table-column label="建批时未结" width="130" align="right">
            <template #default="{ row }">¥ {{ $money(row.unsettledAmount || 0) }}</template>
          </el-table-column>
          <el-table-column label="本次收款" width="130" align="right">
            <template #default="{ row }"><b>¥ {{ $money(row.amount || 0) }}</b></template>
          </el-table-column>
        </el-table>
        <div class="hint">
          「建批时未结」是快照，用于事后解释「当时为什么建议这么多」；执行时一律按当前未结额重校，
          并发下别人刚核销过的会当场报错并整批回滚。
        </div>
      </template>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { money } from '@/utils/format'
import {
  listReceiptRunCandidates, listReceiptRuns, getReceiptRun, createReceiptRun,
  postReceiptRun, voidReceiptRun, deleteReceiptRun, listReceiptMethods,
  type ReceiptRunCandidates, type ReceiptCandidateGroup, type ReceiptCandidateRow, type FinReceiptRun
} from '@/api/finance'

const STATUS: Record<string, string> = { DRAFT: '草稿', POSTED: '已执行', VOID: '已作废' }
const STATUS_TYPE: Record<string, string> = { DRAFT: 'warning', POSTED: 'success', VOID: 'info' }
const METHOD: Record<string, string> = { CASH: '现金', BANK: '银行转账', OTHER: '其他' }

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const today = new Date().toISOString().slice(0, 10)

// ---------------- 排程候选 ----------------
const candidates = ref<ReceiptRunCandidates | null>(null)
const groups = computed(() => candidates.value?.groups || [])
const candLoading = ref(false)
const range = ref<[string, string] | null>(null)
/** 默认包含逾期：逾期的最急；后端 includeOverdue=false 是「排除逾期」，别把字段名当文案用 */
const hideOverdue = ref(false)
/** 每组已勾选的行，key = customerId（一批只能一家，所以选择也必须分组） */
const selected = ref<Record<string, ReceiptCandidateRow[]>>({})

function onSelect(customerId: string, rows: ReceiptCandidateRow[]) {
  selected.value = { ...selected.value, [customerId]: rows }
}
function selectedOf(g: ReceiptCandidateGroup) { return selected.value[g.customerId] || [] }
function selectedTotalOf(g: ReceiptCandidateGroup) {
  return selectedOf(g).reduce((s, r) => s + Number(r.suggestedAmount ?? r.unsettledAmount ?? 0), 0)
}

async function loadCandidates() {
  candLoading.value = true
  try {
    candidates.value = await listReceiptRunCandidates({
      dueFrom: range.value?.[0] || undefined,
      dueTo: range.value?.[1] || undefined,
      includeOverdue: !hideOverdue.value
    })
    selected.value = {}
  } finally { candLoading.value = false }
}

// ---------------- 台账 ----------------
const records = ref<FinReceiptRun[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const loading = ref(false)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listReceiptRuns({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined,
      status: status.value || undefined
    })
    records.value = data?.records || []
    total.value = Number(data?.total || 0)
  } finally { loading.value = false }
}

// ---------------- 建批 ----------------
const methods = ref<string[]>(['BANK', 'CASH', 'OTHER'])
const createVisible = ref(false)
const creating = ref<ReceiptCandidateGroup | null>(null)
const form = ref<{ method: string; receiptDate: string; remark?: string; items: any[] }>(
  { method: 'BANK', receiptDate: today, items: [] })
const formTotal = computed(() => form.value.items.reduce((s, r) => s + Number(r.amount || 0), 0))
const saving = ref(false)

function openCreate(g: ReceiptCandidateGroup) {
  creating.value = g
  form.value = {
    method: 'BANK',
    receiptDate: today,
    remark: undefined,
    items: selectedOf(g).map(r => ({
      receivableId: r.receivableId,
      receivableDocNo: r.docNo,
      dueDate: r.dueDate,
      unsettledAmount: r.unsettledAmount,
      amount: Number(r.suggestedAmount ?? r.unsettledAmount ?? 0)
    }))
  }
  createVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.items.length) { ElMessage.warning('至少要有一张应收'); return }
  if (!form.value.receiptDate) { ElMessage.warning('请选择收款日'); return }
  const bad = form.value.items.find(r => !r.amount || Number(r.amount) <= 0)
  if (bad) { ElMessage.warning(`应收 ${bad.receivableDocNo} 的收款额必须大于 0`); return }
  saving.value = true
  try {
    await createReceiptRun({
      customerId: creating.value!.customerId,
      method: form.value.method,
      receiptDate: form.value.receiptDate,
      remark: form.value.remark,
      items: form.value.items.map(r => ({ receivableId: r.receivableId, amount: Number(r.amount) }))
    })
    ElMessage.success('收款批已保存为草稿')
    createVisible.value = false
    await Promise.all([load(1), loadCandidates()])
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || e?.message || '建批失败')
  } finally { saving.value = false }
}

// ---------------- 动作 ----------------
async function doPost(row: FinReceiptRun) {
  try {
    await ElMessageBox.confirm(
      `执行收款批 ${row.docNo}（¥ ${money(row.totalAmount)}，${row.itemCount} 笔）：
系统会回写每张应收的已核销金额、落 ${row.itemCount} 条核销流水，并出 1 张凭证（借现金或银行 / 贷 1122）。执行后只能作废，不能改。`,
      '执行收款批', { type: 'warning', confirmButtonText: '确认执行', cancelButtonText: '取消' })
  } catch { return }
  try {
    const posted = await postReceiptRun(row.id!)
    ElMessage.success(`已执行，凭证号 ${posted.voucherNo || '—'}`)
    await Promise.all([load(pageNum.value), loadCandidates()])
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || e?.message || '执行失败')
  }
}

async function doVoid(row: FinReceiptRun) {
  try {
    await ElMessageBox.confirm(
      `作废收款批 ${row.docNo}：会红冲整批凭证、把已核销金额全部退回应收、核销流水置为已作废。不可撤销。`,
      '作废收款批', { type: 'warning', confirmButtonText: '确认作废', cancelButtonText: '取消' })
  } catch { return }
  try {
    await voidReceiptRun(row.id!)
    ElMessage.success('已作废，红字凭证已生成')
    await Promise.all([load(pageNum.value), loadCandidates()])
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || e?.message || '作废失败')
  }
}

async function doDelete(row: FinReceiptRun) {
  try {
    await ElMessageBox.confirm(`删除草稿 ${row.docNo}？只有草稿能删，删掉后单号不复用。`,
      '删除草稿', { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' })
  } catch { return }
  try {
    await deleteReceiptRun(row.id!)
    ElMessage.success('已删除')
    await load(pageNum.value)
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || e?.message || '删除失败')
  }
}

// ---------------- 详情 ----------------
const detailVisible = ref(false)
const view = ref<FinReceiptRun | null>(null)

async function openDetail(row: FinReceiptRun) {
  view.value = await getReceiptRun(row.id!)
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([
    loadCandidates(),
    load(),
    listReceiptMethods().then(m => { if (m?.length) methods.value = m }).catch(() => {})
  ])
})
</script>

<style scoped>
.metrics-flex { display: flex; gap: 12px; margin-bottom: 14px; }
.metric { flex: 1; border: 1px solid var(--el-border-color-lighter); border-radius: 8px; padding: 12px 14px; }
.metric-label { font-size: 12px; color: var(--el-text-color-secondary); }
.metric-value { font-size: 20px; font-weight: 600; margin: 4px 0 2px; }
.metric-value.danger { color: var(--el-color-danger); }
.metric-sub { font-size: 12px; color: var(--el-text-color-placeholder); }
.toolbar { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; margin-bottom: 12px; }
.spacer { flex: 1; }
.groups { display: flex; flex-direction: column; gap: 12px; }
.group { border: 1px solid var(--el-border-color-lighter); border-radius: 8px; padding: 10px 12px; }
.group-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; gap: 12px; flex-wrap: wrap; }
.group-title { display: flex; align-items: center; gap: 8px; }
.group-title .name { font-weight: 600; font-size: 14px; }
.group-title .amount { color: var(--el-color-warning); font-weight: 600; }
.group-right { display: flex; align-items: center; gap: 10px; }
.overdue { color: var(--el-color-danger); font-weight: 600; }
.remain { color: var(--el-color-warning); font-weight: 600; }
.promise-pending { color: var(--el-color-primary); }
.promise-kept { color: var(--el-color-success); }
.strong { font-weight: 600; }
.section-title { margin: 18px 0 8px; font-weight: 600; }
.sum-line { margin-top: 10px; text-align: right; font-size: 14px; }
.hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.7; margin-top: 8px; }
.muted { color: var(--el-text-color-placeholder); }
.pager { margin-top: 12px; justify-content: flex-end; }
</style>
