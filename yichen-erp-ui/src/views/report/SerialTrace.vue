<template>
  <div>
    <el-card>
      <el-tabs v-model="activeTab" @tab-change="onTabChange">
        <!-- 按单据 -->
        <el-tab-pane label="按单据" name="doc">
          <div class="toolbar">
            <span class="field-label">单据号</span>
            <el-input v-model="docNo" placeholder="出库 / 收货 / 退货 / 工单 / 盘点 / 调拨 / 处置单号"
              clearable style="width: 320px; margin-right: 12px" @keyup.enter="loadDoc(1)" />
            <span class="field-label">状态</span>
            <el-select v-model="docStatus" clearable placeholder="全部状态" style="width: 200px; margin-right: 12px">
              <el-option v-for="s in TRACE_STATUS" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
            <span class="field-label">检验</span>
            <el-select v-model="docInspection" clearable placeholder="全部" style="width: 130px; margin-right: 12px">
              <el-option v-for="s in INSPECTIONS" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
            <el-button type="primary" :loading="loading" @click="loadDoc(1)">查询</el-button>
            <span class="hint">一行 = 一条流水；调拨单同一件会出现转出 / 转入两行</span>
          </div>

          <MetricCards v-if="docPage" :summary="docPage.summary" />

          <el-table v-loading="loading" :data="docPage?.rows || []" border size="small" style="margin-top: 12px">
            <el-table-column prop="serialNo" label="序列号" width="150" show-overflow-tooltip />
            <el-table-column label="物料" width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
            </el-table-column>
            <el-table-column label="本单动作" width="200">
              <template #default="{ row }">
                <el-tag size="small" :type="row.docDirection === 'IN' ? 'success' : 'warning'">
                  {{ row.docTransTypeName || row.docTransType || '—' }}
                </el-tag>
                <span class="qty-cell">{{ qty(row.docQuantity) }}</span>
                <div v-if="row.docPartnerName" class="sub">{{ row.docPartnerName }}</div>
              </template>
            </el-table-column>
            <el-table-column label="在库" width="150">
              <template #default="{ row }">
                <template v-if="Number(row.onHandQty) > 0">
                  {{ row.onHandWarehouse }} {{ qty(row.onHandQty) }}
                </template>
                <span v-else class="muted">不在库</span>
              </template>
            </el-table-column>
            <el-table-column label="当前状态" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="statusTagType(row.status)">{{ row.statusName || row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="检验结论" width="100">
              <template #default="{ row }">
                <el-tag v-if="row.inspectionStatus && row.inspectionStatus !== 'NONE'"
                  size="small" :type="row.inspectionStatus === 'FAILED' ? 'danger' : 'info'">
                  {{ inspectionLabel(row.inspectionStatus) }}
                </el-tag>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <el-table-column label="最近动作" width="170">
              <template #default="{ row }">
                <div>{{ row.lastTransTypeName || row.lastTransType || '—' }}</div>
                <div class="sub">{{ formatTime(row.lastTime) }} · {{ row.lastDocNo || '—' }}</div>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="70" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="openTrace(row)">履历</el-button>
              </template>
            </el-table-column>
            <template #empty>
              <span class="muted">{{ docNo ? '该单据没有涉及序列号件' : '输入单据号后查询' }}</span>
            </template>
          </el-table>

          <el-pagination v-if="docPage && Number(docPage.total) > 0" class="pager" background
            :current-page="docPageNum" :page-size="docPageSize" :total="Number(docPage.total || 0)"
            :page-sizes="[20, 50, 100]" layout="total, sizes, prev, pager, next"
            @current-change="(p: number) => loadDoc(p)"
            @size-change="(s: number) => { docPageSize = s; loadDoc(1) }" />
        </el-tab-pane>

        <!-- 按物料 -->
        <el-tab-pane label="按物料" name="material">
          <div class="toolbar">
            <span class="field-label">物料</span>
            <el-select v-model="materialId" clearable filterable placeholder="选择序列号物料"
              style="width: 240px; margin-right: 12px">
              <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
            <span class="field-label">关键字</span>
            <el-input v-model="keyword" placeholder="序列号 / 物料编码 / 名称" clearable
              style="width: 240px; margin-right: 12px" @keyup.enter="loadSearch(1)" />
            <span class="field-label">状态</span>
            <el-select v-model="searchStatus" clearable placeholder="全部状态" style="width: 200px; margin-right: 12px">
              <el-option v-for="s in TRACE_STATUS" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
            <span class="field-label">检验</span>
            <el-select v-model="searchInspection" clearable placeholder="全部" style="width: 130px; margin-right: 12px">
              <el-option v-for="s in INSPECTIONS" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
            <el-button type="primary" :loading="loading" @click="loadSearch(1)">查询</el-button>
            <span class="hint">物料与关键字至少填一个（不放开无条件全表扫）</span>
          </div>

          <MetricCards v-if="searchPage" :summary="searchPage.summary" />

          <el-table v-loading="loading" :data="searchPage?.rows || []" border size="small" style="margin-top: 12px">
            <el-table-column prop="serialNo" label="序列号" width="150" show-overflow-tooltip />
            <el-table-column label="物料" width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
            </el-table-column>
            <el-table-column label="在库" width="150">
              <template #default="{ row }">
                <template v-if="Number(row.onHandQty) > 0">
                  {{ row.onHandWarehouse }} {{ qty(row.onHandQty) }}
                </template>
                <span v-else class="muted">不在库</span>
              </template>
            </el-table-column>
            <el-table-column label="当前状态" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="statusTagType(row.status)">{{ row.statusName || row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="检验结论" width="100">
              <template #default="{ row }">
                <el-tag v-if="row.inspectionStatus && row.inspectionStatus !== 'NONE'"
                  size="small" :type="row.inspectionStatus === 'FAILED' ? 'danger' : 'info'">
                  {{ inspectionLabel(row.inspectionStatus) }}
                </el-tag>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <el-table-column label="最近动作" width="170">
              <template #default="{ row }">
                <div>{{ row.lastTransTypeName || row.lastTransType || '—' }}</div>
                <div class="sub">{{ formatTime(row.lastTime) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="最近单据" width="150" show-overflow-tooltip>
              <template #default="{ row }">{{ row.lastDocNo || '—' }}</template>
            </el-table-column>
            <el-table-column label="操作" width="70" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="openTrace(row)">履历</el-button>
              </template>
            </el-table-column>
            <template #empty>
              <span class="muted">{{ searched ? '没有匹配的序列号' : '选物料或填关键字后查询' }}</span>
            </template>
          </el-table>

          <el-pagination v-if="searchPage && Number(searchPage.total) > 0" class="pager" background
            :current-page="searchPageNum" :page-size="searchPageSize" :total="Number(searchPage.total || 0)"
            :page-sizes="[20, 50, 100]" layout="total, sizes, prev, pager, next"
            @current-change="(p: number) => loadSearch(p)"
            @size-change="(s: number) => { searchPageSize = s; loadSearch(1) }" />
        </el-tab-pane>

        <!-- 按客户 -->
        <el-tab-pane label="按客户" name="customer">
          <div class="toolbar">
            <span class="field-label">客户</span>
            <el-select v-model="customerId" clearable filterable placeholder="选择客户"
              style="width: 240px; margin-right: 12px">
              <el-option v-for="c in customers" :key="c.id" :label="`${c.code} - ${c.name}`" :value="c.id!" />
            </el-select>
            <span class="field-label">关键字</span>
            <el-input v-model="customerKeyword" placeholder="序列号 / 物料编码 / 名称" clearable
              style="width: 240px; margin-right: 12px" @keyup.enter="loadCustomer" />
            <el-button type="primary" :loading="loading" @click="loadCustomer">查询</el-button>
            <span class="hint">这一维度只给「买到过哪些件」，不分页、不显示状态统计（见设计 D8）</span>
          </div>

          <el-table v-loading="loading" :data="customerRows" border size="small" style="margin-top: 12px">
            <el-table-column prop="serialNo" label="序列号" width="160" show-overflow-tooltip />
            <el-table-column label="物料" width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
            </el-table-column>
            <el-table-column prop="docNo" label="出库单号" width="150" />
            <el-table-column label="出库时间" width="150">
              <template #default="{ row }">{{ formatTime(row.transTime) }}</template>
            </el-table-column>
            <el-table-column label="数量" width="90" align="right">
              <template #default="{ row }">{{ qty(row.quantity) }}</template>
            </el-table-column>
            <el-table-column prop="customerName" label="客户" min-width="140" />
            <template #empty>
              <span class="muted">{{ customerId ? '该客户没有买过序列号物料' : '选择客户后查询' }}</span>
            </template>
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <SerialTraceDrawer v-model="drawerVisible" :serial-no="drawerSerialNo" />
  </div>
</template>

<script setup lang="ts">
import { defineComponent, h, onMounted, ref } from 'vue'
import { ElCol, ElRow } from 'element-plus'
import { customerApi, materialApi, type BaseData } from '@/api/base'
import {
  serialsByCustomer, traceByDoc, traceSearch,
  type SerialSearchRow, type TracePage, type TraceRow, type TraceSummary
} from '@/api/serial'
import SerialTraceDrawer from '@/components/SerialTraceDrawer.vue'
import { qty } from '@/utils/format'

/**
 * 序列号全链追溯（M71）：三个反查维度。
 *
 * <p>`SCRAPPED` 在这里读作「已出库（盘亏 / 其他出库 / 退供应商）」——它的三种来源都不是报废，
 * 报废是 `DISPOSED`。档案页同名的 `SCRAPPED` 是「已报废」，两处各用各的中文表（设计 D14）。</p>
 */
const TRACE_STATUS = [
  { value: 'IN_STOCK', label: '在库' },
  { value: 'SOLD', label: '已售出' },
  { value: 'CONSUMED', label: '已投料' },
  { value: 'DISPOSED', label: '已报废' },
  { value: 'SCRAPPED', label: '已出库（盘亏/其他出库/退供应商）' },
  { value: 'UNKNOWN', label: '未知' }
]

const INSPECTIONS = [
  { value: 'NONE', label: '未检验' },
  { value: 'PENDING', label: '待检' },
  { value: 'PASSED', label: '合格' },
  { value: 'FAILED', label: '不合格' }
]

function inspectionLabel(code?: string) {
  return INSPECTIONS.find(s => s.value === code)?.label || code || '—'
}

function statusTagType(status?: string) {
  if (status === 'IN_STOCK') return 'success'
  if (status === 'SOLD' || status === 'CONSUMED') return 'warning'
  if (status === 'DISPOSED') return 'danger'
  return 'info'
}

function formatTime(t?: string) {
  return (t || '').replace('T', ' ').slice(0, 16) || '—'
}

const activeTab = ref('doc')
const loading = ref(false)

// ---------------- 按单据
const docNo = ref('')
const docStatus = ref('')
const docInspection = ref('')
const docPage = ref<TracePage | null>(null)
const docPageNum = ref(1)
const docPageSize = ref(20)

async function loadDoc(page = 1) {
  if (!docNo.value.trim()) {
    docPage.value = null
    return
  }
  loading.value = true
  try {
    docPage.value = await traceByDoc({
      docNo: docNo.value.trim(),
      status: docStatus.value || undefined,
      inspectionStatus: docInspection.value || undefined,
      pageNum: page,
      pageSize: docPageSize.value
    }) as any
    docPageNum.value = page
  } finally {
    loading.value = false
  }
}

// ---------------- 按物料
const materials = ref<BaseData[]>([])
const materialId = ref<string | undefined>()
const keyword = ref('')
const searchStatus = ref('')
const searchInspection = ref('')
const searchPage = ref<TracePage | null>(null)
const searchPageNum = ref(1)
const searchPageSize = ref(20)
const searched = ref(false)

async function loadSearch(page = 1) {
  if (!materialId.value && !keyword.value.trim()) {
    searchPage.value = null
    searched.value = false
    return
  }
  loading.value = true
  try {
    searchPage.value = await traceSearch({
      materialId: materialId.value,
      keyword: keyword.value.trim() || undefined,
      status: searchStatus.value || undefined,
      inspectionStatus: searchInspection.value || undefined,
      pageNum: page,
      pageSize: searchPageSize.value
    }) as any
    searchPageNum.value = page
    searched.value = true
  } finally {
    loading.value = false
  }
}

// ---------------- 按客户
const customers = ref<BaseData[]>([])
const customerId = ref<string | undefined>()
const customerKeyword = ref('')
const customerRows = ref<SerialSearchRow[]>([])

async function loadCustomer() {
  if (!customerId.value) {
    customerRows.value = []
    return
  }
  loading.value = true
  try {
    customerRows.value = (await serialsByCustomer({
      customerId: customerId.value,
      keyword: customerKeyword.value.trim() || undefined,
      limit: 200
    })) as any
  } finally {
    loading.value = false
  }
}

// ---------------- 履历抽屉
const drawerVisible = ref(false)
const drawerSerialNo = ref('')

function openTrace(row: TraceRow) {
  drawerSerialNo.value = row.serialNo || ''
  drawerVisible.value = true
}

function onTabChange(name: string) {
  if (name === 'doc' && !docPage.value && docNo.value.trim()) loadDoc(1)
  if (name === 'material' && searched.value) loadSearch(searchPageNum.value)
}

// 统计卡：summary 刻意跟着筛选走（筛了就只数筛出来的）
const MetricCards = defineComponent({
  props: { summary: { type: Object as () => TraceSummary, required: true } },
  setup(props) {
    return () => {
      const s = props.summary
      // 后端开了「long 序列化成字符串」，这里一律先 Number，否则 s.out + s.unknown 会拼成 "00"
      const n = (v: unknown) => Number(v || 0)
      const cards: [string, string, string][] = [
        ['总件数', String(n(s.total)), ''],
        ['在库', String(n(s.inStock)), 'ok'],
        ['已售出', String(n(s.sold)), ''],
        ['已报废', String(n(s.disposed)), 'danger'],
        ['检验不合格', String(n(s.failed)), n(s.failed) > 0 ? 'danger' : ''],
        ['其他（已出库 / 未知）', String(n(s.out) + n(s.unknown)), '']
      ]
      return h(ElRow, { gutter: 16, class: 'metrics', style: { marginTop: '12px' } },
        cards.map(([label, value, cls]) => h(ElCol, { span: 4 }, () =>
          h('div', { class: 'metric-card' }, [
            h('div', { class: 'label' }, label),
            h('div', { class: ['value', cls] }, value)
          ])
        ))
      )
    }
  }
})

onMounted(async () => {
  try {
    const r: any = await materialApi.list({ pageNum: 1, pageSize: 500 })
    // 只列序列号物料（batch_no 里放批号的物料不参与追溯）
    materials.value = ((r.records || []) as any[]).filter(m => m.tracking === 'SERIAL')
  } catch { /* 物料列表失败不阻塞报表本体 */ }
  try {
    const r: any = await customerApi.list({ pageNum: 1, pageSize: 500 })
    customers.value = r.records || []
  } catch { /* 同上 */ }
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
.hint {
  margin-left: 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.muted {
  color: var(--el-text-color-secondary);
}
.sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.qty-cell {
  margin-left: 6px;
  font-variant-numeric: tabular-nums;
}
.metric-card {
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
.metric-card .value.ok {
  color: var(--el-color-success);
}
.metric-card .value.danger {
  color: var(--el-color-danger);
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
