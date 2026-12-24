<template>
  <div>
    <el-card>
      <!-- 期间 + 三个动作：重算（草稿或新建）、记账、作废。期间是唯一入口，改了就重新载入 -->
      <div class="toolbar">
        <span class="field-label">计提期间</span>
        <el-date-picker v-model="period" type="month" value-format="YYYY-MM" placeholder="选择期间"
          :clearable="false" style="width: 150px; margin-right: 8px" @change="onPeriodChange" />
        <el-button :loading="loading" @click="reload">查询</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canGenerate" @click="doGenerate">
          {{ doc?.id ? '重新计算' : '生成计提单' }}
        </el-button>
        <el-button type="success" :loading="saving" :disabled="!canPost" @click="doPost">记账</el-button>
        <el-button :loading="saving" :disabled="!canClose" @click="doClose">作废</el-button>

        <span class="spacer" />
        <el-tag v-if="doc?.docNo" size="small" type="info">{{ doc.docNo }}</el-tag>
        <el-tag v-if="statusLabel" size="small" :type="statusType">{{ statusLabel }}</el-tag>
        <el-tag v-if="doc?.voucherNo" size="small" type="success">凭证 {{ doc.voucherNo }}</el-tag>
      </div>

      <!-- 四个数字回答四个问题：存货多少钱 / 可变现多少 / 应该提多少 / 这次要提（转回）多少 -->
      <div class="metrics">
        <div class="metric-card">
          <div class="label">期末账面成本</div>
          <div class="value">{{ money(totalCostAmount) }}</div>
          <div class="sub">流水累计净额，与总账 1405 同源</div>
        </div>
        <div class="metric-card">
          <div class="label">可变现净值</div>
          <div class="value">{{ money(totalNrvAmount) }}</div>
          <div class="sub">{{ Number(itemCount) }} 个物料参与计提</div>
        </div>
        <div class="metric-card">
          <div class="label">应有余额</div>
          <div class="value">{{ money(requiredProvision) }}</div>
          <div class="sub">逐物料 max(0, 成本 − 可变现净值)，不互相抵消</div>
        </div>
        <div class="metric-card">
          <div class="label">本次差额</div>
          <div class="value" :class="deltaClass">{{ money(deltaAmount) }}</div>
          <div class="sub">已计提 {{ money(previousProvision) }} · {{ deltaHint }}</div>
        </div>
      </div>

      <el-alert v-if="costZeroWarning" type="warning" :closable="false" show-icon style="margin-top: 10px"
        title="有物料账面成本为 0 但仍有结存数量：记账链路存在缺口，此时不用计提这一结论的前提不成立">
        <template #default>
          多为 MES 领料/完工、盘点与手工修正等历史未记账流水。请先到「存货估值表」看「未记账」列把账补平，
          再回来计提 —— 否则这些物料会被判成「成本 0，无需计提」。
        </template>
      </el-alert>

      <el-alert v-if="skipped.length" type="warning" :closable="false" show-icon style="margin-top: 10px"
        :title="`${skipped.length} 个物料取不到估计售价，未参与计提（不等于一文不值）`">
        <template #default>
          <div class="skipped-list">
            <span v-for="s in skipped" :key="s.materialId" class="skipped-item">
              {{ s.materialCode || '#' + s.materialId }} {{ s.materialName }}
              <span class="muted">（{{ qty(s.qty) }} 件 / {{ money(s.costAmount) }}）</span>
            </span>
          </div>
          <div class="muted" style="margin-top: 4px">
            取价顺序：主数据售价 → 近 12 月加权成交均价 → 最近一次成交价。补一条主数据售价或做一笔真实销售即可纳入计提。
          </div>
        </template>
      </el-alert>

      <el-empty v-if="!doc?.id" description="该期间还没有计提单">
        <el-button type="primary" :loading="saving" @click="doGenerate">生成计提单（按上方预演数字）</el-button>
      </el-empty>

      <template v-else>
        <el-table v-loading="loading" :data="doc.items || []" border size="small" class="impairment-table"
          style="margin-top: 12px">
          <el-table-column label="物料" width="190" show-overflow-tooltip>
            <template #default="{ row }">
              <span v-if="row.materialCode">{{ row.materialCode }} - {{ row.materialName }}</span>
              <span v-else class="muted">#{{ row.materialId }} 已删除物料</span>
            </template>
          </el-table-column>
          <el-table-column label="结存量" width="90" align="right">
            <template #default="{ row }">{{ qty(row.qty) }}</template>
          </el-table-column>
          <el-table-column label="账面成本" width="120" align="right">
            <template #default="{ row }">{{ money(row.costAmount) }}</template>
          </el-table-column>
          <el-table-column label="单位成本" width="100" align="right">
            <template #default="{ row }">{{ price(row.costPrice) }}</template>
          </el-table-column>
          <el-table-column label="估计售价" width="100" align="right">
            <template #default="{ row }">{{ price(row.estimatedPrice) }}</template>
          </el-table-column>
          <el-table-column label="取价来源" width="100">
            <template #default="{ row }">
              <el-tag size="small" :type="sourceType(row.priceSource)">{{ sourceLabel(row.priceSource) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="NRV 单价" width="110" align="right">
            <template #default="{ row }">
              <el-popover placement="top" width="260" trigger="hover" :persistent="false">
                <template #reference>
                  <span class="link-cell">{{ price(row.nrvPrice) }}</span>
                </template>
                <div class="pop-title">NRV 单价 = 估计售价 − 三项</div>
                <div class="pop-row"><span>估计售价</span><b>{{ price(row.estimatedPrice) }}</b></div>
                <div class="pop-row"><span>单位销售费用</span><b>{{ price(row.sellingExpense) }}</b></div>
                <div class="pop-row"><span>单位相关税费</span><b>{{ price(row.taxAmount) }}</b></div>
                <div class="pop-row"><span>单位至完工成本</span><b>{{ price(row.furtherCost) }}</b></div>
              </el-popover>
            </template>
          </el-table-column>
          <el-table-column label="NRV 总额" width="120" align="right">
            <template #default="{ row }">{{ money(row.nrvAmount) }}</template>
          </el-table-column>
          <el-table-column label="应计提" width="120" align="right">
            <template #default="{ row }">
              <span :class="{ warning: Number(row.impairmentAmount || 0) > 0 }">{{ money(row.impairmentAmount) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="80" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" :disabled="doc.status !== 'DRAFT'" @click="openEdit(row)">改价</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <span class="muted">该期间没有物料需要计提</span>
          </template>
        </el-table>

        <p class="footnote">
          差额 = 应有余额 − 已计提：正数补提（借 6702 / 贷 1471），负数转回（借 1471 / 贷 6702），为 0 不出凭证。
          只有草稿能改价，重新计算会覆盖手工填的数值。本期已卖光的物料会在重算时自动全额转回。
        </p>
      </template>
    </el-card>

    <el-card style="margin-top: 12px">
      <div class="card-title">历史计提单</div>
      <el-table v-loading="histLoading" :data="history" border size="small">
        <el-table-column prop="docNo" label="单号" width="160" />
        <el-table-column prop="period" label="期间" width="90" />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'POSTED' ? 'success' : 'info'">
              {{ row.status === 'POSTED' ? '已记账' : row.status === 'CLOSED' ? '已作废' : '草稿' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="账面成本" width="120" align="right">
          <template #default="{ row }">{{ money(row.totalCostAmount) }}</template>
        </el-table-column>
        <el-table-column label="应有余额" width="120" align="right">
          <template #default="{ row }">{{ money(row.requiredProvision) }}</template>
        </el-table-column>
        <el-table-column label="差额" width="120" align="right">
          <template #default="{ row }">{{ money(row.deltaAmount) }}</template>
        </el-table-column>
        <el-table-column label="凭证" width="160">
          <template #default="{ row }">{{ row.voucherNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="创建时间" width="160">
          <template #default="{ row }">{{ formatTime(row.createdTime) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="80" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="viewHistory(row)">查看</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">还没有计提单</span>
        </template>
      </el-table>
      <el-pagination v-if="Number(histTotal) > 0" class="pager" background
        :current-page="histPage" :page-size="histSize" :total="Number(histTotal)"
        layout="total, prev, pager, next" @current-change="loadHistory" />
    </el-card>

    <!-- 改价：四项都是单位金额，不是比率 -->
    <el-dialog v-model="editVisible" title="调整可变现净值参数（单位金额）" width="460px">
      <el-form v-if="editRow" label-width="130px">
        <el-form-item label="物料">
          <span>{{ editRow.materialCode }} {{ editRow.materialName }}</span>
        </el-form-item>
        <el-form-item label="估计售价">
          <el-input-number v-model="editForm.estimatedPrice" :min="0" :precision="4" :step="1" controls-position="right"
            style="width: 100%" />
          <div class="muted">填了就记为「手工」来源，重新计算会覆盖</div>
        </el-form-item>
        <el-form-item label="单位销售费用">
          <el-input-number v-model="editForm.sellingExpense" :min="0" :precision="4" :step="0.5"
            controls-position="right" style="width: 100%" />
        </el-form-item>
        <el-form-item label="单位相关税费">
          <el-input-number v-model="editForm.taxAmount" :min="0" :precision="4" :step="0.5" controls-position="right"
            style="width: 100%" />
        </el-form-item>
        <el-form-item label="单位至完工成本">
          <el-input-number v-model="editForm.furtherCost" :min="0" :precision="4" :step="0.5"
            controls-position="right" style="width: 100%" />
          <div class="muted">半成品/在产品才填；产成品填 0</div>
        </el-form-item>
        <el-form-item label="预览 NRV 单价">
          <b>{{ price(previewNrv) }}</b>
          <span class="muted"> · 应计提 {{ money(previewImpairment) }}</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveEdit">保存并重算</el-button>
      </template>
    </el-dialog>

    <!-- 历史单只读抽屉 -->
    <el-drawer v-model="drawerVisible" :title="drawerDoc?.docNo || '计提单'" size="900px">
      <div v-if="drawerDoc" class="metrics" style="margin-top: 0">
        <div class="metric-card">
          <div class="label">期间</div>
          <div class="value">{{ drawerDoc.period }}</div>
          <div class="sub">期末日 {{ drawerDoc.asOfDate }}</div>
        </div>
        <div class="metric-card">
          <div class="label">应有余额</div>
          <div class="value">{{ money(drawerDoc.requiredProvision) }}</div>
          <div class="sub">差额 {{ money(drawerDoc.deltaAmount) }}</div>
        </div>
        <div class="metric-card">
          <div class="label">凭证</div>
          <div class="value">{{ drawerDoc.voucherNo || '无' }}</div>
          <div class="sub">差额为 0 时不出凭证</div>
        </div>
      </div>
      <el-table :data="drawerDoc?.items || []" border size="small" style="margin-top: 12px">
        <el-table-column label="物料" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
        </el-table-column>
        <el-table-column label="结存量" width="90" align="right">
          <template #default="{ row }">{{ qty(row.qty) }}</template>
        </el-table-column>
        <el-table-column label="账面成本" width="110" align="right">
          <template #default="{ row }">{{ money(row.costAmount) }}</template>
        </el-table-column>
        <el-table-column label="NRV 总额" width="110" align="right">
          <template #default="{ row }">{{ money(row.nrvAmount) }}</template>
        </el-table-column>
        <el-table-column label="应计提" width="110" align="right">
          <template #default="{ row }">{{ money(row.impairmentAmount) }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  closeImpairment,
  generateImpairment,
  getImpairment,
  impairmentOverview,
  listImpairment,
  postImpairment,
  updateImpairmentItem,
  type ImpairmentDoc,
  type ImpairmentItem,
  type ImpairmentSkipped
} from '@/api/finance'
import { money, price, qty } from '@/utils/format'

/**
 * 存货跌价准备与可变现净值（M73）。
 *
 * <p>页面只有一条主线：选期间 → 看预演数字 → 生成草稿 → （改价）→ 记账。四个指标卡分别回答
 * 「存货多少钱 / 可变现多少 / 应该提多少 / 这次要提（转回）多少」，<b>差额是唯一会产生凭证的数字</b>。</p>
 *
 * <p>两处必须显式提示，否则结论会被误读：① 账面成本为 0 却有结存（记账链路有缺口，不是「不值钱」）；
 * ② 取不到估计售价的物料被跳过（不是「一文不值」，全额计提会让利润凭空蒸发）。</p>
 */
const SOURCES: Record<string, string> = {
  MANUAL: '手工',
  SALE_PRICE: '主数据',
  DEAL_AVG: '12月均价',
  DEAL_LAST: '最近成交'
}

function sourceLabel(code?: string) {
  return SOURCES[code || ''] || code || '—'
}

function sourceType(code?: string) {
  if (code === 'MANUAL') return 'warning'
  if (code === 'DEAL_LAST') return 'info'
  return 'success'
}

function lastMonth() {
  const d = new Date()
  d.setDate(1)
  d.setMonth(d.getMonth() - 1)
  const m = String(d.getMonth() + 1).padStart(2, '0')
  return `${d.getFullYear()}-${m}`
}

const period = ref<string>(lastMonth())
const loading = ref(false)
const saving = ref(false)
const overview = ref<{
  status?: string
  docId?: number | null
  totalCostAmount?: number
  totalNrvAmount?: number
  requiredProvision?: number
  previousProvision?: number
  deltaAmount?: number
  itemCount?: number
  skippedCount?: number
  costZeroWarning?: boolean
  skipped?: ImpairmentSkipped[]
} | null>(null)
const doc = ref<ImpairmentDoc | null>(null)

const history = ref<ImpairmentDoc[]>([])
const histLoading = ref(false)
const histPage = ref(1)
const histSize = ref(10)
const histTotal = ref(0)

const editVisible = ref(false)
const editRow = ref<ImpairmentItem | null>(null)
const editForm = ref<{ estimatedPrice?: number; sellingExpense?: number; taxAmount?: number; furtherCost?: number }>({})

const drawerVisible = ref(false)
const drawerDoc = ref<ImpairmentDoc | null>(null)

// 有草稿时以单据数字为准，没有则用预演数字：两套取数不能混着读，否则界面会出现「卡片说有、表格说没有」
const totalCostAmount = computed(() => doc.value?.totalCostAmount ?? overview.value?.totalCostAmount)
const totalNrvAmount = computed(() => doc.value?.totalNrvAmount ?? overview.value?.totalNrvAmount)
const requiredProvision = computed(() => doc.value?.requiredProvision ?? overview.value?.requiredProvision)
const previousProvision = computed(() => doc.value?.previousProvision ?? overview.value?.previousProvision)
const deltaAmount = computed(() => doc.value?.deltaAmount ?? overview.value?.deltaAmount)
const itemCount = computed(() => doc.value?.itemCount ?? overview.value?.itemCount)
const skipped = computed<ImpairmentSkipped[]>(() => overview.value?.skipped || [])
const costZeroWarning = computed(() => !!overview.value?.costZeroWarning)

const canGenerate = computed(() => !!period.value && overview.value?.status !== 'POSTED')
const canPost = computed(() => doc.value?.status === 'DRAFT')
const canClose = computed(() => doc.value?.status === 'DRAFT')
const statusLabel = computed(() => {
  const s = doc.value?.status || overview.value?.status
  if (s === 'POSTED') return '已记账'
  if (s === 'CLOSED') return '已作废'
  if (s === 'DRAFT') return '草稿'
  return ''
})
const statusType = computed(() => {
  const s = doc.value?.status || overview.value?.status
  if (s === 'POSTED') return 'success'
  if (s === 'DRAFT') return 'info'
  return 'info'
})
const deltaClass = computed(() => (Number(deltaAmount.value || 0) > 0 ? 'warning' : ''))
const deltaHint = computed(() => {
  const v = Number(deltaAmount.value || 0)
  if (v > 0) return '将补提（借 6702 / 贷 1471）'
  if (v < 0) return '将转回（借 1471 / 贷 6702）'
  return '无需记账'
})

// 改价弹窗里的实时预览：公式与后端 D4 完全一致，避免「保存后数字变了」
const previewNrv = computed(() => {
  const f = editForm.value
  return Number(f.estimatedPrice ?? 0) - Number(f.sellingExpense ?? 0)
    - Number(f.taxAmount ?? 0) - Number(f.furtherCost ?? 0)
})
const previewImpairment = computed(() => {
  const row = editRow.value
  if (!row) return 0
  const nrvTotal = previewNrv.value * Number(row.qty ?? 0)
  return Math.max(0, Number(row.costAmount ?? 0) - nrvTotal)
})

function formatTime(value?: string) {
  return (value || '').replace('T', ' ').slice(0, 19) || '—'
}

async function reload() {
  // 关键：期间一律显式传参，不读 v-model —— el-date-picker 挂载时可能把 v-model 回写成空值
  const p = period.value || lastMonth()
  period.value = p
  loading.value = true
  try {
    const ov = await impairmentOverview(p)
    overview.value = ov as unknown as typeof overview.value
    if (ov?.docId) {
      doc.value = await getImpairment(ov.docId)
    } else {
      doc.value = null
    }
  } finally {
    loading.value = false
  }
}

function onPeriodChange() {
  reload()
  loadHistory(1)
}

async function doGenerate() {
  const p = period.value
  if (!p) return
  saving.value = true
  try {
    doc.value = await generateImpairment(p)
    ElMessage.success('已生成并重算')
    await reload()
    await loadHistory(1)
  } finally {
    saving.value = false
  }
}

async function doPost() {
  if (!doc.value?.id) return
  await ElMessageBox.confirm(
    Number(deltaAmount.value || 0) === 0
      ? '本次差额为 0，不会产生凭证，仅把单据置为已记账。继续？'
      : `将按差额 ${money(deltaAmount.value)} 生成凭证并置为已记账，继续？`,
    '记账确认', { type: 'warning' })
  saving.value = true
  try {
    doc.value = await postImpairment(doc.value.id)
    ElMessage.success('已记账')
    await reload()
    await loadHistory(1)
  } finally {
    saving.value = false
  }
}

async function doClose() {
  if (!doc.value?.id) return
  const { value } = await ElMessageBox.prompt('作废原因（可不填）', '作废计提单', {
    type: 'warning', inputPlaceholder: '例如：期间数据补录后重算'
  })
  saving.value = true
  try {
    await closeImpairment(doc.value.id, value || undefined)
    ElMessage.success('已作废')
    await reload()
    await loadHistory(1)
  } finally {
    saving.value = false
  }
}

function openEdit(row: ImpairmentItem) {
  editRow.value = row
  editForm.value = {
    estimatedPrice: row.estimatedPrice == null ? undefined : Number(row.estimatedPrice),
    sellingExpense: Number(row.sellingExpense ?? 0),
    taxAmount: Number(row.taxAmount ?? 0),
    furtherCost: Number(row.furtherCost ?? 0)
  }
  editVisible.value = true
}

async function saveEdit() {
  if (!doc.value?.id || !editRow.value?.id) return
  saving.value = true
  try {
    doc.value = await updateImpairmentItem(doc.value.id, editRow.value.id, editForm.value)
    editVisible.value = false
    ElMessage.success('已重算该行与单据汇总')
    await reload()
  } finally {
    saving.value = false
  }
}

async function loadHistory(page = 1) {
  histPage.value = page
  histLoading.value = true
  try {
    const res = await listImpairment({ pageNum: page, pageSize: histSize.value })
    history.value = res?.records || []
    histTotal.value = Number(res?.total || 0)
  } finally {
    histLoading.value = false
  }
}

async function viewHistory(row: ImpairmentDoc) {
  drawerDoc.value = await getImpairment(row.id!)
  drawerVisible.value = true
}

onMounted(async () => {
  await reload()
  await loadHistory(1)
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.toolbar .spacer {
  flex: 1 1 auto;
}
.field-label {
  color: var(--el-text-color-regular);
  font-size: 13px;
}
.card-title {
  font-size: 14px;
  font-weight: 600;
  margin-bottom: 10px;
}
.metrics {
  display: flex;
  gap: 12px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.metric-card {
  flex: 1 1 200px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  padding: 10px 12px;
}
.metric-card .label {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.metric-card .value {
  margin-top: 4px;
  font-size: 20px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.metric-card .value.warning {
  color: var(--el-color-warning);
}
.metric-card .sub {
  margin-top: 2px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.skipped-list {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
}
.skipped-item {
  font-variant-numeric: tabular-nums;
}
.link-cell {
  color: var(--el-color-primary);
  cursor: pointer;
  font-variant-numeric: tabular-nums;
}
.pop-title {
  margin-bottom: 6px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.pop-row {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  line-height: 20px;
}
.muted {
  color: var(--el-text-color-secondary);
}
.warning {
  color: var(--el-color-warning);
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.footnote {
  margin-top: 10px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.impairment-table {
  width: 100%;
}
</style>
