<template>
  <div>
    <el-card>
      <div class="toolbar">
        <span class="field-label">区间</span>
        <el-date-picker v-model="range" type="daterange" unlink-panels size="default"
          value-format="YYYY-MM-DD" start-placeholder="开始" end-placeholder="结束"
          :disabled-date="disabledDate" style="width: 260px; margin-right: 8px" />
        <el-button-group style="margin-right: 12px">
          <el-button size="default" @click="quick('month')">本月</el-button>
          <el-button size="default" @click="quick('quarter')">本季</el-button>
          <el-button size="default" @click="quick('year')">本年</el-button>
        </el-button-group>
        <span class="field-label">仓库</span>
        <el-select v-model="warehouseIds" multiple collapse-tags collapse-tags-tooltip clearable
          filterable placeholder="全部仓库" style="width: 240px; margin-right: 12px">
          <el-option v-for="w in warehouses" :key="w.id" :label="w.name!" :value="w.id!" />
        </el-select>
        <el-button type="primary" :loading="loading" @click="load()">查询</el-button>
      </div>

      <div class="metrics">
        <div class="metric-card">
          <div class="label">期末库存金额</div>
          <div class="value">{{ money(data?.totalEndValue) }}</div>
          <div class="sub">{{ Number(data?.rows?.length || 0) }} 个仓 · {{ Number(data?.periodDays || 0) }} 天</div>
        </div>
        <div class="metric-card">
          <div class="label">区间平均库存</div>
          <div class="value">{{ money(data?.totalAvgValue) }}</div>
          <div class="sub">各仓日均金额之和</div>
        </div>
        <div class="metric-card">
          <div class="label">本期销货成本</div>
          <div class="value">{{ money(data?.totalSaleCost) }}</div>
          <div class="sub">SALE_OUT 流水按仓归集</div>
        </div>
        <div class="metric-card">
          <div class="label">区间回补</div>
          <div class="value">{{ Number(data?.backfilled || 0) }}</div>
          <div class="sub">本次查询补写的仓级快照行数（幂等）</div>
        </div>
      </div>

      <el-table v-loading="loading" :data="data?.rows || []" border size="small" style="margin-top: 12px">
        <el-table-column label="仓库" min-width="190" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.unspecified" class="muted">未指定仓（台账无仓库）</span>
            <span v-else>{{ row.warehouseCode || '—' }} - {{ row.warehouseName || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="期末数量" width="110" align="right">
          <template #default="{ row }">{{ qty(row.endQty) }}</template>
        </el-table-column>
        <el-table-column label="期末金额" width="130" align="right">
          <template #default="{ row }">{{ money(row.endValue) }}</template>
        </el-table-column>
        <el-table-column label="金额占比" width="100" align="right">
          <template #default="{ row }">{{ percent(row.sharePercent) }}</template>
        </el-table-column>
        <el-table-column label="平均库存" width="130" align="right">
          <template #default="{ row }">{{ money(row.avgValue) }}</template>
        </el-table-column>
        <el-table-column label="销货成本" width="130" align="right">
          <template #default="{ row }">{{ money(row.saleCost) }}</template>
        </el-table-column>
        <el-table-column label="周转天数" width="100" align="right">
          <template #default="{ row }">
            <span v-if="row.turnoverDays == null" class="muted">—</span>
            <span v-else>{{ qty(row.turnoverDays) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="趋势" min-width="220">
          <template #default="{ row }">
            <el-popover placement="left" width="520" trigger="hover" :persistent="false">
              <template #reference>
                <span class="link-cell">{{ (row.points || []).length }} 个点</span>
              </template>
              <div class="pop-title">逐日结存金额（前向填充，无变动的日子取最近一次快照）</div>
              <el-table :data="row.points || []" size="small" border max-height="360">
                <el-table-column label="日期" width="120">
                  <template #default="{ row: p }">{{ formatDate(p.date) }}</template>
                </el-table-column>
                <el-table-column label="数量" width="110" align="right">
                  <template #default="{ row: p }">{{ qty(p.qty) }}</template>
                </el-table-column>
                <el-table-column label="金额" width="130" align="right">
                  <template #default="{ row: p }">{{ money(p.value) }}</template>
                </el-table-column>
              </el-table>
            </el-popover>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">该区间没有库存快照</span>
        </template>
      </el-table>

      <p class="footnote">
        快照按「仓库 × 物料 × 日」落库，出清当天留 0 行以便识别；周转天数 = 天数 ÷ 周转次数（销货成本 ÷ 平均库存），
        任一侧为 0 时显示「—」而不是 0。台账里没有仓库的库存单列「未指定仓」，不与真实仓混算。
      </p>
      <p class="footnote">
        历史限制：仓级快照从本功能上线后开始积累。更早的日期只有物料级合计，这些天整批归入「未指定仓」、
        真实仓显示 0（否则前向填充会把同一批货算两遍），区间合计数仍与库存台账一致。
      </p>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { warehouseApi, type Warehouse } from '@/api/inventory'
import { warehouseTrend, type WarehouseTrendResponse } from '@/api/report'
import { money, qty } from '@/utils/format'

/**
 * 按仓库存趋势（M113）：仓级日快照汇总 + 按仓周转。
 *
 * <p>坑 68：el-date-picker 挂载时会用 v-model 回写一次，把代码刚设的初值清空，
 * 所以快捷区间必须算出区间后显式传给 load()，不能读当前 v-model；
 * 并且「本月/本季/本年」的右端点会晚于今天，必须 cap 到今天，否则后端 10001。</p>
 */
const warehouses = ref<Warehouse[]>([])
const warehouseIds = ref<string[]>([])
const range = ref<[string, string] | null>(null)
const loading = ref(false)
const data = ref<WarehouseTrendResponse | null>(null)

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

function quick(kind: 'month' | 'quarter' | 'year') {
  const now = new Date()
  const year = now.getFullYear()
  const month = now.getMonth()
  let from: string
  if (kind === 'month') {
    from = fmt(new Date(year, month, 1))
  } else if (kind === 'quarter') {
    from = fmt(new Date(year, Math.floor(month / 3) * 3, 1))
  } else {
    from = fmt(new Date(year, 0, 1))
  }
  // 右端点一律取今天：`new Date(y, m+1, 0)` 会得到晚于今天的月末，后端会拒
  const next: [string, string] = [from, today()]
  range.value = next
  load(next)
}

function formatDate(value?: string | null) {
  return (value || '').replace('T', ' ').slice(0, 10) || '—'
}

function percent(value?: number) {
  const n = Number(value || 0)
  return `${n.toFixed(2)}%`
}

async function load(explicit?: [string, string]) {
  const span = explicit || range.value
  if (!span || !span[0] || !span[1]) {
    return
  }
  loading.value = true
  try {
    const res = await warehouseTrend({
      from: span[0],
      to: span[1],
      warehouseIds: warehouseIds.value.length ? warehouseIds.value : undefined
    })
    data.value = res as unknown as WarehouseTrendResponse
  } finally {
    loading.value = false
  }
}

async function loadWarehouses() {
  const res = await warehouseApi.list({ pageNum: 1, pageSize: 200 })
  warehouses.value = ((res as unknown as { records?: Warehouse[] })?.records) || []
}

onMounted(async () => {
  await loadWarehouses()
  quick('month')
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
  font-size: 18px;
  font-weight: 600;
}
.metric-card .sub {
  margin-top: 2px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.muted {
  color: var(--el-text-color-secondary);
}
.link-cell {
  color: var(--el-color-primary);
  cursor: pointer;
}
.pop-title {
  margin-bottom: 6px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.footnote {
  margin: 10px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
</style>
