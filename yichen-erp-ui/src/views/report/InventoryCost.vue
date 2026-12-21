<template>
  <el-card>
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <!-- 结存估值 -->
      <el-tab-pane label="结存估值" name="valuation">
        <div class="toolbar">
          <span class="field-label">截止日期</span>
          <el-date-picker v-model="valuationAsOf" type="date" value-format="YYYY-MM-DD"
            style="width: 150px; margin-right: 12px" @change="loadValuation" />
          <span class="field-label">仓库</span>
          <el-select v-model="valuationWarehouseId" clearable placeholder="全部仓库"
            style="width: 170px; margin-right: 12px" @change="loadValuation">
            <el-option v-for="w in warehouses" :key="w.id" :label="w.name!" :value="w.id!" />
          </el-select>
          <el-button @click="loadValuation">刷新</el-button>
          <span class="hint">点某一行进入该物料的成本明细账</span>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="4">
            <el-card shadow="never"><div class="label">物料数 / 明细行</div>
              <div class="value">{{ valuation.materialCount || 0 }} / {{ valuation.lineCount || 0 }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">结存数量</div>
              <div class="value">{{ qty(valuation.totalQty) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">结存金额</div>
              <div class="value ok">¥ {{ money(valuation.totalAmount) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">已记账 / 未记账</div>
              <div class="value">¥ {{ money(valuation.bookedAmount) }}</div>
              <div class="sub">未进总账 ¥ {{ money(valuation.unbookedAmount)
                }}{{ Number(valuation.unbookedAmount) === 0 ? '（全部已记账）' : '' }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">1405 库存商品余额</div>
              <div class="value">¥ {{ money(valuation.glAmount) }}</div>
              <div class="sub">其中期初 ¥ {{ money(valuation.openingGlAmount) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">真正对账差异</div>
              <div class="value" :class="valuation.balanced ? 'ok' : 'danger'">
                {{ valuation.balanced ? '平' : money(valuation.bookedVariance) }}</div>
              <div class="sub">{{ valuation.balanced ? '已记账业务与总账一致' : '看下方说明' }}</div></el-card>
          </el-col>
        </el-row>

        <el-alert v-if="valuation.balanced === false" type="warning" show-icon :closable="false"
          style="margin-bottom: 12px"
          :title="`账面不平：真正差异 ¥ ${money(valuation.bookedVariance)}。口径为 1405 余额 − 期初 1405 − 已记账业务金额`"
          description="常见成因：期初库存没录、有人用凭证直接调 1405、成本重估的流水金额与凭证金额不一致、四舍五入。差异本身不代表数据坏了，但要能解释。" />

        <el-alert v-if="Number(valuation.unbookedAmount) !== 0" type="info" show-icon :closable="false"
          style="margin-bottom: 12px"
          :title="`有 ¥ ${money(valuation.unbookedAmount)} 的库存变动还没进总账`"
          :description="`这部分业务不参与上面的对账判定，全口径差异（含这部分）为 ¥ ${money(valuation.variance)}。目前只有调拨与状态转移不记账（金额成对自平，不需要凭证）；采购入库、销售出库、成本重估、生产领料 / 完工入库、盘点盈亏与手工库存修正都已记账，上线前的历史流水请先跑一次补账。`" />

        <el-table :data="valuation.rows" v-loading="valuationLoading" border show-summary
          :summary-method="valuationSummary" class="report-table" @row-click="openLedgerOf" row-class-name="clickable">
          <el-table-column prop="materialCode" label="物料编码" width="118" fixed show-overflow-tooltip />
          <el-table-column prop="materialName" label="物料名称" min-width="150" fixed show-overflow-tooltip />
          <el-table-column prop="spec" label="规格" width="88" show-overflow-tooltip />
          <el-table-column prop="warehouseName" label="仓库" width="104" show-overflow-tooltip />
          <el-table-column prop="batchNo" label="批次" width="112" show-overflow-tooltip />
          <el-table-column label="非限制" width="88" align="right">
            <template #default="{ row }">{{ qty(row.qty) }}</template>
          </el-table-column>
          <el-table-column label="质检" width="78" align="right">
            <template #default="{ row }">{{ qty(row.qcQty) }}</template>
          </el-table-column>
          <el-table-column label="冻结" width="78" align="right">
            <template #default="{ row }">{{ qty(row.blockedQty) }}</template>
          </el-table-column>
          <el-table-column label="合计" width="88" align="right">
            <template #default="{ row }"><b>{{ qty(row.totalQty) }}</b></template>
          </el-table-column>
          <el-table-column label="成本单价" width="104" align="right">
            <template #default="{ row }">{{ dash(row.unitCost, price) }}</template>
          </el-table-column>
          <el-table-column label="结存金额" width="118" align="right">
            <template #default="{ row }">¥ {{ money(row.amount) }}</template>
          </el-table-column>
          <template #empty>
            <TableSkeleton v-if="valuationLoading" />
            <span v-else>截至该日期没有结存（已发完的批次不计入）</span>
          </template>
        </el-table>
        <div class="note">
          数量与金额由库存流水回放得出，<b>不读实时台账</b>，所以可以查任意历史日期。
          合计与「1405 库存商品」科目余额对账：<b>差异 = 1405 余额 − 期初 1405 − 流水回放金额</b>。
          期初 1405 来自期初余额凭证（不是库存变动），漏了它任何录过期初的账套都会显示不平。
        </div>
      </el-tab-pane>

      <!-- 成本明细账 -->
      <el-tab-pane label="成本明细账" name="ledger">
        <div class="toolbar">
          <span class="field-label">物料</span>
          <el-select v-model="ledgerMaterialId" filterable placeholder="选择物料"
            style="width: 240px; margin-right: 12px" @change="loadLedger">
            <el-option v-for="m in materials" :key="m.id" :label="`${m.code} ${m.name}`" :value="m.id!" />
          </el-select>
          <span class="field-label">仓库</span>
          <el-select v-model="ledgerWarehouseId" clearable placeholder="全部仓库"
            style="width: 150px; margin-right: 12px" @change="loadLedger">
            <el-option v-for="w in warehouses" :key="w.id" :label="w.name!" :value="w.id!" />
          </el-select>
          <span class="field-label">批次</span>
          <el-input v-model="ledgerBatchNo" clearable placeholder="全部批次"
            style="width: 130px; margin-right: 12px" @change="loadLedger" />
          <span class="field-label">区间</span>
          <el-date-picker v-model="ledgerRange" type="daterange" value-format="YYYY-MM-DD"
            start-placeholder="开始" end-placeholder="结束" style="width: 250px; margin-right: 12px"
            @change="loadLedger" />
          <el-button @click="loadLedger">查询</el-button>
        </div>

        <template v-if="ledger.materialId">
          <div class="ledger-title">
            {{ ledger.materialCode }} {{ ledger.materialName }}
            <span class="unit">单位：{{ ledger.unit || '-' }}</span>
            <span class="scope">
              {{ ledger.from }} ~ {{ ledger.to }}
              <template v-if="ledger.warehouseName"> · {{ ledger.warehouseName }}</template>
              <template v-if="ledger.batchNo"> · 批次 {{ ledger.batchNo }}</template>
              <template v-else> · 全部批次合并</template>
            </span>
          </div>

          <el-row :gutter="16" class="metrics">
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期初数量</div>
                <div class="value small">{{ qty(ledger.openingQty) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期初金额</div>
                <div class="value small">¥ {{ money(ledger.openingAmount) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期末数量</div>
                <div class="value small">{{ qty(ledger.closingQty) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期末金额</div>
                <div class="value small ok">¥ {{ money(ledger.closingAmount) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">台账结存</div>
                <div class="value small">¥ {{ money(ledger.stockAmount) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">账页 vs 台账</div>
                <div class="value small" :class="ledgerDiffZero ? 'ok' : 'danger'">
                  {{ ledgerDiffZero ? '一致' : money(ledger.amountDiff) }}</div></el-card>
            </el-col>
          </el-row>

          <el-alert v-if="!ledgerDiffZero" type="warning" show-icon :closable="false"
            style="margin-bottom: 12px"
            :title="`账页期末与台账不一致：数量差 ${qty(ledger.qtyDiff)}，金额差 ¥ ${money(ledger.amountDiff)}`"
            description="按同一物料同一仓库（同批次）比对，出现差异说明流水与台账不同步，需要核对。" />

          <el-table :data="ledger.lines" v-loading="ledgerLoading" border class="report-table" max-height="560">
            <el-table-column label="日期" width="160">
              <template #default="{ row }">{{ (row.transTime || '').replace('T', ' ').slice(0, 16) }}</template>
            </el-table-column>
            <el-table-column prop="docNo" label="单号" width="150" />
            <el-table-column label="类型" width="100">
              <template #default="{ row }">
                <span :class="dirClass(row.direction)">{{ row.transTypeName || row.transType }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="bizNo" label="业务单号" width="150" />
            <el-table-column label="入库" width="95" align="right">
              <template #default="{ row }">{{ row.direction === 'IN' ? qty(row.absQty) : '' }}</template>
            </el-table-column>
            <el-table-column label="出库" width="95" align="right">
              <template #default="{ row }">{{ row.direction === 'OUT' ? qty(row.absQty) : '' }}</template>
            </el-table-column>
            <el-table-column label="单价" width="105" align="right">
              <template #default="{ row }">{{ dash(row.unitCost, price) }}</template>
            </el-table-column>
            <el-table-column label="金额" width="120" align="right">
              <template #default="{ row }">
                <span :class="row.direction === 'ADJUST' ? 'warn' : ''">{{ money(row.costAmount) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="结存数量" width="105" align="right">
              <template #default="{ row }">{{ qty(row.balanceQty) }}</template>
            </el-table-column>
            <el-table-column label="结存金额" width="120" align="right">
              <template #default="{ row }"><b>{{ money(row.balanceAmount) }}</b></template>
            </el-table-column>
            <el-table-column label="结存单价" width="105" align="right">
              <template #default="{ row }">{{ dash(row.balanceUnitCost, price) }}</template>
            </el-table-column>
            <el-table-column label="状态" width="95">
              <template #default="{ row }">{{ statusText(row.stockStatus) }}</template>
            </el-table-column>
            <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
            <template #empty>
              <TableSkeleton v-if="ledgerLoading" />
              <span v-else>该区间没有流水（期初已包含区间之前的所有变动）</span>
            </template>
          </el-table>
          <div class="note">
            共 {{ ledger.lineCount || 0 }} 笔。金额方向按数量符号判定：入库为正、出库为负；
            <b>成本重估行不动物量，只调金额</b>（类型标橙、单价为空），所以那一行之后「结存单价」会跳变。
            结存数量与金额从期初开始逐笔累加，不取台账上的余额列。
          </div>
        </template>
        <el-empty v-else description="先选择一个物料" />
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { materialApi, type BaseData } from '@/api/base'
import { warehouseApi } from '@/api/inventory'
import { money, price, qty } from '@/utils/format'
import {
  costLedgerReport, valuationReport,
  type CostLedgerResponse, type ValuationResponse
} from '@/api/report'

const activeTab = ref('valuation')
const valuationLoading = ref(false)
const ledgerLoading = ref(false)

const materials = ref<BaseData[]>([])
const warehouses = ref<any[]>([])

const valuationAsOf = ref(fmt(new Date()))
const valuationWarehouseId = ref<number>()
const valuation = ref<ValuationResponse>({})

const ledgerMaterialId = ref<number>()
const ledgerWarehouseId = ref<number>()
const ledgerBatchNo = ref('')
const ledgerRange = ref<string[]>(defaultRange(90))
const ledger = ref<CostLedgerResponse>({})

const ledgerDiffZero = computed(() => {
  // 阈值取 1 分钱：结存金额是 4 位小数，成本单价也是 4 位，多批次「入库取整 + 出库累加」会留下厘级尾差；
  // 用 0.0001 会把 0.004 这种尾差判成「账实不符」，而界面上 money() 只显示两位 → 弹「金额差 ¥0.00」的警告。
  const d = Number(ledger.value.amountDiff ?? 0)
  return Math.abs(d) < 0.01
})

function fmt(d: Date) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
function defaultRange(days: number) {
  const end = new Date()
  const start = new Date(end.getTime() - days * 86400000)
  return [fmt(start), fmt(end)]
}
/** 单价为空（成本重估行 / 结存为 0）时不显示 0，用短横线 */
function dash(v: unknown, fn: (x: unknown) => string) {
  return v === null || v === undefined ? '-' : fn(v)
}
function dirClass(direction?: string) {
  return direction === 'IN' ? 'dir-in' : direction === 'OUT' ? 'dir-out' : 'warn'
}
function statusText(s?: string) {
  return s === 'QC' ? '质检' : s === 'BLOCKED' ? '冻结' : s ? '非限制' : '-'
}

async function loadValuation() {
  valuationLoading.value = true
  try {
    valuation.value = await valuationReport({
      asOf: valuationAsOf.value || undefined,
      warehouseId: valuationWarehouseId.value
    }) as any as ValuationResponse
  } finally { valuationLoading.value = false }
}

function valuationSummary({ columns, data }: any) {
  return columns.map((col: any, i: number) => {
    const label = col.label || ''
    if (i === 0) return '合计'
    if (label === '非限制') return qty(data.reduce((s: number, r: any) => s + Number(r.qty || 0), 0))
    if (label === '质检') return qty(data.reduce((s: number, r: any) => s + Number(r.qcQty || 0), 0))
    if (label === '冻结') return qty(data.reduce((s: number, r: any) => s + Number(r.blockedQty || 0), 0))
    if (label === '合计') return qty(data.reduce((s: number, r: any) => s + Number(r.totalQty || 0), 0))
    if (label === '结存金额') return money(data.reduce((s: number, r: any) => s + Number(r.amount || 0), 0))
    return ''
  })
}

async function loadLedger() {
  if (!ledgerMaterialId.value) {
    ledger.value = {}
    return
  }
  ledgerLoading.value = true
  try {
    ledger.value = await costLedgerReport({
      materialId: ledgerMaterialId.value,
      warehouseId: ledgerWarehouseId.value,
      batchNo: ledgerBatchNo.value || undefined,
      from: ledgerRange.value?.[0] || undefined,
      to: ledgerRange.value?.[1] || undefined
    }) as any as CostLedgerResponse
  } finally { ledgerLoading.value = false }
}

function openLedgerOf(row: any) {
  ledgerMaterialId.value = row.materialId
  ledgerWarehouseId.value = row.warehouseId
  ledgerBatchNo.value = row.batchNo && row.batchNo !== 'DEFAULT' ? row.batchNo : ''
  activeTab.value = 'ledger'
  loadLedger()
}

function onTabChange(name: string | number) {
  if (name === 'valuation' && !valuation.value.rows) loadValuation()
  if (name === 'ledger' && ledgerMaterialId.value && !ledger.value.materialId) loadLedger()
}

onMounted(async () => {
  loadValuation()
  try {
    const r: any = await materialApi.list({ pageNum: 1, pageSize: 500 })
    materials.value = r.records || []
  } catch { /* 物料列表失败不阻塞报表本体 */ }
  try {
    const r: any = await warehouseApi.list({ pageNum: 1, pageSize: 100 })
    warehouses.value = r.records || []
  } catch { ElMessage.warning('仓库列表加载失败，仓库筛选不可用') }
})
</script>

<style scoped>
.toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; margin-bottom: 16px; }
.spacer { flex: 1; }
.field-label { color: #606266; font-size: 13px; margin-right: 8px; }
.metrics { margin-bottom: 16px; }
.metrics .el-card { text-align: center; }
.label { color: #909399; font-size: 13px; }
.value { margin-top: 6px; font-size: 22px; font-weight: 600; }
.value.small { font-size: 18px; }
.value.ok { color: #67c23a; }
.value.danger { color: #f56c6c; }
.metrics .sub { margin-top: 4px; font-size: 11px; color: var(--text-secondary, #909399); }
.report-table { width: 100%; }
:deep(.clickable) { cursor: pointer; }
.ledger-title { font-weight: 600; color: #303133; margin-bottom: 12px; }
.ledger-title .unit, .ledger-title .scope { margin-left: 12px; font-weight: 400; font-size: 12px; color: #909399; }
.dir-in { color: #67c23a; }
.dir-out { color: #f56c6c; }
.warn { color: #e6a23c; font-weight: 600; }
.danger { color: #f56c6c; }
.note { margin-top: 12px; color: #909399; font-size: 12px; line-height: 1.7; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
</style>
