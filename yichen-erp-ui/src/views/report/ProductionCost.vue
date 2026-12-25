<template>
  <el-card>
    <div class="toolbar">
      <span class="field-label">期间</span>
      <el-date-picker v-model="period" type="month" value-format="YYYY-MM"
        placeholder="当月" style="width: 130px; margin-right: 12px" @change="load" />
      <el-button type="primary" @click="load">查询</el-button>
      <el-button @click="reset">回到本月</el-button>
      <span class="hint">纯查询报表：不改账、不结转，随时可刷新</span>
    </div>

    <el-alert v-if="view?.partial" type="warning" show-icon :closable="false" style="margin-bottom: 12px"
      title="这个期间还没结束，数字会继续变化"
      :description="`期间 ${view?.period} 截至 ${view?.to}，之后的领料与完工入库还会进来；关掉账再看才是月结数。`" />

    <el-alert type="info" show-icon :closable="false" style="margin-bottom: 12px"
      title="在制两个口径：总账（权威）与流水（材料 − 完工 + 归集 − 完工重估）"
      description="总账口径 = 5001 生产成本 + 5002 生产成本差异 + 5101 制造费用 的余额，已排除历史期末结转凭证；两者不一致就是账实不符，原因见下方「三科目对账」的归因列。分配额在这两个科目里一借一贷互抵，所以流水口径不加分配。" />

    <TableSkeleton v-if="loading && !view" :rows="6" />

    <template v-else-if="view">
      <el-row :gutter="12" class="metrics">
        <el-col :span="4">
          <el-card shadow="never"><div class="label">期末在制（总账）</div>
            <div class="value" :class="Number(view.wipGl) < 0 ? 'danger' : ''">¥ {{ money(view.wipGl) }}</div>
            <div class="sub">5001 + 5002 + 5101</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">期末在制（流水）</div>
            <div class="value">¥ {{ money(view.wipFlow) }}</div>
            <div class="sub">材料 − 完工 + 归集 − 重估</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">账实差额</div>
            <div class="value" :class="diffClass(view.wipDiff)">¥ {{ money(view.wipDiff) }}</div>
            <div class="sub">总账 − 流水</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">本期材料投入</div>
            <div class="value">¥ {{ money(view.periodFlow.materialAmount) }}</div>
            <div class="sub">{{ view.periodFlow.materialCount }} 笔领料</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">本期完工转出</div>
            <div class="value">¥ {{ money(view.periodFlow.receiptAmount) }}</div>
            <div class="sub">{{ view.periodFlow.receiptCount }} 笔完工</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">异常项</div>
            <div class="value" :class="view.hasWarn ? 'danger' : 'ok'">{{ view.anomalies.length }}</div>
            <div class="sub">其中 WARN {{ warnCount }}</div></el-card>
        </el-col>
      </el-row>

      <h3 class="section">成本流动（本期 vs 累计）</h3>
      <el-table :data="flowRows" border size="small" class="report-table">
        <el-table-column prop="label" label="项目" width="150" />
        <el-table-column label="本期" width="140" align="right">
          <template #default="{ row }">{{ row.period }}</template>
        </el-table-column>
        <el-table-column label="累计（截至期末）" width="150" align="right">
          <template #default="{ row }">{{ row.ytd }}</template>
        </el-table-column>
        <el-table-column prop="desc" label="口径" min-width="320" show-overflow-tooltip />
      </el-table>

      <h3 class="section">
        三科目对账
        <span v-if="canFix" class="section-actions">
          <el-button v-if="fixedAmount" size="small" :loading="fixing" @click="doRollback">撤销订正</el-button>
          <el-button v-else type="primary" size="small" :loading="fixing" @click="doFix">口径订正</el-button>
        </span>
      </h3>
      <el-alert v-if="splitHint" type="warning" show-icon :closable="false" style="margin-bottom: 12px"
        title="5001 出现贷方余额：完工凭证一直按全额贷 5001，而领料只把材料借记 5001"
        :description="splitHint" />
      <el-table :data="view.accounts" border size="small" class="report-table">
        <el-table-column label="科目" width="160">
          <template #default="{ row }">
            <b>{{ row.subjectCode }}</b> {{ row.subjectName }}
          </template>
        </el-table-column>
        <el-table-column label="应记" width="128" align="right">
          <template #default="{ row }">{{ money(row.shouldAmount) }}</template>
        </el-table-column>
        <el-table-column label="实记（总账）" width="128" align="right">
          <template #default="{ row }">{{ money(row.actualAmount) }}</template>
        </el-table-column>
        <el-table-column label="已订正" width="112" align="right">
          <template #default="{ row }">
            <span v-if="Number(row.adjustAmount)">{{ money(row.adjustAmount) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="差额" width="120" align="right">
          <template #default="{ row }">
            <span :class="diffClass(row.diff)">{{ money(row.diff) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="凭证 借 / 贷" width="168" align="right">
          <template #default="{ row }">
            {{ money(row.voucherDebit) }} / {{ money(row.voucherCredit) }}
          </template>
        </el-table-column>
        <el-table-column label="归因" min-width="360">
          <template #default="{ row }">
            <span v-if="row.cause" class="warn">{{ row.cause }}</span>
            <span v-else class="ok">对得上</span>
          </template>
        </el-table-column>
      </el-table>

      <h3 class="section">异常项</h3>
      <el-table :data="view.anomalies" border size="small" class="report-table">
        <el-table-column label="级别" width="92">
          <template #default="{ row }">
            <el-tag :type="row.level === 'WARN' ? 'danger' : 'info'" size="small">{{ row.level }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="code" label="代码" width="190" />
        <el-table-column prop="message" label="说明" min-width="480" />
        <el-table-column label="金额" width="130" align="right">
          <template #default="{ row }">{{ Number(row.amount) ? money(row.amount) : '-' }}</template>
        </el-table-column>
      </el-table>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { money } from '@/utils/format'
import { productionCostSummary } from '@/api/report'
import { fixProductionReceiptSplit, rollbackProductionReceiptSplit } from '@/api/finance'
import { useUserStore } from '@/store/user'

const period = ref<string>(thisMonth())
const loading = ref(false)
const fixing = ref(false)
const view = ref<any>(null)
const userStore = useUserStore()

/** 与后端同权限码：订正属期末调整，不新增权限（坑 48/49 三处都要改） */
const canFix = computed(() => userStore.permissionCodes.includes('fin:period:closing'))
const account5001 = computed(() => (view.value?.accounts || []).find((a: any) => a.subjectCode === '5001'))
const fixedAmount = computed(() => Number(account5001.value?.adjustAmount || 0))
const splitHint = computed(() => {
  const acc = account5001.value
  // actualAmount 是「借 − 贷」，贷方余额为负数
  if (!acc || Number(acc.actualAmount) >= 0) return ''
  return `本期 5001 实记 ${money(acc.actualAmount)}（贷方余额），应记 ${money(acc.shouldAmount)}。`
    + '若确认这是历史完工的暂估工费而不是材料在制，可点「口径订正」把它重分类到 5002；'
    + '订正不改存货合计，可随时撤销。'
})

function thisMonth() {
  const now = new Date()
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`
}

const warnCount = computed(() =>
  (view.value?.anomalies || []).filter((a: any) => a.level === 'WARN').length)

const flowRows = computed(() => {
  const v = view.value
  if (!v) return []
  const p = v.periodFlow || {}
  const y = v.ytdFlow || {}
  const both = (key: string, desc: string, label: string) => ({
    label,
    period: money(p[key]),
    ytd: money(y[key]),
    desc
  })
  return [
    both('materialAmount', 'MES 领料出库（MES_OUT / MES_ISSUE）成本，已扣退料', '材料投入'),
    both('materialReturnAmount', '退料回仓（MES_IN 且带原领料单号）：从材料投入里扣掉，单列便于核对', '其中：退料'),
    both('receiptAmount', '完工入库（MES_IN / MES_WORK_ORDER，不含退料）金额', '完工转出'),
    both('collectedAmount', '制造费用归集单（POSTED）明细合计：借 5101 / 贷 费用科目', '工费归集'),
    both('allocatedAmount', '制造费用分配批次（APPLIED）：借 5002 / 贷 5101', '费用分配'),
    both('revaluationAmount', '完工成本重估（挂完工入库流水的 COST_ADJ）：借 1405 / 贷 5002', '完工重估'),
    {
      label: '无分项完工笔数',
      period: `${p.receiptUnsplitCount || 0} / ${p.receiptCount || 0}`,
      ytd: `${y.receiptUnsplitCount || 0} / ${y.receiptCount || 0}`,
      desc: '料 / 工 / 费三列全为空的完工入库笔数：MES 没推分项，这些工单无法按构成核对'
    }
  ]
})

function diffClass(v: any) {
  const n = Number(v || 0)
  if (!n) return 'ok'
  return Math.abs(n) < 0.01 ? 'ok' : 'warn'
}

async function load() {
  loading.value = true
  try {
    view.value = await productionCostSummary(period.value || undefined)
  } finally {
    loading.value = false
  }
}

function reset() {
  period.value = thisMonth()
  load()
}

// ---------------- 口径订正（M86）

async function doFix() {
  const acc = account5001.value
  const balance = Number(acc?.actualAmount || 0)
  if (balance >= 0) {
    ElMessage.warning('5001 生产成本当前不是贷方余额，无需订正')
    return
  }
  const p = view.value?.periodFlow || {}
  const splitRatio = Number(p.receiptAmount)
    ? (Number(p.receiptSplitAmount || 0) / Number(p.receiptAmount))
    : 0
  try {
    await ElMessageBox.confirm(
      `把 ${period.value} 期间 5001 的贷方余额 ${money(Math.abs(balance))} 重分类到 5002（生产成本差异）。`
      + `本期领料 ${money(p.materialAmount)}、本期完工 ${money(p.receiptAmount)}，`
      + `其中带材料分项的只占 ${(splitRatio * 100).toFixed(1)}%。`
      + '若本期还有未完工的领料，那部分真实在制也会被当成差异一起搬走——请先确认没有在制工单。'
      + '订正不改存货合计，一期一张，可随时撤销；之后再发生完工需重新订正（按余额倒推）。',
      `确认订正 ${period.value}`,
      { type: 'warning', confirmButtonText: '确认订正', cancelButtonText: '取消' })
  } catch {
    return
  }
  fixing.value = true
  try {
    const res = await fixProductionReceiptSplit(period.value)
    ElMessage.success(`已订正 ${money(res.fixAmount)}，凭证 ${res.voucherNo || ''}`)
    await load()
  } finally {
    fixing.value = false
  }
}

async function doRollback() {
  try {
    await ElMessageBox.confirm(
      `撤销 ${period.value} 期间的订正凭证（逻辑删除，5001 / 5002 恢复订正前余额）。`,
      `确认撤销订正 ${period.value}`,
      { type: 'warning', confirmButtonText: '撤销订正', cancelButtonText: '取消' })
  } catch {
    return
  }
  fixing.value = true
  try {
    await rollbackProductionReceiptSplit(period.value)
    ElMessage.success('订正已撤销')
    await load()
  } finally {
    fixing.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  margin-bottom: 12px;
}
.field-label {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  margin-right: 6px;
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-left: 8px;
}
.metrics {
  margin-bottom: 8px;
}
.metrics .label {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.metrics .value {
  font-size: 20px;
  font-weight: 600;
  margin-top: 2px;
}
.metrics .sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-top: 2px;
}
.metrics .ok,
.ok {
  color: var(--el-color-success);
}
.metrics .danger {
  color: var(--el-color-danger);
}
.warn {
  color: var(--el-color-warning);
}
.section {
  font-size: 14px;
  margin: 16px 0 8px;
  display: flex;
  align-items: center;
  gap: 12px;
}
.section-actions {
  display: inline-flex;
  gap: 8px;
}
.muted {
  color: var(--el-text-color-placeholder);
}
.report-table {
  margin-bottom: 8px;
}
</style>
