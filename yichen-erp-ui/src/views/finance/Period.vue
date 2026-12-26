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
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="row.status === 'CLOSED' ? 'info' : 'success'" size="small">
            {{ row.status === 'CLOSED' ? '已关账' : '未关账' }}
          </el-tag>
          <el-tooltip
            v-if="row.status === 'CLOSED' && row.forceReason"
            placement="top"
            :content="`带例外放行：${row.forceReason}（${fmtTime(row.forceTime)}）`"
          >
            <el-tag type="warning" size="small" effect="plain" class="force-tag">已放行</el-tag>
          </el-tooltip>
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
      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openCheck(row)">检查</el-button>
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

  <el-card class="pd-card">
    <template #header>
      <div class="card-head">
        <span class="card-title">材料成本差异分摊</span>
        <span class="card-sub">
          把 1404 材料成本差异按「本期存货被消耗的比例」转 6401，没卖出去的那部分留在存货里
        </span>
      </div>
    </template>

    <div class="pd-toolbar">
      <el-select v-model="pdPeriod" size="small" style="width: 120px" @change="loadPd">
        <el-option v-for="p in pdPeriods" :key="p" :label="p" :value="p" />
      </el-select>
      <el-button size="small" :loading="pdLoading" @click="loadPd">预览</el-button>
      <el-button
        size="small" type="primary" :loading="pdAllocating"
        :disabled="!pdCanAllocate || !hasPerm('fin:period')"
        @click="onAllocate"
      >执行分摊</el-button>
      <span v-if="pd.closed" class="pd-hint">该期间已关账，不能分摊（需先反关账）</span>
      <span v-else-if="pd.existingAllocId" class="pd-hint">本期已分摊 {{ pd.existingDocNo }}，重算请先反做</span>
    </div>

    <div v-loading="pdLoading" class="pd-stats">
      <div class="pd-stat">
        <span class="k">1404 期末余额</span>
        <span class="v" :class="{ neg: Number(pd.diffBalance || 0) < 0 }">¥ {{ $money(pd.diffBalance || 0) }}</span>
      </div>
      <div class="pd-stat">
        <span class="k">可供成本</span>
        <span class="v">¥ {{ $money(pd.availableStock || 0) }}</span>
      </div>
      <div class="pd-stat">
        <span class="k">本期出库</span>
        <span class="v">¥ {{ $money(pd.stockCredit || 0) }}</span>
      </div>
      <div class="pd-stat">
        <span class="k">已消耗比</span>
        <span class="v">{{ pct(pd.allocRate) }}</span>
      </div>
      <div class="pd-stat">
        <span class="k">预计结转</span>
        <span class="v strong" :class="{ neg: Number(pd.allocAmount || 0) < 0 }">¥ {{ $money(pd.allocAmount || 0) }}</span>
      </div>
    </div>
    <div v-if="pd.note" class="pd-note">{{ pd.note }}</div>

    <el-table :data="pdRows" size="small" border class="pd-table">
      <el-table-column prop="docNo" label="单号" width="150" />
      <el-table-column prop="period" label="期间" width="90" />
      <el-table-column label="分摊前 1404" width="126" align="right">
        <template #default="{ row }">¥ {{ $money(row.diffBalance || 0) }}</template>
      </el-table-column>
      <el-table-column label="已消耗比" width="96" align="right">
        <template #default="{ row }">{{ pct(row.allocRate) }}</template>
      </el-table-column>
      <el-table-column label="结转额" width="120" align="right">
        <template #default="{ row }">
          <span :class="{ neg: Number(row.allocAmount || 0) < 0 }">¥ {{ $money(row.allocAmount || 0) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="凭证" width="150">
        <template #default="{ row }">{{ row.voucherNo || '-' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="96">
        <template #default="{ row }">
          <el-tag :type="row.status === 'APPLIED' ? 'success' : 'info'" size="small" effect="plain">
            {{ row.status === 'APPLIED' ? '已分摊' : '已反做' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="反做" width="140" fixed="right">
        <template #default="{ row }">
          <el-button
            v-if="row.status === 'APPLIED' && hasPerm('fin:period')"
            link type="danger" @click="onReverse(row)"
          >反做</el-button>
          <span v-else class="muted">{{ row.reversedVoucherNo || '-' }}</span>
        </template>
      </el-table-column>
      <template #empty>
        <span class="muted">暂无分摊单</span>
      </template>
    </el-table>
  </el-card>

  <el-drawer v-model="checkVisible" :title="`关账检查 · ${checking.period || ''}`" size="860px">
    <div v-loading="checkLoading" class="check-body">
      <el-alert
        v-if="!checkLoading && checking.period"
        :type="verdictType" :closable="false" show-icon class="verdict"
        :title="verdictTitle"
      >
        <div class="verdict-sub">{{ verdictSub }}</div>
      </el-alert>

      <el-table :data="checking.items" row-key="code" border size="small" class="check-table">
        <el-table-column type="expand">
          <template #default="{ row }">
            <div v-if="row.items && row.items.length" class="detail-list">
              <div v-for="(d, i) in row.items" :key="i" class="detail-row">
                <span class="detail-no">{{ d.docNo || '-' }}</span>
                <span v-if="d.amount != null" class="detail-amt">¥ {{ $money(d.amount) }}</span>
                <span class="detail-note">{{ d.note || '' }}</span>
              </div>
              <div v-if="row.truncated" class="detail-more">仅显示前 {{ row.items.length }} 条，处理后可再次检查</div>
            </div>
            <div v-else class="detail-empty">{{ row.error || '该项通过，无明细' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="级别" width="76">
          <template #default="{ row }">
            <el-tag :type="row.severity === 'BLOCK' ? 'danger' : 'warning'" size="small" effect="plain">
              {{ row.severity === 'BLOCK' ? '必须先修' : '可放行' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="name" label="检查项" min-width="170" show-overflow-tooltip />
        <el-table-column label="结论" width="80">
          <template #default="{ row }">
            <el-tag v-if="row.passed" type="success" size="small" effect="plain">通过</el-tag>
            <el-tag v-else type="danger" size="small">未通过</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="数量" width="66" align="right">
          <template #default="{ row }">{{ row.count || 0 }}</template>
        </el-table-column>
        <el-table-column label="金额" width="100" align="right">
          <template #default="{ row }">{{ row.amount == null ? '-' : '¥ ' + $money(row.amount) }}</template>
        </el-table-column>
        <el-table-column prop="summary" label="说明" min-width="180" show-overflow-tooltip />
      </el-table>

      <div class="check-note">{{ checking.note }}</div>
    </div>

    <template #footer>
      <el-button :loading="checkLoading" @click="recheck">重新检查</el-button>
      <el-button @click="checkVisible = false">关闭</el-button>
      <el-button
        v-if="checking.period && checking.canClose && hasPerm('fin:period:close')"
        type="primary"
        @click="closeFromChecklist"
      >关账</el-button>
    </template>
  </el-drawer>
</template>

<script setup lang="ts">
import { onMounted, ref, computed } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listPeriods, closePeriod, reopenPeriod, transferProfit, rollbackClosing, type FinPeriod,
  listYears, closeYear, rollbackYear, type YearClosingView,
  periodChecks, type PeriodCheckView,
  previewPriceDiffAlloc, allocatePriceDiffAlloc, reversePriceDiffAlloc, listPriceDiffAlloc,
  type PriceDiffAllocPreview, type PriceDiffAllocView,
} from '@/api/finance'
import { useUserStore } from '@/store/user'
import { money } from '@/utils/format'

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

const checkVisible = ref(false)
const checkLoading = ref(false)
const checking = ref<PeriodCheckView>(blankChecks(''))

function blankChecks(period: string): PeriodCheckView {
  return { period, checkable: 0, checked: 0, missingCodes: [], blockCount: 0, warnCount: 0,
    canClose: true, needForce: false, items: [] }
}

const verdictType = computed(() => {
  if (checking.value.blockCount > 0) return 'error'
  if (checking.value.warnCount > 0) return 'warning'
  return 'success'
})

const verdictTitle = computed(() => {
  const v = checking.value
  if (v.blockCount > 0) return `有 ${v.blockCount} 项必须先修复才能关账`
  if (v.warnCount > 0) return `有 ${v.warnCount} 项关账例外，可填写原因放行`
  return '全部检查通过，可以关账'
})

const verdictSub = computed(() => {
  const v = checking.value
  const parts: string[] = [`共 ${v.checkable} 项，本次执行 ${v.checked} 项`]
  if (v.missingCodes && v.missingCodes.length) {
    parts.push(`未执行：${v.missingCodes.join('、')}（模块未引入检查实现，不能当作已通过）`)
  }
  if (v.from && v.to) parts.push(`区间 ${v.from} ~ ${v.to}`)
  return parts.join('；')
})

async function fetchChecks(period: string) {
  checkLoading.value = true
  try {
    checking.value = await periodChecks(period)
  } finally {
    checkLoading.value = false
  }
  return checking.value
}

async function openCheck(row: FinPeriod) {
  checking.value = blankChecks(row.period!)
  checkVisible.value = true
  await fetchChecks(row.period!)
}

async function recheck() {
  if (checking.value.period) await fetchChecks(checking.value.period)
}

async function closeFromChecklist() {
  await doClose(checking.value.period)
}

async function onClose(row: FinPeriod) {
  await doClose(row.period!)
}

/**
 * 关账前先查清单（M58）：BLOCK 不给放行；WARN 必须填原因放行；全绿直接确认。
 * 清单只是「让人先看见问题」，服务端关账时会在同一事务内重跑，不信任这里的结果。
 */
async function doClose(period: string) {
  const v = await fetchChecks(period)
  if (v.blockCount > 0) {
    checkVisible.value = true
    ElMessage.error(`期间 ${period} 有 ${v.blockCount} 项必须先修复才能关账，清单已展开`)
    return
  }

  if (v.warnCount > 0) {
    const detail = v.items
      .filter(i => !i.passed && i.severity === 'WARN')
      .slice(0, 4)
      .map(i => `· ${i.name}：${i.summary || '未通过'}`)
      .join('\n')
    const res = await ElMessageBox.prompt(
      `期间 ${period} 有 ${v.warnCount} 项关账例外：\n${detail}\n\n放行原因会与放行人、时间、当时的清单快照一起留存到期间上。确认无误请填写原因（至少 4 个字）：`,
      '带例外关账',
      {
        inputType: 'textarea',
        inputPlaceholder: '如：供应商发票下月才到，2 张入库单未生成凭证，已与采购确认',
        inputValidator: (val: string) => (!!val && val.trim().length >= 4) || '放行原因至少 4 个字',
      }
    ).catch(() => null)
    if (!res) return
    await closePeriod(period, '', true, res.value.trim())
  } else {
    const ok = await ElMessageBox.confirm(
      `期间 ${period}：关账检查 ${v.checked} 项全部通过。关账后该期间不能再记账、冲销。`,
      '确认关账', { type: 'warning' }
    ).then(() => true).catch(() => false)
    if (!ok) return
    await closePeriod(period, '')
  }

  ElMessage.success(`期间 ${period} 已关账`)
  checkVisible.value = false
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

// ---------------- 材料成本差异分摊（M105） ----------------
const pdPeriod = ref(thisMonth())
const pd = ref<PriceDiffAllocPreview>({})
const pdRows = ref<PriceDiffAllocView[]>([])
const pdLoading = ref(false)
const pdAllocating = ref(false)

/** 期间下拉：期间列表 ∪ 当前月（当前月可能还没建期） */
const pdPeriods = computed(() => {
  const set = new Set<string>((rows.value || []).map(r => r.period).filter((p): p is string => !!p))
  set.add(pdPeriod.value)
  return Array.from(set).sort().reverse()
})
const pdCanAllocate = computed(() =>
  !pd.value.closed
  && !pd.value.existingAllocId
  && Math.abs(Number(pd.value.allocAmount || 0)) >= 0.005)

function thisMonth() {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`
}

function pct(v?: number) {
  return v == null ? '-' : (Number(v) * 100).toFixed(2) + '%'
}

async function loadPd() {
  if (!pdPeriod.value) return
  pdLoading.value = true
  try {
    pd.value = await previewPriceDiffAlloc(pdPeriod.value)
    pdRows.value = await listPriceDiffAlloc(pdPeriod.value)
  } finally {
    pdLoading.value = false
  }
}

async function onAllocate() {
  const p = pd.value
  await ElMessageBox.confirm(
    `期间 ${p.period}：把 1404 余额 ¥${money(p.diffBalance || 0)} 按已消耗比 ${pct(p.allocRate)} `
    + `结转 ¥${money(p.allocAmount || 0)} 进 6401，剩余 ¥${money(p.remainAmount || 0)} 留在存货。`,
    '执行材料成本差异分摊',
    { type: 'warning' },
  )
  pdAllocating.value = true
  try {
    const v = await allocatePriceDiffAlloc(pdPeriod.value)
    ElMessage.success(`已分摊 ${v.docNo}，凭证 ${v.voucherNo}`)
    await load()
    await loadPd()
  } finally {
    pdAllocating.value = false
  }
}

async function onReverse(row: PriceDiffAllocView) {
  await ElMessageBox.confirm(
    `反做 ${row.docNo}：红冲凭证落回原期间期末（${row.toDate}），原期间已关账会被拒绝。`,
    '反做分摊单',
    { type: 'warning' },
  )
  await reversePriceDiffAlloc(String(row.id))
  ElMessage.success('已反做')
  await load()
  await loadPd()
}

onMounted(() => {
  load()
  loadYears()
  loadPd()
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
.force-tag { margin-left: 4px; }
.check-body { min-height: 200px; }
.verdict { margin-bottom: 12px; }
.verdict-sub { margin-top: 4px; font-size: 12px; line-height: 1.6; }
.check-table { margin-bottom: 10px; }
.check-note { font-size: 12px; color: #909399; line-height: 1.7; }
.detail-list { padding: 4px 8px 4px 24px; }
.detail-row { display: flex; gap: 10px; font-size: 12px; line-height: 1.9; }
.detail-no { min-width: 150px; color: #303133; }
.detail-amt { min-width: 100px; text-align: right; color: #606266; }
.detail-note { color: #909399; }
.detail-more { font-size: 12px; color: #c0c4cc; padding-left: 2px; }
.detail-empty { font-size: 12px; color: #909399; padding: 2px 24px; }
.pd-card { margin-top: 16px; }
.pd-toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.pd-hint { margin-left: auto; font-size: 12px; color: #e6a23c; }
.pd-stats { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 10px; }
.pd-stat {
  flex: 1 1 150px; min-width: 150px; padding: 10px 12px;
  background: var(--el-fill-color-lighter); border-radius: 6px;
}
.pd-stat .k { display: block; font-size: 12px; color: #909399; margin-bottom: 4px; }
.pd-stat .v { font-size: 15px; font-variant-numeric: tabular-nums; }
.pd-stat .v.strong { font-weight: 600; color: var(--el-color-primary); }
.pd-note { font-size: 12px; color: #909399; line-height: 1.7; margin-bottom: 10px; }
.pd-table { margin-top: 4px; }
.neg { color: var(--el-color-danger); }
</style>
