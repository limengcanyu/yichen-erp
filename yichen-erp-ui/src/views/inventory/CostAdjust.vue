<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="filters.workOrderNo" placeholder="工单号..." clearable
        style="width: 180px" @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-input
        v-model="filters.docNo" placeholder="调整单号..." clearable
        style="width: 180px" @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 150px" @change="load(1)">
        <el-option label="已重估" value="ADJUSTED" />
        <el-option label="差额过小跳过" value="SKIPPED" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button style="margin-left: auto" @click="load(pageNum)">刷新</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="调整单号" min-width="150" />
      <el-table-column prop="workOrderNo" label="工单号" min-width="150" show-overflow-tooltip />
      <el-table-column label="状态" width="120">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ADJUSTED' ? 'success' : 'info'">
            {{ row.status === 'ADJUSTED' ? '已重估' : '差额过小' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="原入库量 / 在手量" width="180">
        <template #default="{ row }">{{ $qty(row.quantity) }} / {{ $qty(row.revaluedQty) }}</template>
      </el-table-column>
      <el-table-column label="旧单价 → 新单价" width="200">
        <template #default="{ row }">{{ $price(row.oldPrice) }} → {{ $price(row.newPrice) }}</template>
      </el-table-column>
      <el-table-column label="金额差额" width="130" align="right">
        <template #default="{ row }">
          <span :class="{ 'diff-neg': Number(row.diffAmount) < 0 }">{{ $money(row.diffAmount) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="制单时间" width="160">
        <template #default="{ row }">{{ (row.createdTime || '-').replace('T', ' ').slice(0, 19) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="90" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据（MES 成本补齐后会自动生成）</span>
      </template>
    </el-table>

    <el-pagination
      class="pager" layout="total, sizes, prev, pager, next"
      :total="total" :page-size="pageSize" :page-sizes="sizes" :current-page="pageNum"
      @current-change="load" @size-change="onSizeChange"
    />

    <el-drawer v-model="detailVisible" title="成本重估详情" size="520px">
      <el-descriptions v-if="current" :column="1" border>
        <el-descriptions-item label="调整单号">{{ current.docNo }}</el-descriptions-item>
        <el-descriptions-item label="工单号">{{ current.workOrderNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="current.status === 'ADJUSTED' ? 'success' : 'info'">
            {{ current.status === 'ADJUSTED' ? '已重估' : '差额过小未动账' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="批次">{{ current.batchNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="原入库数量">{{ $qty(current.quantity) }}</el-descriptions-item>
        <el-descriptions-item label="重估在手量">{{ $qty(current.revaluedQty) }}</el-descriptions-item>
        <el-descriptions-item label="已出库数量">{{ $qty(current.realizedQty) }}</el-descriptions-item>
        <el-descriptions-item label="已实现差额">
          <span :class="{ 'diff-neg': Number(current.realizedDiffAmount) < 0 }">
            {{ $money(current.realizedDiffAmount) }}
          </span>
        </el-descriptions-item>
        <el-descriptions-item label="目标总成本">{{ $money(current.targetAmount) }}</el-descriptions-item>
        <el-descriptions-item label="成本构成">
          <span v-if="hasBreakdown(current)">{{ breakdownText(current) }}</span>
          <span v-else>-</span>
        </el-descriptions-item>
        <el-descriptions-item label="旧单价">{{ $price(current.oldPrice) }}</el-descriptions-item>
        <el-descriptions-item label="新单价">{{ $price(current.newPrice) }}</el-descriptions-item>
        <el-descriptions-item label="原入库金额">{{ $money(current.oldAmount) }}</el-descriptions-item>
        <el-descriptions-item label="金额差额">{{ $money(current.diffAmount) }}</el-descriptions-item>
        <el-descriptions-item label="备注">{{ current.remark || '-' }}</el-descriptions-item>
      </el-descriptions>
      <p class="hint">
        新单价 = 目标总成本 ÷ 原入库数量；差额只按「在手量」计入，已出库部分不追溯（留给差异分摊）。
        分项（材料 / 人工 / 费用）只用于留痕，不参与差额计算。
        已实现差额 = 单价差 × 已出库数量，进「主营业务成本」，不改历史出库流水。
      </p>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import TableSkeleton from '@/components/TableSkeleton.vue'
import { getCostAdjust, listCostAdjusts } from '@/api/inventory'
import { useListQuery } from '@/composables/useListQuery'
import { money } from '@/utils/format'

interface CostAdjustRow {
  id: string
  docNo: string
  workOrderNo?: string
  status: string
  batchNo?: string
  quantity?: number
  revaluedQty?: number
  realizedQty?: number
  realizedDiffAmount?: number
  targetAmount?: number
  materialCostAmount?: number
  laborCostAmount?: number
  overheadCostAmount?: number
  oldPrice?: number
  newPrice?: number
  oldAmount?: number
  diffAmount?: number
  remark?: string
  createdTime?: string
}

const records = ref<CostAdjustRow[]>([])
const total = ref(0)
const loading = ref(false)
const detailVisible = ref(false)
const current = ref<CostAdjustRow | null>(null)

const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  filters: { workOrderNo: 'string', docNo: 'string', status: 'string' }
})

async function fetchList() {
  loading.value = true
  try {
    const data: any = await listCostAdjusts({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      workOrderNo: (filters.workOrderNo as string) || undefined,
      docNo: (filters.docNo as string) || undefined,
      status: (filters.status as string) || undefined
    })
    records.value = data?.records || []
    total.value = Number(data?.total || 0)
  } finally {
    loading.value = false
  }
}

function hasBreakdown(row: CostAdjustRow) {
  return row.materialCostAmount != null || row.laborCostAmount != null || row.overheadCostAmount != null
}

function breakdownText(row: CostAdjustRow) {
  const parts: string[] = []
  if (row.materialCostAmount != null) parts.push(`材料 ${money(row.materialCostAmount)}`)
  if (row.laborCostAmount != null) parts.push(`人工 ${money(row.laborCostAmount)}`)
  if (row.overheadCostAmount != null) parts.push(`费用 ${money(row.overheadCostAmount)}`)
  return parts.join(' + ')
}

function load(page = 1) {
  pageNum.value = page
  syncQuery()
  fetchList()
}

function onSizeChange(size: number) {
  changeSize(size)
  syncQuery()
  fetchList()
}

async function openDetail(row: CostAdjustRow) {
  current.value = row
  detailVisible.value = true
  try {
    // id 必须原样传：19 位雪花，`Number(row.id)` 会把末尾几位舍掉 → 后端 10004（M95 修）
    const data: any = await getCostAdjust(row.id)
    if (data) current.value = data
  } catch {
    // 明细拉取失败时保留列表行数据，不阻塞查看
  }
}

watchUrl(() => fetchList())
onMounted(() => fetchList())
</script>

<style scoped>
.toolbar { display: flex; align-items: center; margin-bottom: 12px; flex-wrap: wrap; gap: 8px; }
.pager { margin-top: 12px; justify-content: flex-end; }
.diff-neg { color: var(--el-color-danger); }
.hint { margin-top: 16px; color: var(--el-text-color-secondary); font-size: 12px; line-height: 1.6; }
</style>
