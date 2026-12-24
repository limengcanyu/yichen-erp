<template>
  <el-card>
    <div class="toolbar">
      <span class="field-label">期间</span>
      <el-date-picker v-model="period" type="month" value-format="YYYY-MM" clearable
        placeholder="全部期间" style="width: 130px; margin-right: 12px" @change="reload" />
      <span class="field-label">关键字</span>
      <el-input v-model="keyword" clearable placeholder="工单号 / 物料编码 / 物料名称"
        style="width: 240px; margin-right: 12px" @keyup.enter="reload" @clear="reload" />
      <el-checkbox v-model="onlyAbnormal" style="margin-right: 12px" @change="reload">只看异常</el-checkbox>
      <el-button type="primary" @click="reload">查询</el-button>
      <el-button @click="reset">重置</el-button>
      <span class="hint">点某一行展开该工单的分批入库明细</span>
    </div>

    <el-alert type="info" show-icon :closable="false" style="margin-bottom: 12px"
      title="实际成本 = 完工入库金额 + 成本重估差额；材料 / 人工 / 制造费用来自 MES 报工与归集"
      description="「-」表示这条流水没有分项（M59-A 之前的老数据或 MES 没归集），不是 0 元。异常行＝有完工数量但料工费全为 0，账上单价只是暂估价；老工单没有分项，也会被算进异常。" />

    <el-row :gutter="16" class="metrics">
      <el-col :span="4">
        <el-card shadow="never"><div class="label">工单数</div>
          <div class="value">{{ summary.workOrderCount || 0 }}</div>
          <div class="sub">完工数量 {{ qty(summary.quantity) }}</div></el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never"><div class="label">材料成本</div>
          <div class="value">¥ {{ money(summary.materialCost) }}</div></el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never"><div class="label">人工成本</div>
          <div class="value">¥ {{ money(summary.laborCost) }}</div></el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never"><div class="label">制造费用</div>
          <div class="value">¥ {{ money(summary.overheadCost) }}</div>
          <div class="sub">来自 MES 附加费，未含归集分配</div></el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never"><div class="label">实际成本</div>
          <div class="value ok">¥ {{ money(summary.actualCost) }}</div>
          <div class="sub">重估差额 ¥ {{ money(summary.adjustAmount) }}</div></el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never"><div class="label">异常工单</div>
          <div class="value" :class="summary.abnormalCount ? 'danger' : 'ok'">{{ summary.abnormalCount || 0 }}</div>
          <div class="sub">退料金额 ¥ {{ money(summary.returnAmount) }}</div></el-card>
      </el-col>
    </el-row>

    <el-table :data="rows" v-loading="loading" border class="report-table" @row-click="openBatches"
      :row-class-name="rowClass">
      <el-table-column prop="workOrderNo" label="工单号" width="140" fixed show-overflow-tooltip>
        <template #default="{ row }">
          <span>{{ row.workOrderNo }}</span>
          <el-tag v-if="row.abnormal" size="small" type="danger" style="margin-left: 6px">暂估</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="materialCode" label="物料编码" width="108" show-overflow-tooltip />
      <el-table-column prop="materialName" label="物料名称" min-width="150" show-overflow-tooltip />
      <el-table-column label="完工数量" width="84" align="right">
        <template #default="{ row }">{{ qty(row.quantity) }}</template>
      </el-table-column>
      <el-table-column label="材料成本" width="96" align="right">
        <template #default="{ row }">{{ component(row, row.materialCost) }}</template>
      </el-table-column>
      <el-table-column label="人工成本" width="88" align="right">
        <template #default="{ row }">{{ component(row, row.laborCost) }}</template>
      </el-table-column>
      <el-table-column label="制造费用" width="88" align="right">
        <template #default="{ row }">{{ component(row, row.overheadCost) }}</template>
      </el-table-column>
      <el-table-column label="报工工时" width="80" align="right">
        <template #default="{ row }">{{ row.laborMinutes ? `${row.laborMinutes} 分` : '-' }}</template>
      </el-table-column>
      <el-table-column label="重估差额" width="92" align="right">
        <template #default="{ row }">
          <span :class="Number(row.adjustAmount) ? 'warn' : ''">
            {{ Number(row.adjustAmount) ? money(row.adjustAmount) : '-' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="实际成本" width="100" align="right">
        <template #default="{ row }"><b>{{ money(row.actualCost) }}</b></template>
      </el-table-column>
      <el-table-column label="单位成本" width="96" align="right">
        <template #default="{ row }">{{ price(row.unitCost) }}</template>
      </el-table-column>
      <el-table-column label="退料 / 金额" width="116" align="right">
        <template #default="{ row }">
          <template v-if="Number(row.returnQty)">
            {{ qty(row.returnQty) }} / {{ money(row.returnAmount) }}
          </template>
          <template v-else>-</template>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination class="pager" background layout="total, sizes, prev, pager, next"
      :total="total" v-model:current-page="pageNum" v-model:page-size="pageSize"
      :page-sizes="[20, 50, 100]" @current-change="load" @size-change="reload" />

    <el-drawer v-model="drawer" :title="`分批入库 · ${batchTitle}`" size="760px">
      <div class="drawer-head">
        <span>完工数量 <b>{{ qty(currentRow?.quantity) }}</b></span>
        <span>实际成本 <b class="ok">¥ {{ money(currentRow?.actualCost) }}</b></span>
        <span>单位成本 <b>{{ price(currentRow?.unitCost) }}</b></span>
        <span v-if="Number(currentRow?.roundingDiff)">
          入账尾差 <b class="warn">¥ {{ money(currentRow?.roundingDiff) }}</b>
        </span>
      </div>

      <el-table :data="batches" v-loading="batchLoading" border size="small"
        show-summary :summary-method="batchSummary">
        <el-table-column prop="batchNo" label="批次" width="150" show-overflow-tooltip />
        <el-table-column label="数量" width="100" align="right">
          <template #default="{ row }">{{ qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="成本金额" width="130" align="right">
          <template #default="{ row }">{{ money(row.costAmount) }}</template>
        </el-table-column>
        <el-table-column label="单价" width="120" align="right">
          <template #default="{ row }">{{ price(row.unitCost) }}</template>
        </el-table-column>
        <el-table-column label="入库时间" min-width="150">
          <template #default="{ row }">{{ fmtTime(row.transTime) }}</template>
        </el-table-column>
      </el-table>

      <div class="drawer-tip">
        成本重估按入库流水粒度生效，所以同一张工单分多批入库时，每批单价可能不同；
        调整额记在批次对应的成本调整单上，不在工单头汇总。
      </div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { money, price, qty } from '@/utils/format'
import {
  workOrderBatches, workOrderCostReport,
  type WorkOrderBatch, type WorkOrderCostRow, type WorkOrderCostSummary
} from '@/api/report'

const loading = ref(false)
const rows = ref<WorkOrderCostRow[]>([])
const summary = ref<WorkOrderCostSummary>({})
const total = ref(0)
const period = ref<string>()
const keyword = ref('')
const onlyAbnormal = ref(false)
const pageNum = ref(1)
const pageSize = ref(20)

const drawer = ref(false)
const batchLoading = ref(false)
const batches = ref<WorkOrderBatch[]>([])
const currentRow = ref<WorkOrderCostRow>()
const batchTitle = computed(() =>
  [currentRow.value?.workOrderNo, currentRow.value?.materialCode].filter(Boolean).join(' / '))

const fmtTime = (v?: string) => (v ? v.replace('T', ' ').slice(0, 16) : '-')
const component = (row: WorkOrderCostRow, v?: number) => (row.componentMissing ? '-' : money(v))

function rowClass({ row }: { row: WorkOrderCostRow }) {
  return row.abnormal ? 'row-abnormal' : ''
}

async function load() {
  loading.value = true
  try {
    const data: any = await workOrderCostReport({
      period: period.value || undefined,
      keyword: keyword.value || undefined,
      onlyAbnormal: onlyAbnormal.value,
      pageNum: pageNum.value,
      pageSize: pageSize.value
    })
    rows.value = data?.records || []
    summary.value = data?.summary || {}
    total.value = data?.total || 0
  } finally {
    loading.value = false
  }
}

const reload = () => {
  pageNum.value = 1
  load()
}

const reset = () => {
  period.value = undefined
  keyword.value = ''
  onlyAbnormal.value = false
  reload()
}

async function openBatches(row: WorkOrderCostRow) {
  if (!row.workOrderNo) return
  currentRow.value = row
  drawer.value = true
  batchLoading.value = true
  batches.value = []
  try {
    batches.value = ((await workOrderBatches(row.workOrderNo)) as any) || []
  } finally {
    batchLoading.value = false
  }
}

/** 合计只算可见批次的数量与金额（单价不合计，没有业务含义） */
function batchSummary({ columns }: { columns: any[] }) {
  const sum = (key: 'quantity' | 'costAmount') =>
    batches.value.reduce((acc, b) => acc + Number(b[key] || 0), 0)
  return columns.map((col, index) => {
    if (index === 0) return '合计'
    if (col.property === 'quantity' || index === 1) return qty(sum('quantity'))
    if (col.property === 'costAmount' || index === 2) return money(sum('costAmount'))
    return ''
  })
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
  margin-bottom: 12px;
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
.metrics .ok {
  color: var(--el-color-success);
}
.metrics .danger {
  color: var(--el-color-danger);
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.report-table :deep(.row-abnormal) {
  background: var(--el-color-danger-light-9);
}
.warn {
  color: var(--el-color-warning);
}
.ok {
  color: var(--el-color-success);
}
.drawer-head {
  display: flex;
  gap: 20px;
  flex-wrap: wrap;
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-bottom: 12px;
}
.drawer-head b {
  color: var(--el-text-color-primary);
  margin-left: 4px;
}
.drawer-tip {
  margin-top: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
</style>
