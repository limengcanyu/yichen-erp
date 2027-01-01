<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">区间</span>
        <el-date-picker v-model="range" type="daterange" unlink-panels size="default"
          value-format="YYYY-MM-DD" start-placeholder="开始" end-placeholder="结束"
          :disabled-date="disabledDate" style="width: 250px; margin-right: 8px" />
        <el-button-group style="margin-right: 12px">
          <el-button size="default" @click="quick('month')">本月</el-button>
          <el-button size="default" @click="quick('quarter')">本季</el-button>
          <el-button size="default" @click="quick('last90')">近90天</el-button>
        </el-button-group>
        <span class="field-label">供应商</span>
        <el-select v-model="supplierId" clearable filterable placeholder="全部供应商"
          style="width: 220px; margin-right: 12px">
          <el-option v-for="s in suppliers" :key="s.id" :label="`${s.code || ''} ${s.name || ''}`.trim()" :value="s.id" />
        </el-select>
        <el-button type="primary" :loading="loading" @click="load()">查询</el-button>
      </div>

      <div class="metrics">
        <div class="metric-card">
          <div class="label">整体准时率</div>
          <div class="value">{{ rate(data?.overallOnTimeRate) }}</div>
          <div class="sub">{{ Number(data?.rows?.length || 0) }} 个供应商 · {{ Number(data?.days || 0) }} 天</div>
        </div>
        <div class="metric-card">
          <div class="label">整体退货率</div>
          <div class="value">{{ rate(data?.overallReturnRate) }}</div>
          <div class="sub">退货 {{ money(data?.totalReturnAmount) }} / 入库 {{ money(data?.totalReceiptAmount) }}</div>
        </div>
        <div class="metric-card">
          <div class="label">无承诺交期行</div>
          <div class="value">{{ Number(data?.totalNoDueRows || 0) }}</div>
          <div class="sub">不进准时率分母，需补订单行交期</div>
        </div>
        <div class="metric-card">
          <div class="label">至今一笔未收</div>
          <div class="value">{{ Number(data?.totalOpenRows || 0) }}</div>
          <div class="sub">未交 ≠ 逾期，单独提示</div>
        </div>
        <div class="metric-card">
          <div class="label">样本不足供应商</div>
          <div class="value">{{ Number(data?.sampleWarningCount || 0) }}</div>
          <div class="sub">有效入库行 &lt; 5，分数仅供参考</div>
        </div>
      </div>

      <el-table v-loading="loading" :data="data?.rows || []" border size="small" style="margin-top: 12px">
        <el-table-column label="供应商" min-width="190" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="!row.supplierName" class="muted">已删除供应商（{{ row.supplierId }}）</span>
            <span v-else>{{ row.supplierCode || '—' }} - {{ row.supplierName }}</span>
          </template>
        </el-table-column>
        <el-table-column label="准时率" width="120" align="right">
          <template #default="{ row }">
            <span :class="{ muted: row.dueRows === 0 }">{{ rate(row.onTimeRate) }}</span>
            <div class="sub-line">{{ Number(row.onTimeRows || 0) }} / {{ Number(row.dueRows || 0) }} 行</div>
          </template>
        </el-table-column>
        <el-table-column label="交付行数" width="130">
          <template #default="{ row }">
            <el-popover placement="bottom" width="300" trigger="hover" :persistent="false">
              <template #reference>
                <span class="link-cell">
                  逾期 {{ Number(row.lateRows || 0) }} · 无交期 {{ Number(row.noDueRows || 0) }}
                </span>
              </template>
              <div class="pop-title">不进准时率分母的行</div>
              <div class="pop-row">无承诺交期：{{ Number(row.noDueRows || 0) }} 行（入库了但订单行没填交期）</div>
              <div class="pop-row">至今一笔未收：{{ Number(row.openRows || 0) }} 行（交期已到但没收到货）</div>
              <div class="pop-row">首批准时但收不齐：{{ Number(row.partialLateRows || 0) }} 行（已计入逾期）</div>
            </el-popover>
          </template>
        </el-table-column>
        <el-table-column label="价格偏差率" width="120" align="right">
          <template #default="{ row }">
            <span v-if="row.deviationRate == null" class="muted">—</span>
            <span v-else :class="row.deviationRate > 0 ? 'warn' : ''">{{ pct(row.deviationRate) }}</span>
            <div class="sub-line">
              {{ Number(row.comparedRows || 0) }} 行可比 · 无基准 {{ Number(row.noAgreementRows || 0) }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="退货率" width="110" align="right">
          <template #default="{ row }">
            <span v-if="row.returnRate == null" class="muted">—</span>
            <span v-else>{{ pct(row.returnRate) }}</span>
            <div class="sub-line">{{ money(row.returnAmount) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="三维得分" width="170">
          <template #default="{ row }">
            <span class="score" :class="dimClass(row.deliveryScore)">
              交付 {{ score(row.deliveryScore) }}
            </span>
            <span class="score" :class="dimClass(row.priceScore)">
              价格 {{ score(row.priceScore) }}
            </span>
            <span class="score" :class="dimClass(row.returnScore)">
              退货 {{ score(row.returnScore) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="综合分" width="130">
          <template #default="{ row }">
            <span class="total">{{ score(row.totalScore) }}</span>
            <el-tag v-if="row.grade" size="small" :type="gradeType(row.grade)">{{ row.grade }}</el-tag>
            <el-tooltip v-if="(row.missingDims || []).length" placement="top"
              :content="`缺维度：${(row.missingDims || []).map(dimName).join('、')}，已按剩余权重归一`">
              <el-tag size="small" type="info" effect="plain">归一</el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="样本" width="80">
          <template #default="{ row }">
            <el-tag v-if="row.sampleWarning" size="small" type="warning" effect="plain">不足</el-tag>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="明细" width="90">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openDetail(row)">下钻</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">该区间没有入库、退货，也没有未收订单</span>
        </template>
      </el-table>

      <p class="footnote">
        口径：准时率分母只算「期间内有入库且订单行填了承诺交期」的行，一行只判一次（首批准时即准时，后续批次晚到不改判）；
        首批准时但至今收不齐且交期已过，仍判逾期。价格偏差基准优先取订单行上的协议价快照，为空回查价格协议，
        都没有的行不进偏差分母。退货率按金额。综合分 = 交付 40% + 价格 30% + 退货 30%，缺失维度按剩余权重归一（不当 0 分）。
      </p>
    </el-card>

    <el-dialog v-model="detailVisible" :title="detailTitle" width="820px" destroy-on-close>
      <div class="section-title">逾期交付（{{ (detailRow?.lateItems || []).length }} 条，最多 5 条）</div>
      <el-table :data="detailRow?.lateItems || []" border size="small">
        <el-table-column label="订单号" width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ row.orderDocNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="物料" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ row.materialCode || '—' }} {{ row.materialName || '' }}</template>
        </el-table-column>
        <el-table-column label="承诺交期" width="110">
          <template #default="{ row }">{{ formatDate(row.dueDate) }}</template>
        </el-table-column>
        <el-table-column label="首次入库" width="110">
          <template #default="{ row }">{{ formatDate(row.firstReceiveDate) }}</template>
        </el-table-column>
        <el-table-column label="差天数" width="90" align="right">
          <template #default="{ row }">{{ Number(row.daysLate || 0) }}</template>
        </el-table-column>
        <el-table-column label="收/订" width="110" align="right">
          <template #default="{ row }">{{ qty(row.receivedQty) }} / {{ qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="判定" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="row.reason === 'LATE' ? 'danger' : 'warning'">
              {{ row.reason === 'LATE' ? '首批晚到' : '收不齐' }}
            </el-tag>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">该供应商区间内没有逾期行</span>
        </template>
      </el-table>

      <div class="section-title" style="margin-top: 14px">
        价格偏差（{{ (detailRow?.deviationItems || []).length }} 条，最多 5 条）
      </div>
      <el-table :data="detailRow?.deviationItems || []" border size="small">
        <el-table-column label="入库单" width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ row.receiveDocNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="入库日" width="110">
          <template #default="{ row }">{{ formatDate(row.receiveDate) }}</template>
        </el-table-column>
        <el-table-column label="物料" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ row.materialCode || '—' }} {{ row.materialName || '' }}</template>
        </el-table-column>
        <el-table-column label="数量" width="90" align="right">
          <template #default="{ row }">{{ qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="入库单价" width="110" align="right">
          <template #default="{ row }">{{ money(row.price) }}</template>
        </el-table-column>
        <el-table-column label="协议基准价" width="110" align="right">
          <template #default="{ row }">{{ money(row.agreementPrice) }}</template>
        </el-table-column>
        <el-table-column label="偏差" width="100" align="right">
          <template #default="{ row }">
            <span :class="Number(row.deviationRate || 0) > 0 ? 'warn' : ''">{{ pct(row.deviationRate) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="基准来源" width="110">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">
              {{ row.baseSource === 'AGREEMENT_SNAPSHOT' ? '下单快照' : '协议表' }}
            </el-tag>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">该供应商区间内没有可比的协议价</span>
        </template>
      </el-table>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { supplierApi } from '@/api/base'
import {
  supplierPerformance,
  type SupplierPerformanceResponse,
  type SupplierPerformanceRow
} from '@/api/report'
import { money, qty } from '@/utils/format'

/**
 * 供应商绩效评分卡（M137，设计见 docs/supplier-performance-design.md）。
 *
 * <p>坑 68：`el-date-picker` 挂载时会用 v-model 回写一次，把代码刚设的初值清空；
 * 快捷区间的右端点也可能晚于今天（后端会拒），所以 quick() 必须算好区间显式传给 load()。</p>
 *
 * <p>列宽：9 列定宽合计 1070px，表体可视约 1125px，刚好不留横滚条；
 * 「三维得分」与「交付行数」都是合并列（坑 59：列不够放先问能不能合并）。</p>
 */
const suppliers = ref<Array<{ id?: string; code?: string; name?: string }>>([])
const supplierId = ref<string | undefined>(undefined)
const range = ref<[string, string] | null>(null)
const loading = ref(false)
const data = ref<SupplierPerformanceResponse | null>(null)
const detailVisible = ref(false)
const detailRow = ref<SupplierPerformanceRow | null>(null)

const detailTitle = computed(() => {
  const r = detailRow.value
  if (!r) {
    return '绩效明细'
  }
  return `${r.supplierCode || ''} ${r.supplierName || ''} - 绩效明细`.trim()
})

function fmt(d: Date) {
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

function today() {
  return fmt(new Date())
}

function disabledDate(date: Date) {
  return fmt(date) > today()
}

function quick(kind: 'month' | 'quarter' | 'last90') {
  const now = new Date()
  const year = now.getFullYear()
  const month = now.getMonth()
  let from: string
  if (kind === 'month') {
    from = fmt(new Date(year, month, 1))
  } else if (kind === 'quarter') {
    from = fmt(new Date(year, Math.floor(month / 3) * 3, 1))
  } else {
    const start = new Date(now)
    start.setDate(start.getDate() - 89)
    from = fmt(start)
  }
  // 右端点一律取今天：`new Date(y, m+1, 0)` 会晚于今天，后端按 10001 拒掉
  const next: [string, string] = [from, today()]
  range.value = next
  load(next)
}

function formatDate(value?: string | null) {
  return (value || '').replace('T', ' ').slice(0, 10) || '—'
}

function rate(value?: number | null) {
  if (value == null) {
    return '—'
  }
  return `${(Number(value) * 100).toFixed(1)}%`
}

function pct(value?: number | null) {
  if (value == null) {
    return '—'
  }
  const n = Number(value) * 100
  return `${n > 0 ? '+' : ''}${n.toFixed(2)}%`
}

function score(value?: number | null) {
  if (value == null) {
    return '—'
  }
  return Number(value).toFixed(1)
}

function dimClass(value?: number | null) {
  if (value == null) {
    return 'muted'
  }
  return Number(value) < 70 ? 'warn' : ''
}

function gradeType(grade: string) {
  if (grade === 'A') {
    return 'success'
  }
  if (grade === 'D') {
    return 'danger'
  }
  return 'warning'
}

function dimName(dim: string) {
  return { DELIVERY: '交付', PRICE: '价格', RETURN: '退货' }[dim] || dim
}

function openDetail(row: SupplierPerformanceRow) {
  detailRow.value = row
  detailVisible.value = true
}

async function load(explicit?: [string, string]) {
  const span = explicit || range.value
  if (!span || !span[0] || !span[1]) {
    return
  }
  loading.value = true
  try {
    const res = await supplierPerformance({
      from: span[0],
      to: span[1],
      supplierId: supplierId.value
    })
    data.value = res as unknown as SupplierPerformanceResponse
  } finally {
    loading.value = false
  }
}

async function loadSuppliers() {
  const res = (await supplierApi.list({ pageNum: 1, pageSize: 200 })) as unknown as {
    records?: Array<{ id?: string; code?: string; name?: string }>
  }
  suppliers.value = res?.records || []
}

onMounted(async () => {
  await loadSuppliers()
  quick('last90')
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.field-label {
  color: var(--el-text-color-regular);
  font-size: 13px;
}
.metrics {
  display: flex;
  gap: 12px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.metric-card {
  flex: 1 1 180px;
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
  font-size: 18px;
  font-weight: 600;
}
.metric-card .sub {
  margin-top: 2px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.sub-line {
  color: var(--el-text-color-secondary);
  font-size: 11px;
  line-height: 1.4;
}
.score {
  display: inline-block;
  margin-right: 4px;
  font-size: 12px;
}
.total {
  display: inline-block;
  margin-right: 4px;
  font-weight: 600;
}
.muted {
  color: var(--el-text-color-secondary);
}
.warn {
  color: var(--el-color-danger);
}
.link-cell {
  color: var(--el-color-primary);
  cursor: pointer;
  font-size: 12px;
}
.pop-title {
  margin-bottom: 6px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.pop-row {
  font-size: 12px;
  line-height: 1.7;
}
.section-title {
  margin-bottom: 6px;
  font-size: 13px;
  font-weight: 600;
}
.footnote {
  margin: 10px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
</style>
