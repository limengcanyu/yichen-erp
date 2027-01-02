<template>
  <div>
    <el-card>
      <!-- 口径说明：不可关闭。用户看到毛利表与利润表两个数字时必须能自己解释差额从哪来（设计 D8） -->
      <el-alert type="info" :closable="false" show-icon class="scope-note"
        title="本表按销售出库行计算已实现毛利，不含期末成本差异分摊与成本重估">
        <template #default>
          与「经营利润表」的毛利存在差额，差额就是那些期末调整（材料成本差异分摊、存货成本重估、完工/在制差异结转）。
          本表回答「这单 / 这个客户 / 这个物料赚了多少」，利润表回答「公司这段时间赚了多少」，两者不互相校验。
          <br />M145 起<b>收入按不含税金额</b>（出库行价内拆分的净额，历史行按含税合计兜底），与凭证 6001 口径一致；
          成本仍是出库实际成本，两边都是不含税口径，毛利率才有可比性。
        </template>
      </el-alert>

      <div class="toolbar">
        <el-date-picker v-model="range" type="daterange" unlink-panels size="default"
          value-format="YYYY-MM-DD" start-placeholder="开始" end-placeholder="结束"
          :disabled-date="disabledDate" style="width: 250px; margin-right: 8px" />
        <el-button-group style="margin-right: 12px">
          <el-button size="default" @click="quick('month')">本月</el-button>
          <el-button size="default" @click="quick('quarter')">本季</el-button>
          <el-button size="default" @click="quick('last90')">近90天</el-button>
        </el-button-group>
        <span class="field-label">维度</span>
        <el-select v-model="dimension" style="width: 130px; margin-right: 12px" @change="load()">
          <el-option v-for="d in DIMENSIONS" :key="d.value" :label="d.label" :value="d.value" />
        </el-select>
        <el-input v-model="keyword" :placeholder="keywordPlaceholder" clearable
          style="width: 210px; margin-right: 12px" @keyup.enter="load()" />
        <el-button type="primary" :loading="loading" @click="load()">查询</el-button>
        <el-button @click="reset">重置</el-button>
      </div>

      <!-- 四个数字：收入 / 成本 / 毛利额 / 毛利率。缺成本时毛利相关卡片转黄，别让用户拿虚高的数去定价 -->
      <div class="metrics">
        <div class="metric-card">
          <div class="label">收入（不含税）</div>
          <div class="value">{{ money(data?.totalRevenue) }}</div>
          <div class="sub">{{ qty(data?.totalQty) }} 件 · {{ Number(data?.lineCount || 0) }} 行</div>
        </div>
        <div class="metric-card" :class="{ warn: hasCostMissing }">
          <div class="label">成本</div>
          <div class="value">{{ money(data?.totalCost) }}</div>
          <div class="sub">按出库行实际成本</div>
        </div>
        <div class="metric-card" :class="{ warn: hasCostMissing }">
          <div class="label">毛利额</div>
          <div class="value">{{ money(data?.totalGrossAmount) }}</div>
          <div class="sub">{{ hasCostMissing ? '含缺成本行，偏高' : '收入 − 成本' }}</div>
        </div>
        <div class="metric-card" :class="{ warn: hasCostMissing }">
          <div class="label">毛利率</div>
          <div class="value">{{ rate(data?.totalGrossMarginRate) }}</div>
          <div class="sub">{{ rateHint }}</div>
        </div>
      </div>

      <el-alert v-if="data?.truncated" type="error" :closable="false" show-icon style="margin-top: 10px"
        :title="`明细行数 ${Number(data?.scannedLines || 0)} 超过上限，本次未聚合`">
        <template #default>缩小日期区间再查——半份数据的数字看起来是对的，但结论会错。</template>
      </el-alert>

      <el-alert v-if="hasCostMissing" type="warning" :closable="false" show-icon style="margin-top: 10px"
        :title="`${Number(data?.costMissingLines || 0)} 行查不到成本，已按 0 计入，毛利被高估 ${money(data?.costMissingRevenue)}`">
        <template #default>
          这些行的毛利等于 100%，不能拿去定价或考核销售。常见原因：M44 之前的出库行且库存流水也没有成本、物料没有成本价。
          修数据后刷新即可——本表每次实时计算，不落库。
        </template>
      </el-alert>

      <el-alert v-if="showUnassigned" type="info" :closable="false" show-icon style="margin-top: 10px"
        :title="`${Number(data?.unassignedLines || 0)} 行业务员未分派（${money(data?.unassignedRevenue)}）`">
        <template #default>
          业务员取的是「出库生成应收时的快照」，0 元出库不生成应收、V80 之前的历史行也都没有，所以归不进任何人。
          这些行会单独显示为「未分派」，不做任何回填。
        </template>
      </el-alert>

      <el-table v-loading="loading" :data="data?.rows || []" border size="small" class="margin-table"
        max-height="520" style="margin-top: 12px">
        <el-table-column :label="dimLabel" width="240" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="dim-code">{{ row.dimCode || '—' }}</span>
            <span v-if="row.dimName && row.dimName !== row.dimCode" class="dim-name">{{ row.dimName }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="lineCount" label="行数" width="64" align="right" />
        <el-table-column label="数量" width="90" align="right">
          <template #default="{ row }">{{ qty(row.qty) }}</template>
        </el-table-column>
        <el-table-column label="收入（不含税）" width="134" align="right">
          <template #default="{ row }">{{ money(row.revenue) }}</template>
        </el-table-column>
        <el-table-column label="成本" width="120" align="right">
          <template #default="{ row }">{{ money(row.cost) }}</template>
        </el-table-column>
        <el-table-column label="毛利额" width="120" align="right">
          <template #default="{ row }">
            <span :class="signedClass(row.grossAmount)">{{ money(row.grossAmount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="毛利率" width="112" align="right">
          <template #default="{ row }">{{ rate(row.grossMarginRate) }}</template>
        </el-table-column>
        <el-table-column label="缺成本" width="90" align="center">
          <template #default="{ row }">
            <el-tag v-if="Number(row.costMissingLines || 0) > 0" type="warning" size="small">
              {{ Number(row.costMissingLines) }} 行
            </el-tag>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>

      <div class="table-foot">
        共 {{ Number(data?.rows?.length || 0) }} 行 · 统计区间 {{ data?.from || '—' }} ~ {{ data?.to || '—' }}
        <span v-if="data?.keyword"> · 关键字「{{ data.keyword }}」同时收窄表格与上方合计（本表不与总账对账，只回答「现在看到的这批赚多少」）</span>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { salesGrossMargin, type SalesGrossMarginResponse } from '@/api/report'
import { money } from '@/utils/format'

/**
 * 销售毛利分析（M140，设计见 docs/sales-gross-margin-design.md）。
 *
 * <p>四个刻意的地方，改页面时别改回去：</p>
 * <ul>
 *   <li>顶部口径说明不可关闭（D8）：毛利表与利润表两个数字并存，差额必须能被解释；</li>
 *   <li>毛利率为 null 时显示「—」而不是 0.00%（D7）：分母 ≤ 0 的比率没有定义；</li>
 *   <li>缺成本黄条 + 该行 tag（D6）：成本当 0 会算出 100% 毛利，这条提示是防止有人拿它去定价；</li>
 *   <li>合计跟着关键字一起收窄（坑 64）：本表不与总账对账，合计只回答「现在看到的这批赚多少」，
 *       若合计取全量，筛出 1 行 2558 而合计写 4160，用户会先怀疑系统坏了。与坑 41 的存货估值刻意相反。</li>
 * </ul>
 *
 * <p>坑 68：`el-date-picker` 挂载时会用 v-model 回写一次，把代码刚设的初值清空；快捷区间的右端点
 * 若用 `new Date(y, m+1, 0)` 会晚于今天。所以 quick() 算好区间后显式传给 load()，右端点一律取今天。</p>
 *
 * <p>列宽：8 列定宽合计 934px，表体可视约 1125px，留足余量（坑 43/59：定宽列要按最长值算总和）。</p>
 */
const DIMENSIONS = [
  { value: 'CUSTOMER', label: '按客户' },
  { value: 'MATERIAL', label: '按物料' },
  { value: 'SALESMAN', label: '按业务员' },
  { value: 'PRICE_SOURCE', label: '按价格来源' }
]

const range = ref<[string, string] | null>(null)
const dimension = ref('CUSTOMER')
const keyword = ref('')
const loading = ref(false)
const data = ref<SalesGrossMarginResponse | null>(null)

const hasCostMissing = computed(() => Number(data.value?.costMissingLines || 0) > 0)
const showUnassigned = computed(() => dimension.value === 'SALESMAN' && Number(data.value?.unassignedLines || 0) > 0)
const dimLabel = computed(() => DIMENSIONS.find(d => d.value === dimension.value)?.label.replace('按', '') || '维度')
const keywordPlaceholder = computed(() => {
  if (dimension.value === 'MATERIAL') return '物料编码或名称'
  if (dimension.value === 'CUSTOMER') return '客户编码或名称'
  if (dimension.value === 'SALESMAN') return '业务员姓名'
  return 'AGREEMENT / MANUAL / 协议价'
})
const rateHint = computed(() => {
  if (data.value?.totalGrossMarginRate == null) {
    return Number(data.value?.totalRevenue || 0) <= 0 ? '收入为 0，比率无定义' : '毛利额 / 收入'
  }
  return '毛利额 / 收入'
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
  // 右端点取今天：本季/本月的月末会晚于今天，后端按 10001 拒掉
  const next: [string, string] = [from, today()]
  range.value = next
  load(next)
}

function rate(value?: number | null) {
  // null = 比率无定义（收入 ≤ 0），显示 —；0 才是真的 0.00%
  if (value == null) return '—'
  return `${Number(value).toFixed(2)}%`
}

function qty(value?: number | null) {
  return Number(value || 0).toFixed(2)
}

function signedClass(value?: number | null) {
  return Number(value || 0) < 0 ? 'negative' : ''
}

function reset() {
  range.value = null
  keyword.value = ''
  dimension.value = 'CUSTOMER'
  load()
}

async function load(explicitRange?: [string, string]) {
  loading.value = true
  try {
    const useRange = explicitRange || range.value
    // 参数里不能出现空串：空串会命中后端「不支持的统计维度」之类的校验
    const res = await salesGrossMargin({
      from: useRange?.[0],
      to: useRange?.[1],
      dimension: dimension.value,
      keyword: keyword.value || undefined
    })
    data.value = res as unknown as SalesGrossMarginResponse
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  // 默认近 90 天：区间算好后显式交给 load，不读 v-model（坑 68：picker 挂载会把初值清空）
  const now = new Date()
  const start = new Date(now)
  start.setDate(start.getDate() - 89)
  const next: [string, string] = [fmt(start), today()]
  range.value = next
  load(next)
})
</script>

<style scoped>
.scope-note {
  margin-bottom: 12px;
}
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
  border: 1px solid var(--el-border-color-light);
  border-radius: 6px;
  padding: 10px 14px;
}
.metric-card.warn {
  border-color: var(--el-color-warning);
  background: var(--el-color-warning-light-9);
}
.metric-card .label {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.metric-card .value {
  font-size: 22px;
  font-weight: 600;
  line-height: 1.5;
}
.metric-card .sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.margin-table :deep(.el-table__cell) {
  padding: 6px 0;
}
.dim-code {
  font-weight: 600;
}
.dim-name {
  color: var(--el-text-color-secondary);
  margin-left: 6px;
}
.negative {
  color: var(--el-color-danger);
}
.muted {
  color: var(--el-text-color-placeholder);
}
.table-foot {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-top: 8px;
}
</style>
