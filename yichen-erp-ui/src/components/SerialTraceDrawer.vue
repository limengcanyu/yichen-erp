<template>
  <el-drawer v-model="visible" :title="`序列号追溯 - ${trace?.serialNo || serialNo || ''}`" size="820px">
    <div v-loading="loading">
      <el-empty v-if="!loading && !trace" description="没有这个序列号的履历" />

      <template v-else-if="trace">
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="物料">{{ trace.materialCode }} - {{ trace.materialName }}</el-descriptions-item>
          <el-descriptions-item label="当前状态">
            <el-tag size="small" :type="statusTagType(trace.status)">{{ trace.statusName || '—' }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="当前在库">
            <template v-if="(trace.onHand || []).length">
              <span v-for="(h, i) in trace.onHand" :key="i">
                {{ h.warehouseName }} {{ qty(h.quantity) }}<span v-if="i < (trace.onHand!.length - 1)">、</span>
              </span>
            </template>
            <span v-else class="muted">不在库</span>
          </el-descriptions-item>
          <el-descriptions-item label="建档来源">
            {{ SOURCE[trace.sourceType || 'MANUAL'] || '—' }}{{ trace.sourceDocNo ? ' · ' + trace.sourceDocNo : '' }}
          </el-descriptions-item>
          <el-descriptions-item label="首次入库">
            {{ (trace.firstInAt || '').replace('T', ' ').slice(0, 19) || '—' }}
          </el-descriptions-item>
          <el-descriptions-item label="关联工单">{{ trace.workOrderNo || '—' }}</el-descriptions-item>
        </el-descriptions>

        <h4 class="section">履历时间线（{{ trace.events?.length || 0 }} 条）</h4>
        <el-table :data="trace.events || []" border size="small">
          <el-table-column label="时间" width="150">
            <template #default="{ row }">{{ (row.transTime || '').replace('T', ' ').slice(0, 19) }}</template>
          </el-table-column>
          <el-table-column prop="transTypeName" label="类型" width="100" />
          <el-table-column label="单据号" min-width="140">
            <template #default="{ row }">{{ row.bizNo || '—' }}</template>
          </el-table-column>
          <el-table-column label="数量" width="80" align="right">
            <template #default="{ row }">{{ qty(row.quantity) }}</template>
          </el-table-column>
          <el-table-column label="单价" width="95" align="right">
            <template #default="{ row }">¥ {{ price(row.unitCost) }}</template>
          </el-table-column>
          <el-table-column prop="warehouseName" label="仓库" width="110" />
          <el-table-column label="往来单位" min-width="140">
            <template #default="{ row }">{{ row.partnerName || '—' }}</template>
          </el-table-column>
        </el-table>

        <template v-if="(trace.workOrderComponents || []).length">
          <h4 class="section">同工单用料（{{ trace.workOrderComponents?.length }} 行）</h4>
          <el-table :data="trace.workOrderComponents || []" border size="small">
            <el-table-column label="物料" min-width="180">
              <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
            </el-table-column>
            <el-table-column prop="batchNo" label="批次 / 序列号" min-width="180" />
            <el-table-column label="数量" width="95" align="right">
              <template #default="{ row }">{{ qty(row.quantity) }}</template>
            </el-table-column>
          </el-table>
        </template>

        <p class="hint">
          口径：全部取自库存流水（同一工单的领料与完工共用 biz_id）。只给「同工单范围内」的用料关联，
          不做「一台成品精确吃掉哪几个原材料序列号」的件级配比——那需要 MES 报工级绑定。
        </p>
      </template>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { getSerialTrace, type SerialTrace } from '@/api/serial'
import { price, qty } from '@/utils/format'

/**
 * 序列号追溯抽屉（M65 正查）。M71 从 `base/Serial.vue` 抽出来，
 * 让「序列号档案」与「全链追溯报表」共用同一份履历视图——两处各写一份的话，
 * 时间线的列宽、口径说明早晚会漂（AGENTS.md 坑 58 的同一类问题）。
 */
const props = defineProps<{ modelValue: boolean; serialNo?: string }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v)
})

const loading = ref(false)
const trace = ref<SerialTrace | null>(null)

const SOURCE: Record<string, string> = {
  PURCHASE: '采购入库',
  PRODUCTION: '生产/委外完工',
  ADJUST: '盘点/期初',
  MANUAL: '手工登记'
}

/** 追溯派生状态（不是档案状态）：SCRAPPED 在这里是「已出库」，DISPOSED 才是「已报废」 */
function statusTagType(status?: string) {
  if (status === 'IN_STOCK') return 'success'
  if (status === 'SOLD' || status === 'CONSUMED') return 'warning'
  if (status === 'DISPOSED') return 'danger'
  return 'info'
}

async function load() {
  const no = props.serialNo
  if (!no) return
  loading.value = true
  trace.value = null
  try {
    trace.value = (await getSerialTrace(no)) as any
  } finally {
    loading.value = false
  }
}

watch(
  () => [props.modelValue, props.serialNo],
  ([open]) => {
    if (open) load()
  }
)
</script>

<style scoped>
.section {
  margin: 16px 0 8px;
  font-size: 14px;
}
.muted {
  color: var(--el-text-color-secondary);
}
.hint {
  margin-top: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
</style>
