<template>
  <div>
    <el-card>
      <!-- 筛选条：范围（仓库 + 关键字）会改变台账合计；视图（分档 / 呆滞 / 排序）不会 -->
      <div class="toolbar">
        <span class="field-label">仓库</span>
        <el-select v-model="warehouseId" clearable filterable placeholder="全部仓库"
          style="width: 180px; margin-right: 12px">
          <el-option v-for="w in warehouses" :key="w.id" :label="w.name!" :value="w.id!" />
        </el-select>
        <span class="field-label">物料</span>
        <el-input v-model="keyword" placeholder="编码或名称" clearable style="width: 200px; margin-right: 12px"
          @keyup.enter="load(1)" />
        <span class="field-label">分档</span>
        <el-select v-model="bucket" clearable placeholder="全部分档" style="width: 140px; margin-right: 12px"
          @change="load(1)">
          <el-option v-for="b in BUCKETS" :key="b.value" :label="b.label" :value="b.value" />
        </el-select>
        <span class="field-label">呆滞</span>
        <el-select v-model="idleTag" clearable placeholder="全部" style="width: 130px; margin-right: 12px"
          @change="load(1)">
          <el-option v-for="t in TAGS" :key="t.value" :label="t.label" :value="t.value" />
        </el-select>
        <span class="field-label">排序</span>
        <el-select v-model="sort" style="width: 130px; margin-right: 12px" @change="load(1)">
          <el-option label="按金额降序" value="amount" />
          <el-option label="按库龄降序" value="age" />
        </el-select>
        <el-button type="primary" :loading="loading" @click="load(1)">查询</el-button>
        <el-button @click="reset">重置</el-button>
      </div>

      <!-- 三个数字：台账合计（对账）/ 本次筛选 / 回放差额 -->
      <div class="metrics">
        <div class="metric-card">
          <div class="label">台账合计（对账口径）</div>
          <div class="value">{{ money(data?.ledgerTotalAmount) }}</div>
          <div class="sub">{{ qty(data?.ledgerTotalQty) }} 件 · 只随仓库与关键字变</div>
        </div>
        <div class="metric-card">
          <div class="label">本次筛选合计</div>
          <div class="value">{{ money(data?.filteredAmount) }}</div>
          <div class="sub">{{ qty(data?.filteredQty) }} 件 · {{ Number(data?.total || 0) }} 行</div>
        </div>
        <div class="metric-card">
          <div class="label">回放差额</div>
          <div class="value" :class="reconClass">{{ qty(data?.reconQty) }}</div>
          <div class="sub">
            <span v-if="Number(data?.overIssuedQty || 0) !== 0">出超 {{ qty(data?.overIssuedQty) }} · </span>
            流水 {{ Number(data?.txCount || 0) }} 条
          </div>
        </div>
      </div>

      <el-alert v-if="reconNonZero" type="warning" :closable="false" show-icon style="margin-top: 10px"
        title="台账与流水累计不一致，差额已归入「无入库日期」档" >
        <template #default>
          {{ Number(data?.reconQty || 0) > 0
            ? '正数 = 台账比流水多，多为期初 / 修正直改台账没写流水'
            : '负数 = 流水比台账多，多为先出后入（负库存），已从最早层裁掉' }}
        </template>
      </el-alert>

      <!-- 六档卡片：既是汇总也是快捷筛选；数字只读 buckets[]，不读 filtered* -->
      <div class="buckets">
        <div v-for="b in data?.buckets || []" :key="b.bucket" class="bucket-card"
          :class="{ active: bucket === b.bucket }" @click="toggleBucket(b.bucket!)">
          <div class="bucket-name">{{ bucketLabel(b.bucket) }}</div>
          <div class="bucket-amount">{{ money(b.amount) }}</div>
          <div class="bucket-sub">{{ qty(b.qty) }} 件 · {{ Number(b.rowCount || 0) }} 行</div>
        </div>
      </div>

      <el-table v-loading="loading" :data="data?.rows || []" border size="small"
        class="aging-table" style="margin-top: 12px">
        <el-table-column label="物料" width="190" show-overflow-tooltip>
          <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
        </el-table-column>
        <el-table-column prop="warehouseName" label="仓库" width="120" show-overflow-tooltip />
        <el-table-column prop="batchNo" label="批次" width="114" show-overflow-tooltip />
        <el-table-column label="结存量" width="80" align="right">
          <template #default="{ row }">{{ qty(row.stockQty) }}</template>
        </el-table-column>
        <el-table-column label="单价" width="90" align="right">
          <template #default="{ row }">{{ price(row.costPrice) }}</template>
        </el-table-column>
        <el-table-column label="金额" width="110" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="库龄" width="120">
          <template #default="{ row }">
            <el-popover placement="right" width="420" trigger="hover" :persistent="false">
              <template #reference>
                <span class="link-cell">{{ ageRange(row) }}</span>
              </template>
              <div class="layer-title">
                分层明细（共 {{ Number(row.layerCount || 0) }} 层<template
                  v-if="Number(row.layerCount || 0) > (row.ageDetail || []).length">，只显示最近
                  {{ (row.ageDetail || []).length }} 层</template>）
              </div>
              <el-table :data="row.ageDetail || []" size="small" border>
                <el-table-column label="入库时间" width="140">
                  <template #default="{ row: l }">
                    <span v-if="l.inTime">{{ formatDate(l.inTime) }}</span>
                    <span v-else class="muted">无入库日期</span>
                  </template>
                </el-table-column>
                <el-table-column label="数量" width="90" align="right">
                  <template #default="{ row: l }">{{ qty(l.qty) }}</template>
                </el-table-column>
                <el-table-column label="库龄" width="70" align="right">
                  <template #default="{ row: l }">{{ l.ageDays == null ? '—' : l.ageDays + ' 天' }}</template>
                </el-table-column>
                <el-table-column label="来源单" width="120" show-overflow-tooltip>
                  <template #default="{ row: l }">{{ l.bizNo || '—' }}</template>
                </el-table-column>
              </el-table>
            </el-popover>
          </template>
        </el-table-column>
        <el-table-column label="最老档位" width="110">
          <template #default="{ row }">{{ bucketLabel(row.oldestBucket) }}</template>
        </el-table-column>
        <el-table-column label="最后动销" width="116">
          <template #default="{ row }">
            <span v-if="row.lastOutDate">{{ formatDate(row.lastOutDate) }}</span>
            <span v-else class="muted">从未</span>
          </template>
        </el-table-column>
        <el-table-column label="停用天数" width="80" align="right">
          <template #default="{ row }">{{ row.idleDays == null ? '—' : row.idleDays }}</template>
        </el-table-column>
        <el-table-column label="标记" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="tagType(row.idleTag)">{{ tagLabel(row.idleTag) }}</el-tag>
          </template>
        </el-table-column>
        <template #empty>
          <span class="muted">{{ hasFilter ? '该筛选条件下没有记录' : '当前没有非限制库存' }}</span>
        </template>
      </el-table>

      <el-pagination v-if="Number(data?.total || 0) > 0" class="pager" background
        :current-page="pageNum" :page-size="pageSize" :total="Number(data?.total || 0)"
        :page-sizes="[20, 50, 100]" layout="total, sizes, prev, pager, next"
        @current-change="(p: number) => load(p)"
        @size-change="(s: number) => { pageSize = s; load(1) }" />

      <p class="footnote">
        金额 = 当前加权平均单价 × 结存数量，仅含非限制库存；库龄为 FIFO 分层估算，不对应逐批实际成本。
        <template v-if="Number(data?.qcQty || 0) !== 0 || Number(data?.blockedQty || 0) !== 0">
          另有质检 {{ qty(data?.qcQty) }}、冻结 {{ qty(data?.blockedQty) }}、锁定 {{ qty(data?.lockedQty) }} 件未进本表。
        </template>
      </p>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { warehouseApi, type Warehouse } from '@/api/inventory'
import { stockAging, type StockAgingResponse, type StockAgingRow } from '@/api/report'
import { money, price, qty } from '@/utils/format'

/**
 * 存货库龄与呆滞分析（M72）。
 *
 * <p>两个合计必须分清：台账合计是「对账口径」（只随仓库 + 关键字变），本次筛选合计是「页面口径」
 * （整行数量，跨档行会让它大于某档卡片上的数字）。卡片上的数字只读 `buckets[]`，
 * 否则点一下卡片数字自己就涨了。</p>
 */
const BUCKETS = [
  { value: '0-30', label: '0-30 天' },
  { value: '31-60', label: '31-60 天' },
  { value: '61-90', label: '61-90 天' },
  { value: '91-180', label: '91-180 天' },
  { value: '180+', label: '180 天以上' },
  { value: 'NO_DATE', label: '无入库日期' }
]

const TAGS = [
  { value: 'NORMAL', label: '正常' },
  { value: 'SLOW', label: '慢动销' },
  { value: 'DEAD', label: '呆滞' },
  { value: 'UNKNOWN', label: '未知' }
]

function bucketLabel(code?: string) {
  return BUCKETS.find(b => b.value === code)?.label || code || '—'
}

function tagLabel(code?: string) {
  return TAGS.find(t => t.value === code)?.label || code || '—'
}

function tagType(code?: string) {
  if (code === 'DEAD') return 'danger'
  if (code === 'SLOW') return 'warning'
  return 'info'
}

const warehouses = ref<Warehouse[]>([])
const warehouseId = ref<number | undefined>()
const keyword = ref('')
const bucket = ref<string | undefined>()
const idleTag = ref<string | undefined>()
const sort = ref('amount')
const pageNum = ref(1)
const pageSize = ref(20)
const loading = ref(false)
const data = ref<StockAgingResponse | null>(null)

const reconNonZero = computed(() => Number(data.value?.reconQty || 0) !== 0)
const reconClass = computed(() => (reconNonZero.value ? 'warning' : ''))
const hasFilter = computed(() => !!(warehouseId.value || keyword.value || bucket.value || idleTag.value))

function ageRange(row: StockAgingRow) {
  if (row.oldestAgeDays == null) return '无入库日期'
  if (row.newestAgeDays == null || row.oldestAgeDays === row.newestAgeDays) return `${row.oldestAgeDays} 天`
  return `${row.newestAgeDays}~${row.oldestAgeDays} 天`
}

function formatDate(value?: string | null) {
  return (value || '').replace('T', ' ').slice(0, 10) || '—'
}

function toggleBucket(value: string) {
  bucket.value = bucket.value === value ? undefined : value
  load(1)
}

function reset() {
  warehouseId.value = undefined
  keyword.value = ''
  bucket.value = undefined
  idleTag.value = undefined
  sort.value = 'amount'
  load(1)
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    // 参数里不能出现空串：空串会被序列化成 ?keyword= 并且 bucket= 也会命中后端校验
    const res = await stockAging({
      warehouseId: warehouseId.value,
      keyword: keyword.value || undefined,
      bucket: bucket.value,
      idleTag: idleTag.value,
      sort: sort.value,
      pageNum: pageNum.value,
      pageSize: pageSize.value
    })
    data.value = res as unknown as StockAgingResponse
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
  await load(1)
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
  flex: 1 1 220px;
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
.metric-card .sub {
  margin-top: 2px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.buckets {
  display: flex;
  gap: 10px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.bucket-card {
  flex: 1 1 150px;
  padding: 8px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}
.bucket-card:hover {
  border-color: var(--el-color-primary-light-5);
}
.bucket-card.active {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}
.bucket-name {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.bucket-amount {
  margin-top: 2px;
  font-size: 16px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.bucket-sub {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.link-cell {
  color: var(--el-color-primary);
  cursor: pointer;
  font-variant-numeric: tabular-nums;
}
.layer-title {
  margin-bottom: 6px;
  font-size: 12px;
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
