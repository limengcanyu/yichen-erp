<template>
  <el-card class="year-card">
    <template #header>
      <div class="card-head">
        <span class="card-title">年度结转</span>
        <span class="card-sub">年末把 4103 本年利润结平到 4104 未分配利润，一年一张凭证</span>
        <el-button link :loading="yearLoading" @click="loadYears">刷新</el-button>
      </div>
    </template>

    <div v-loading="yearLoading" class="year-grid">
      <div v-for="y in years" :key="y.year" class="year-item" :class="{ posted: y.status === 'POSTED' }">
        <div class="year-head">
          <span class="year-no">{{ y.year }} 年</span>
          <el-tag v-if="y.status === 'POSTED'" type="success" size="small" effect="plain">已年结</el-tag>
          <el-tag v-else-if="y.closable" type="primary" size="small" effect="plain">可年结</el-tag>
          <el-tag v-else type="info" size="small" effect="plain">未就绪</el-tag>
        </div>

        <div class="year-meta">
          <span class="dot" :class="y.decemberClosed ? 'on' : 'off'" />
          <span class="meta-label">12 月关账</span>
          <span class="dot" :class="y.decemberTransferred ? 'on' : 'off'" />
          <span class="meta-label">12 月结转</span>
        </div>

        <div class="year-amount">
          <template v-if="y.status === 'POSTED'">
            <span class="amt-label">已结转</span>
            <span class="amt">¥ {{ $money(y.amount || 0) }}</span>
            <span class="vno">{{ y.voucherNo }}</span>
          </template>
          <template v-else>
            <span class="amt-label">本年利润</span>
            <span class="amt" :class="{ loss: Number(y.yearProfit) < 0 }">¥ {{ $money(y.yearProfit || 0) }}</span>
          </template>
        </div>

        <div v-if="y.blockedReason && y.status !== 'POSTED'" class="year-block">{{ y.blockedReason }}</div>
        <div v-if="y.status === 'POSTED'" class="year-block">{{ y.blockedReason }}</div>

        <div class="year-actions">
          <el-button
            v-if="y.status !== 'POSTED'"
            size="small" type="primary"
            :disabled="!y.closable || !hasPerm('fin:period:year')"
            @click="onCloseYear(y)"
          >年结</el-button>
          <el-button
            v-if="y.status === 'POSTED' && hasPerm('fin:period:year')"
            size="small" type="danger" plain
            @click="onRollbackYear(y)"
          >反年结</el-button>
        </div>
      </div>
      <div v-if="!yearLoading && !years.length" class="year-empty">暂无年度</div>
    </div>

    <div class="year-tip">
      顺序固定：关 12 月 → 结转 12 月损益 → 年结。逆向必须是「反年结 → 反结转 → 反关账」，
      否则年结凭证的金额会与账面对不上（年结金额取 4103 在该年度末的时点余额）。
    </div>
  </el-card>

  <el-card class="period-card">
    <el-alert type="info" :closable="false" show-icon class="tip">
      <template #title>
        关账挡的是「往该月写账、改账、冲账」：手工凭证补录、成本重估回填原日期、凭证明细冲销都会被拒绝。业务单据按审核日入账，不受上月关账影响。
      </template>
      <div class="tip-sub">
        结转损益在关账之后做：损益科目（收入/成本/费用）累计余额结平到 4103 本年利润，一期一张凭证。要改已结转期间的账，顺序是「反关账 → 反结转 → 改账 → 关账 → 再结转」。
      </div>
    </el-alert>

    <div class="toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <span class="hint">反关账只能反最近一个已关期间，且必须填写原因</span>
    </div>

    <el-table :data="rows" v-loading="loading" border :row-class-name="rowClass">
      <el-table-column prop="period" label="会计期间" width="110" />
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag :type="row.status === 'CLOSED' ? 'info' : 'success'" size="small">
            {{ row.status === 'CLOSED' ? '已关账' : '未关账' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="凭证数" width="80" align="right">
        <template #default="{ row }">{{ row.voucherCount || 0 }}</template>
      </el-table-column>
      <el-table-column label="借方合计" width="130" align="right">
        <template #default="{ row }">¥ {{ $money(row.debitTotal || 0) }}</template>
      </el-table-column>
      <el-table-column label="贷方合计" width="130" align="right">
        <template #default="{ row }">
          <span :class="{ mismatch: !balanced(row) }">¥ {{ $money(row.creditTotal || 0) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="平衡" width="66" align="center">
        <template #default="{ row }">
          <el-tag v-if="balanced(row)" type="success" size="small" effect="plain">平</el-tag>
          <el-tag v-else type="danger" size="small">不平</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="结转损益" width="130">
        <template #default="{ row }">
          <el-tag v-if="row.closingStatus === 'POSTED'" type="success" size="small" effect="plain">已结转</el-tag>
          <el-tag v-else-if="row.closingStatus === 'VOID'" type="warning" size="small">已冲销</el-tag>
          <span v-else-if="row.status === 'CLOSED'" class="pending">未结转</span>
          <span v-else class="muted">-</span>
          <div v-if="row.closingVoucherNo" class="vno">{{ row.closingVoucherNo }}</div>
        </template>
      </el-table-column>
      <el-table-column label="关账时间" min-width="150">
        <template #default="{ row }">
          <span v-if="row.status === 'CLOSED'">{{ fmtTime(row.closedTime) }}</span>
          <span v-else-if="row.closedTime" class="was-closed">曾于 {{ fmtTime(row.closedTime) }} 关账</span>
          <span v-else>-</span>
        </template>
      </el-table-column>
      <el-table-column label="备注 / 反关原因" min-width="150">
        <template #default="{ row }">{{ row.reopenReason || row.remark || '-' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="160" fixed="right">
        <template #default="{ row }">
          <el-button
            v-if="row.status !== 'CLOSED' && hasPerm('fin:period:close')"
            link type="primary" :disabled="isFuture(row.period)" @click="onClose(row)"
          >关账</el-button>
          <el-button
            v-if="row.status === 'CLOSED' && row.canReopen && hasPerm('fin:period:reopen')"
            link type="warning" @click="onReopen(row)"
          >反关账</el-button>
          <el-button
            v-if="canTransfer(row)"
            link type="success" @click="onTransfer(row)"
          >结转</el-button>
          <el-button
            v-if="row.closingStatus && row.closingStatus !== 'NONE' && hasPerm('fin:period:closing')"
            link type="danger" @click="onRollback(row)"
          >反结转</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listPeriods, closePeriod, reopenPeriod, transferProfit, rollbackClosing, type FinPeriod,
  listYears, closeYear, rollbackYear, type YearClosingView,
} from '@/api/finance'
import { useUserStore } from '@/store/user'

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const rows = ref<FinPeriod[]>([])
const loading = ref(false)

const years = ref<YearClosingView[]>([])
const yearLoading = ref(false)

async function loadYears() {
  yearLoading.value = true
  try {
    years.value = await listYears()
  } finally {
    yearLoading.value = false
  }
}

async function load() {
  loading.value = true
  try {
    rows.value = await listPeriods() as unknown as FinPeriod[]
  } finally {
    loading.value = false
  }
}

function balanced(row: FinPeriod) {
  return Number(row.debitTotal || 0) === Number(row.creditTotal || 0)
}

function fmtTime(v?: string) {
  return v ? v.replace('T', ' ').slice(0, 16) : '-'
}

function isFuture(period?: string) {
  if (!period) return false
  const now = new Date()
  const cur = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`
  return period > cur
}

function rowClass({ row }: { row: FinPeriod }) {
  return row.status === 'CLOSED' ? 'closed-row' : ''
}

async function onCloseYear(y: YearClosingView) {
  const profit = Number(y.yearProfit || 0)
  const dir = profit >= 0 ? '借 4103 / 贷 4104' : '借 4104 / 贷 4103'
  const ok = await ElMessageBox.confirm(
    `${y.year} 年度结转：把 4103 本年利润的 ${profit >= 0 ? '净利' : '净亏损'} ¥ ${Math.abs(profit).toFixed(2)} 结转到 4104 未分配利润（${dir}），生成一张年结凭证（日期 ${y.year}-12-31）。年度结转后该年度的 12 月不能再反关账，如需改账请先反年结。`,
    '确认年度结转', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  await closeYear(y.year!)
  ElMessage.success(`${y.year} 年已年度结转`)
  await Promise.all([load(), loadYears()])
}

async function onRollbackYear(y: YearClosingView) {
  const ok = await ElMessageBox.confirm(
    `反年结会删除 ${y.year} 的年结凭证 ${y.voucherNo || ''}（逻辑删除，库里留痕），4103 本年利润恢复、4104 未分配利润归零，之后可重新年结。`,
    '确认反年结', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  await rollbackYear(y.year!)
  ElMessage.success(`${y.year} 年已反年结`)
  await Promise.all([load(), loadYears()])
}

async function onClose(row: FinPeriod) {
  const msg = `期间 ${row.period}：${row.voucherCount || 0} 张已记账凭证，借方合计 ¥ ${row.debitTotal || 0}。关账后该期间不能再记账、冲销。`
  const ok = await ElMessageBox.confirm(msg, '确认关账', { type: 'warning' })
    .then(() => true).catch(() => false)
  if (!ok) return
  await closePeriod(row.period!, '')
  ElMessage.success(`期间 ${row.period} 已关账`)
  load()
}

/** 只有已关账、且还没结转过的期间能结转（已结转/已冲销都要先反结转） */
function canTransfer(row: FinPeriod) {
  const none = !row.closingStatus || row.closingStatus === 'NONE'
  return row.status === 'CLOSED' && none && hasPerm('fin:period:closing')
}

async function onTransfer(row: FinPeriod) {
  const ok = await ElMessageBox.confirm(
    `期间 ${row.period} 结转损益：把损益科目（收入/成本/费用）截至本期末的累计余额结平到 4103 本年利润，生成一张结转凭证。结转不改变关账状态，如需重做请先反结转。`,
    '确认结转损益', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  await transferProfit(row.period!)
  ElMessage.success(`期间 ${row.period} 已结转损益`)
  load()
}

async function onRollback(row: FinPeriod) {
  const ok = await ElMessageBox.confirm(
    `反结转会删除 ${row.period} 的结转凭证 ${row.closingVoucherNo || ''}（逻辑删除，库里留痕），损益科目余额回到结转前，之后可重新结转。原始业务凭证不受影响。`,
    '确认反结转', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  await rollbackClosing(row.period!)
  ElMessage.success(`期间 ${row.period} 已反结转`)
  load()
}

async function onReopen(row: FinPeriod) {
  const res = await ElMessageBox.prompt(
    `反关账会把 ${row.period} 重新打开，之后可再往该期间记账。请填写原因（会留档）：`,
    '反关账', { inputPlaceholder: '如：发现漏记一笔运费', inputValidator: (v: string) => (v && v.trim() ? true : '原因不能为空') }
  ).catch(() => null)
  if (!res) return
  await reopenPeriod(row.period!, res.value.trim())
  ElMessage.success(`期间 ${row.period} 已反关账`)
  load()
}

onMounted(() => {
  load()
  loadYears()
})
</script>

<style scoped>
.year-card { margin-bottom: 12px; }
.card-head { display: flex; align-items: baseline; gap: 10px; }
.card-title { font-weight: 600; font-size: 15px; }
.card-sub { color: #909399; font-size: 12px; }
.card-head .el-button { margin-left: auto; }
.year-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(280px, 1fr)); gap: 12px; }
.year-item { border: 1px solid var(--el-border-color-light); border-radius: 8px; padding: 12px 14px; }
.year-item.posted { border-color: var(--el-color-success-light-5); background: var(--el-color-success-light-9); }
.year-head { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
.year-no { font-weight: 600; font-size: 16px; }
.year-meta { display: flex; align-items: center; gap: 6px; font-size: 12px; color: #606266; margin-bottom: 8px; }
.dot { width: 7px; height: 7px; border-radius: 50%; display: inline-block; }
.dot.on { background: var(--el-color-success); }
.dot.off { background: var(--el-border-color); }
.meta-label + .dot { margin-left: 8px; }
.year-amount { display: flex; align-items: baseline; gap: 8px; margin-bottom: 6px; }
.amt-label { font-size: 12px; color: #909399; }
.amt { font-weight: 600; font-size: 15px; }
.amt.loss { color: var(--el-color-danger); }
.vno { font-size: 12px; color: #909399; }
.year-block { font-size: 12px; color: #909399; line-height: 1.5; margin-bottom: 8px; }
.year-actions { display: flex; gap: 8px; }
.year-empty { color: #c0c4cc; font-size: 13px; padding: 8px 0; }
.year-tip { margin-top: 12px; font-size: 12px; color: #909399; line-height: 1.7; }
.period-card { margin-top: 0; }
.tip { margin-bottom: 12px; }
.tip-sub { margin-top: 6px; line-height: 1.6; }
.toolbar { display: flex; align-items: center; margin-bottom: 12px; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.mismatch { color: var(--el-color-danger); font-weight: 600; }
:deep(.closed-row) { color: #909399; }
.was-closed { color: #c0c4cc; font-size: 12px; }
.pending { color: #e6a23c; font-size: 13px; }
.muted { color: #c0c4cc; }
.vno { color: #909399; font-size: 12px; margin-top: 2px; }
</style>
