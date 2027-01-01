<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">基准日</span>
        <el-date-picker v-model="asOf" type="date" value-format="YYYY-MM-DD" placeholder="选择基准日"
          :clearable="false" style="width: 150px; margin-right: 8px" @change="reload" />
        <el-button :loading="loading" @click="reload">重新预演</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canGenerate" @click="doGenerate">
          生成计提单
        </el-button>
        <el-button :disabled="!canReverse" @click="doReverse">作废</el-button>

        <span class="spacer" />
        <el-tag v-if="currentDoc?.docNo" size="small" type="info">{{ currentDoc.docNo }}</el-tag>
        <el-tag v-if="statusLabel" size="small" :type="statusType">{{ statusLabel }}</el-tag>
        <el-tag v-if="currentDoc?.voucherNo" size="small" type="success">凭证 {{ currentDoc.voucherNo }}</el-tag>
        <el-tag v-if="currentDoc?.reversedVoucherNo" size="small" type="warning">
          红冲 {{ currentDoc.reversedVoucherNo }}
        </el-tag>
      </div>

      <div class="metrics">
        <div class="metric-card">
          <div class="label">未结应收合计</div>
          <div class="value">{{ money(outstandingTotal) }}</div>
          <div class="sub">账龄口径：按业务日期、未结金额，非开票金额</div>
        </div>
        <div class="metric-card">
          <div class="label">目标准备</div>
          <div class="value">{{ money(targetAmount) }}</div>
          <div class="sub">Σ(各档金额 × 档比例)</div>
        </div>
        <div class="metric-card">
          <div class="label">计提前 1231 余额</div>
          <div class="value">{{ money(openingBalance) }}</div>
          <div class="sub">基准日之前的凭证累计（贷方为正）</div>
        </div>
        <div class="metric-card">
          <div class="label">本次差额</div>
          <div class="value" :class="diffClass">{{ money(diffAmount) }}</div>
          <div class="sub">{{ actionHint }}</div>
        </div>
      </div>

      <el-alert v-if="docLockHint" type="info" :closable="false" show-icon style="margin-top: 10px"
        :title="docLockHint" />

      <el-alert v-if="blockers.length" type="warning" :closable="false" show-icon style="margin-top: 10px"
        :title="`当前不能生成计提单：${blockers[0]}`">
        <template #default>
          <div v-for="b in blockers" :key="b" class="muted">· {{ b }}</div>
        </template>
      </el-alert>

      <el-alert v-if="notes.length" type="info" :closable="false" show-icon style="margin-top: 10px"
        :title="notes[0]">
        <template #default>
          <div v-for="n in notes.slice(1)" :key="n" class="muted">· {{ n }}</div>
        </template>
      </el-alert>

      <el-table :data="rows" border size="small" style="margin-top: 12px">
        <el-table-column prop="bucketLabel" label="账龄档" width="150" />
        <el-table-column label="未结金额" width="150" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="计提比例" width="170" align="right">
          <template #default="{ row, $index }">
            <el-input-number v-model="rateInputs[$index]" :min="0" :max="100" :precision="2" :step="1"
              :disabled="!canGenerate" controls-position="right" size="small" style="width: 120px"
              @change="onRateChange" />
            <span class="unit">%</span>
          </template>
        </el-table-column>
        <el-table-column label="计提额" width="150" align="right">
          <template #default="{ row }">{{ money(row.provision) }}</template>
        </el-table-column>
        <el-table-column label="档位键" min-width="100">
          <template #default="{ row }"><span class="muted">{{ row.bucketKey }}</span></template>
        </el-table-column>
        <template #empty>
          <span class="muted">基准日没有未结应收</span>
        </template>
      </el-table>

      <p class="footnote">
        差额 = 目标准备 − 1231 计提前余额：正数补提（借 6702 / 贷 1231），负数冲回（借 1231 / 贷 6702），
        绝对值不足 1 分不出凭证。比例随单据落库快照；同期只能有一张有效单，作废后可重新计提。
      </p>
    </el-card>

    <el-card style="margin-top: 12px">
      <div class="card-title">历史计提单</div>
      <el-table v-loading="histLoading" :data="history" border size="small">
        <el-table-column prop="docNo" label="单号" width="160" />
        <el-table-column prop="period" label="期间" width="90" />
        <el-table-column prop="asOfDate" label="基准日" width="110" />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'POSTED' ? 'success' : 'info'">
              {{ row.status === 'POSTED' ? '已计提' : '已作废' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="未结应收" width="120" align="right">
          <template #default="{ row }">{{ money(sumBuckets(row)) }}</template>
        </el-table-column>
        <el-table-column label="目标准备" width="120" align="right">
          <template #default="{ row }">{{ money(row.targetAmount) }}</template>
        </el-table-column>
        <el-table-column label="差额" width="120" align="right">
          <template #default="{ row }">{{ money(row.diffAmount) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="90" fixed="right">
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

    <el-drawer v-model="drawerVisible" :title="drawerDoc?.docNo || '坏账准备计提单'" size="860px">
      <div v-if="drawerDoc" class="metrics" style="margin-top: 0">
        <div class="metric-card">
          <div class="label">期间 / 基准日</div>
          <div class="value">{{ drawerDoc.period }}</div>
          <div class="sub">{{ drawerDoc.asOfDate }}</div>
        </div>
        <div class="metric-card">
          <div class="label">目标准备</div>
          <div class="value">{{ money(drawerDoc.targetAmount) }}</div>
          <div class="sub">计提前 {{ money(drawerDoc.openingBalance) }} · 差额 {{ money(drawerDoc.diffAmount) }}</div>
        </div>
        <div class="metric-card">
          <div class="label">凭证</div>
          <div class="value">{{ drawerDoc.voucherNo || '无' }}</div>
          <div class="sub">
            <span v-if="drawerDoc.reversedVoucherNo">
              已于 {{ drawerDoc.reversedDate }} 红冲 {{ drawerDoc.reversedVoucherNo }}
            </span>
            <span v-else>差额不足 1 分时不出凭证</span>
          </div>
        </div>
      </div>
      <el-table :data="drawerDoc?.rows || []" border size="small" style="margin-top: 12px">
        <el-table-column prop="bucketLabel" label="账龄档" width="150" />
        <el-table-column label="未结金额" width="140" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="比例" width="110" align="right">
          <template #default="{ row }">{{ percent(row.rate) }}</template>
        </el-table-column>
        <el-table-column label="计提额" min-width="140" align="right">
          <template #default="{ row }">{{ money(row.provision) }}</template>
        </el-table-column>
      </el-table>
      <p v-if="drawerDoc?.remark" class="footnote">备注：{{ drawerDoc.remark }}</p>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  generateBadDebt,
  getBadDebt,
  listBadDebt,
  previewBadDebt,
  reverseBadDebt,
  type BadDebtBucket,
  type BadDebtDoc,
  type BadDebtPreview
} from '@/api/finance'
import { money } from '@/utils/format'

/**
 * 应收坏账准备（M142，账龄法）。
 *
 * <p>主线只有一条：定基准日 → 调四档比例 → 看差额 → 生成计提单。差额是唯一产生凭证的数字，
 * 它按「目标余额 − 已有 1231 余额」算，所以同一期间重复计提只会补差额、不会重复提。</p>
 *
 * <p>三处必须显式提示：① 期间已关账或已有有效单时不能生成（blockers 直接列出原因，不让用户点完吃报错）；
 * ② 无未结应收时会冲回全部准备（不是「没算对」）；③ 比例是快照，历史单据按当时比例展示。</p>
 */
const DEFAULT_RATES = [1, 5, 20, 50]

function lastMonthEnd() {
  const d = new Date()
  d.setDate(1)
  d.setDate(0)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

const asOf = ref<string>(lastMonthEnd())
const loading = ref(false)
const saving = ref(false)
const preview = ref<BadDebtPreview | null>(null)
const currentDoc = ref<BadDebtDoc | null>(null)
const rateInputs = ref<number[]>([...DEFAULT_RATES])

const history = ref<BadDebtDoc[]>([])
const histLoading = ref(false)
const histPage = ref(1)
const histSize = ref(10)
const histTotal = ref(0)

const drawerVisible = ref(false)
const drawerDoc = ref<BadDebtDoc | null>(null)

const rows = computed<BadDebtBucket[]>(() => currentDoc.value?.rows || preview.value?.rows || [])
const outstandingTotal = computed(() => currentDoc.value?.outstandingTotal ?? preview.value?.outstandingTotal)
const targetAmount = computed(() => currentDoc.value?.targetAmount ?? preview.value?.targetAmount)
const openingBalance = computed(() => currentDoc.value?.openingBalance ?? preview.value?.openingBalance)
const diffAmount = computed(() => currentDoc.value?.diffAmount ?? preview.value?.diffAmount)
const blockers = computed<string[]>(() => (currentDoc.value ? [] : preview.value?.blockers || []))
// 已有有效单时说明为什么改不了：比例与金额都停在单据快照上，重提必须先作废
const docLockHint = computed(() => {
  const doc = currentDoc.value
  if (!doc?.docNo) return ''
  if (doc.status === 'POSTED') {
    return `本期已有有效计提单 ${doc.docNo}（凭证 ${doc.voucherNo || '无'}），下列数字是单据快照。`
      + '要按新比例重提，请先点「作废」（会红冲原凭证），再重新生成。'
  }
  return `本期计提单 ${doc.docNo} 已作废（红冲 ${doc.reversedVoucherNo || '无'}），可重新生成。`
})
const notes = computed<string[]>(() => (currentDoc.value ? [] : preview.value?.notes || []))

const canGenerate = computed(() => !currentDoc.value && !!preview.value?.generatable)
const canReverse = computed(() => currentDoc.value?.status === 'POSTED')
const statusLabel = computed(() => {
  const s = currentDoc.value?.status
  if (s === 'POSTED') return '已计提'
  if (s === 'CLOSED') return '已作废'
  return ''
})
const statusType = computed(() => (currentDoc.value?.status === 'POSTED' ? 'success' : 'info'))
const diffClass = computed(() => {
  const v = Number(diffAmount.value || 0)
  if (v > 0) return 'warning'
  if (v < 0) return 'success'
  return ''
})
const actionHint = computed(() => {
  const action = currentDoc.value?.action || preview.value?.action
  if (action === 'PROVISION') return '将补提（借 6702 / 贷 1231）'
  if (action === 'RELEASE') return '将冲回（借 1231 / 贷 6702）'
  return '不足 1 分，不出凭证'
})

function percent(value?: number) {
  const v = Number(value ?? 0) * 100
  return v % 1 === 0 ? `${v}%` : `${v.toFixed(2)}%`
}

function sumBuckets(row: BadDebtDoc) {
  return Number(row.bucket0To30 || 0) + Number(row.bucket31To60 || 0)
    + Number(row.bucket61To90 || 0) + Number(row.bucketOver90 || 0)
}

function rateParams() {
  const [r0, r1, r2, r3] = rateInputs.value
  return {
    rate0To30: Number(r0 || 0) / 100,
    rate31To60: Number(r1 || 0) / 100,
    rate61To90: Number(r2 || 0) / 100,
    rateOver90: Number(r3 || 0) / 100
  }
}

async function reload() {
  // 坑 68：基准日一律显式传参，不读 v-model —— el-date-picker 挂载时可能把初值回写成空
  const day = asOf.value || lastMonthEnd()
  asOf.value = day
  loading.value = true
  try {
    const pv = await previewBadDebt({ asOf: day, ...rateParams() })
    preview.value = pv
    if (!rateInputs.value.length) rateInputs.value = [...DEFAULT_RATES]
    // 预演里回传的比例是后端归一后的值（含兜底），首次进页面用它对齐显示
    syncRatesFromPreview()
    currentDoc.value = pv?.existingDoc && pv?.existingDocNo ? await findDoc(pv.period) : null
    // 有有效单时比例必须回显单据快照（不是预演默认值），否则页面显示的 % 与差额来源对不上。
    // 注意详情接口的四档比例在 rows 里（实体顶层没有 rate 字段），读顶层只会拿到 undefined→0，
    // 首跑就是这样把 rate 全写成 0、切基准日后目标准备直接变 0（坑 261 同族：字段在哪个对象里要先确认）
    const docRows = currentDoc.value?.rows
    if (docRows?.length) {
      rateInputs.value = docRows.map((r) => Number(r.rate ?? 0) * 100)
    }
  } finally {
    loading.value = false
  }
}

function syncRatesFromPreview() {
  const pv = preview.value
  if (!pv || !pv.rows?.length) return
  rateInputs.value = pv.rows.map((r) => Number(r.rate ?? 0) * 100)
}

async function findDoc(period?: string) {
  if (!period) return null
  const res = await listBadDebt({ period, pageSize: 5 })
  const mine = (res?.records || []).find((d) => d.status === 'POSTED')
  return mine?.id ? await getBadDebt(mine.id) : null
}

function onRateChange() {
  // 改比例只重算预演，不动已生成的单据
  previewOnly()
}

async function previewOnly() {
  const day = asOf.value || lastMonthEnd()
  loading.value = true
  try {
    preview.value = await previewBadDebt({ asOf: day, ...rateParams() })
  } finally {
    loading.value = false
  }
}

async function doGenerate() {
  const pv = preview.value
  if (!pv) return
  await ElMessageBox.confirm(
    pv.action === 'NONE'
      ? '本次差额不足 1 分，将生成单据但不产生凭证。继续？'
      : `将按差额 ${money(pv.diffAmount)} ${pv.action === 'PROVISION' ? '补提' : '冲回'}并生成凭证，继续？`,
    '计提确认', { type: 'warning' })
  saving.value = true
  try {
    currentDoc.value = await generateBadDebt({ asOf: asOf.value, ...rateParams() })
    ElMessage.success('已生成计提单')
    await loadHistory(1)
  } finally {
    saving.value = false
  }
}

async function doReverse() {
  const doc = currentDoc.value
  if (!doc?.id) return
  const { value } = await ElMessageBox.prompt('作废原因（可不填）', '作废计提单', {
    type: 'warning', inputPlaceholder: '例如：账龄数据补录后重提'
  })
  saving.value = true
  try {
    currentDoc.value = await reverseBadDebt(doc.id, value || undefined)
    ElMessage.success('已作废并红冲')
    await previewOnly()
    await loadHistory(1)
  } finally {
    saving.value = false
  }
}

async function loadHistory(page = 1) {
  histPage.value = page
  histLoading.value = true
  try {
    const res = await listBadDebt({ pageNum: page, pageSize: histSize.value })
    history.value = res?.records || []
    histTotal.value = Number(res?.total || 0)
  } finally {
    histLoading.value = false
  }
}

async function viewHistory(row: BadDebtDoc) {
  if (!row.id) return
  drawerDoc.value = await getBadDebt(row.id)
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
.metric-card .value.success {
  color: var(--el-color-success);
}
.metric-card .sub {
  margin-top: 2px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.unit {
  margin-left: 4px;
  color: var(--el-text-color-secondary);
}
.muted {
  color: var(--el-text-color-secondary);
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
</style>
