<template>
  <el-card>
    <el-alert type="info" :closable="false" show-icon class="tip">
      <template #title>
        库存期初是「启用期间开始前」的库存数量与成本：系统按「期间首日 - 1 天」落成一批期初入库流水，台账与移动加权成本从期初起算。
      </template>
      <div class="tip-sub">
        期初单本身<b>不出凭证</b>——对方科目可能是实收资本、股东投入或其他应付款，只能由你在「财务 → 期初余额」里自己定。
        所以这里只负责数量与金额，对账口径是「期初单金额 vs 期初凭证里的存货科目（1403 原材料 + 1405 库存商品）借方净额」，差额只提示、不阻止保存。
        期初日期之后一旦有了业务，期初就不能再重建（否则历史流水与期初会互相矛盾）。
      </div>
    </el-alert>

    <div class="toolbar">
      <el-button :loading="loading" @click="load">刷新</el-button>
      <template v-if="view.exists && !editing">
        <el-button v-if="hasPerm('inv:opening:write')" type="primary" :disabled="(view.laterTxCount || 0) > 0"
                   @click="startEdit">重建期初</el-button>
      </template>
      <span class="hint">一个账套只有一张期初单；保存即全量重建，不做增量追加</span>
    </div>

    <!-- 已录入：只读视图 -->
    <template v-if="view.exists && !editing">
      <el-descriptions :column="4" border class="summary">
        <el-descriptions-item label="启用期间">{{ view.period }}</el-descriptions-item>
        <el-descriptions-item label="期初日期">{{ view.openingDate }}</el-descriptions-item>
        <el-descriptions-item label="明细行数">{{ view.lineCount }}</el-descriptions-item>
        <el-descriptions-item label="合计数量">{{ $qty(view.totalQty || 0) }}</el-descriptions-item>
        <el-descriptions-item label="期初金额">¥ {{ $money(view.totalAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="期初凭证存货">¥ {{ $money(view.glStockAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="差额">
          <span :class="Math.abs(view.difference || 0) < 0.01 ? 'ok' : 'warn'">
            ¥ {{ $money(view.difference || 0) }}
          </span>
        </el-descriptions-item>
      </el-descriptions>

      <el-alert
        v-if="(view.laterTxCount || 0) > 0" type="warning" :closable="false" show-icon class="later"
        :title="`期初日期之后已有 ${view.laterTxCount} 笔库存业务：期初已不可重建（重建会让这些业务的成本起算点漂移）`"
      />
      <el-alert
        v-else-if="Math.abs(view.difference || 0) >= 0.01" type="warning" :closable="false" show-icon class="later"
        :title="`期初单金额与期初凭证里的存货金额相差 ¥ ${$money(Math.abs(view.difference || 0))}：请到「财务 → 期初余额」核对存货科目`"
      />

      <el-table :data="view.lines" border class="grid">
        <el-table-column prop="materialCode" label="物料编码" width="140" show-overflow-tooltip />
        <el-table-column prop="materialName" label="物料名称" min-width="180" show-overflow-tooltip />
        <el-table-column prop="warehouseName" label="仓库" width="140" show-overflow-tooltip />
        <el-table-column label="批次" width="140">
          <template #default="{ row }">{{ row.batchNo || 'DEFAULT' }}</template>
        </el-table-column>
        <el-table-column label="数量" width="130" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="单价" width="130" align="right">
          <template #default="{ row }">¥ {{ $money(row.price || 0) }}</template>
        </el-table-column>
        <el-table-column label="金额" width="150" align="right">
          <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
        </el-table-column>
      </el-table>
    </template>

    <!-- 未录入 / 重建：编辑视图 -->
    <template v-else>
      <div class="form-line">
        <span class="label">启用期间</span>
        <el-date-picker
          v-model="period" type="month" value-format="YYYY-MM"
          placeholder="选择启用期间（如 2026-12）" style="width: 220px"
        />
        <span class="sub">期初日期 = {{ period ? openingDateOf(period) : '—' }}（期间首日 - 1 天）</span>
      </div>

      <el-table :data="rows" border class="grid" size="small">
        <el-table-column label="物料" min-width="220">
          <template #default="{ row }">
            <el-select v-model="row.materialId" filterable placeholder="选择物料" style="width: 100%"
                       @change="onMaterialChange(row)">
              <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="仓库" width="160">
          <template #default="{ row }">
            <el-select v-model="row.warehouseId" placeholder="选择仓库" style="width: 100%">
              <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="批次" width="150">
          <template #default="{ row }">
            <el-input v-model="row.batchNo" placeholder="留空 = DEFAULT" clearable />
          </template>
        </el-table-column>
        <el-table-column label="数量" width="130">
          <template #default="{ row }">
            <el-input-number v-model="row.quantity" :min="0" :controls="false" :precision="4"
                             placeholder="0.0000" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="单价" width="130">
          <template #default="{ row }">
            <el-input-number v-model="row.price" :min="0" :controls="false" :precision="4"
                             placeholder="留空 = 采购价" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="金额" width="140" align="right">
          <template #default="{ row }">¥ {{ $money(lineAmount(row)) }}</template>
        </el-table-column>
        <el-table-column label="" width="60" fixed="right">
          <template #default="{ $index }">
            <el-button link type="danger" @click="removeRow($index)">删</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="form-line">
        <el-button @click="addRow">+ 加一行</el-button>
        <el-button type="primary" plain @click="openSerialBatch">批量加序列号</el-button>
        <div class="totals">
          <span class="sum">合计数量 <b>{{ $qty(totalQty) }}</b></span>
          <span class="sum">合计金额 <b>¥ {{ $money(totalAmount) }}</b></span>
        </div>
      </div>

      <div class="form-line submit-line">
        <el-button v-if="view.exists" @click="cancelEdit">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">保存期初</el-button>
        <span class="hint">保存后会用这份明细全量重建期初流水与台账</span>
      </div>

      <!-- 序列号物料期初必须逐件一行（一行一个号、数量恒 1）：粘贴一列号 → 展开成 N 行 -->
      <el-dialog v-model="serialBatchVisible" title="批量加序列号" width="560px" append-to-body>
        <el-form label-width="80px">
          <el-form-item label="物料">
            <el-select v-model="serialBatch.materialId" filterable placeholder="选序列号管理的物料" style="width: 100%">
              <el-option v-for="m in serialMaterials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </el-form-item>
          <el-form-item label="仓库">
            <el-select v-model="serialBatch.warehouseId" placeholder="选择仓库" style="width: 100%">
              <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
            </el-select>
          </el-form-item>
          <el-form-item label="单价">
            <el-input-number v-model="serialBatch.price" :min="0" :controls="false" :precision="4"
                             placeholder="留空 = 采购价" style="width: 100%" />
          </el-form-item>
          <el-form-item label="序列号">
            <el-input v-model="serialBatch.text" type="textarea" :rows="10"
                      placeholder="每行一个，或用逗号/分号分隔（Excel 复制一列直接贴）" />
          </el-form-item>
        </el-form>
        <p class="serial-tip">
          将展开 <b>{{ serialBatchCount }}</b> 行，每行数量 1、批次 = 序列号。已存在的号会被后端拒绝。
        </p>
        <template #footer>
          <el-button @click="serialBatchVisible = false">取消</el-button>
          <el-button type="primary" @click="applySerialBatch">展开为明细行</el-button>
        </template>
      </el-dialog>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { materialApi, type BaseData } from '@/api/base'
import {
  warehouseApi, getStockOpening, saveStockOpening,
  type StockOpeningView, type Warehouse
} from '@/api/inventory'
import { useUserStore } from '@/store/user'

interface EditRow {
  materialId?: number
  warehouseId?: number
  batchNo?: string
  quantity: number | null
  price: number | null
}

const userStore = useUserStore()
const view = ref<StockOpeningView>({ exists: false, lines: [] })
const materials = ref<BaseData[]>([])
const warehouses = ref<Warehouse[]>([])
const rows = ref<EditRow[]>([])
const period = ref<string>('')
const editing = ref(false)
const loading = ref(false)
const saving = ref(false)

const totalQty = computed(() => rows.value.reduce((s, r) => s + (r.quantity || 0), 0))
const totalAmount = computed(() => rows.value.reduce((s, r) => s + lineAmount(r), 0))

function hasPerm(code?: string) { return userStore.hasPermission(code!) }

function rowMaterial(row: EditRow) {
  return materials.value.find(m => m.id === row.materialId)
}

/** 单价留空就按物料采购价预览金额（与后端 D5 同口径），最终以后端返回为准 */
function lineAmount(row: EditRow) {
  const qty = row.quantity || 0
  const price = row.price ?? rowMaterial(row)?.purchasePrice ?? 0
  return Math.round(qty * price * 10000) / 10000
}

function onMaterialChange(row: EditRow) {
  const m = rowMaterial(row)
  if (m && (row.price === null || row.price === undefined) && m.purchasePrice != null) {
    row.price = null // 保持留空，让后端按采购价回退；这里只刷新预览
  }
}

function openingDateOf(p: string) {
  const [y, m] = p.split('-').map(Number)
  if (!y || !m) return '—'
  const d = new Date(y, m - 1, 1)
  d.setDate(d.getDate() - 1)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

const serialBatchVisible = ref(false)
const serialBatch = ref<{ materialId?: number; warehouseId?: number; price: number | null; text: string }>({
  materialId: undefined, warehouseId: undefined, price: null, text: ''
})
/** 只列 tracking=SERIAL 的物料：其他物料批量加号没有意义（后端也会拒） */
const serialMaterials = computed(() => materials.value.filter(m => (m as any).tracking === 'SERIAL'))
const serialBatchCount = computed(() =>
  serialBatch.value.text.split(/[\s,;，；、]+/).map(t => t.trim()).filter(Boolean).length)

function openSerialBatch() {
  serialBatch.value = {
    materialId: undefined,
    warehouseId: warehouses.value[0]?.id,
    price: null,
    text: ''
  }
  serialBatchVisible.value = true
}

function applySerialBatch() {
  const nos = serialBatch.value.text.split(/[\s,;，；、]+/).map(t => t.trim()).filter(Boolean)
  if (!serialBatch.value.materialId || !serialBatch.value.warehouseId) {
    ElMessage.warning('请选择物料和仓库')
    return
  }
  if (nos.length === 0) {
    ElMessage.warning('请粘贴至少一个序列号')
    return
  }
  const seen = new Set(rows.value.filter(r => r.materialId === serialBatch.value.materialId).map(r => r.batchNo))
  let skipped = 0
  for (const no of nos) {
    if (seen.has(no)) { skipped++; continue }
    seen.add(no)
    rows.value.push({
      materialId: serialBatch.value.materialId,
      warehouseId: serialBatch.value.warehouseId,
      batchNo: no,
      quantity: 1,
      price: serialBatch.value.price
    })
  }
  serialBatchVisible.value = false
  ElMessage.success(skipped ? `已展开 ${nos.length - skipped} 行，跳过 ${skipped} 个重复号` : `已展开 ${nos.length} 行`)
}

function addRow() {
  rows.value.push({ materialId: undefined, warehouseId: warehouses.value[0]?.id, batchNo: '', quantity: null, price: null })
}

function removeRow(index: number) {
  rows.value.splice(index, 1)
}

function defaultPeriod() {
  const now = new Date()
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`
}

async function load() {
  loading.value = true
  try {
    view.value = await getStockOpening() as any as StockOpeningView
    if (!view.value.lines) view.value.lines = []
    if (!view.value.exists) {
      editing.value = true
      if (!period.value) period.value = defaultPeriod()
      if (!rows.value.length) addRow()
    }
  } finally {
    loading.value = false
  }
}

function startEdit() {
  editing.value = true
  period.value = view.value.period || defaultPeriod()
  rows.value = (view.value.lines || []).map(l => ({
    materialId: l.materialId,
    warehouseId: l.warehouseId,
    batchNo: l.batchNo === 'DEFAULT' ? '' : (l.batchNo || ''),
    quantity: l.quantity ?? null,
    price: l.price ?? null
  }))
  if (!rows.value.length) addRow()
}

function cancelEdit() {
  editing.value = false
  if (!view.value.exists) {
    rows.value = []
    addRow()
  }
}

async function submit() {
  const lines = rows.value
    .filter(r => r.materialId && r.warehouseId && (r.quantity || 0) > 0)
    .map(r => ({
      materialId: r.materialId!,
      warehouseId: r.warehouseId!,
      batchNo: r.batchNo?.trim() || undefined,
      quantity: r.quantity!,
      price: r.price ?? undefined
    }))
  if (!lines.length) {
    ElMessage.warning('请至少录入一行有效明细（物料、仓库、数量都要有）')
    return
  }
  saving.value = true
  try {
    view.value = await saveStockOpening({ period: period.value, lines }) as any as StockOpeningView
    editing.value = false
    ElMessage.success('库存期初已保存')
  } finally {
    saving.value = false
  }
}

onMounted(async () => {
  const [m, w] = await Promise.all([
    materialApi.list({ pageNum: 1, pageSize: 500 }),
    warehouseApi.list({ pageNum: 1, pageSize: 100 })
  ]) as any[]
  materials.value = (m?.records || []) as BaseData[]
  warehouses.value = (w?.records || []) as Warehouse[]
  await load()
})
</script>

<style scoped>
.tip { margin-bottom: 12px; }
.tip-sub { margin-top: 4px; color: var(--el-text-color-regular); font-size: 12px; line-height: 1.7; }
.toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.hint { margin-left: auto; color: var(--el-text-color-secondary); font-size: 12px; }
.summary { margin-bottom: 12px; }
.later { margin-bottom: 12px; }
.grid { margin-bottom: 12px; }
.form-line { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; }
.form-line .label { color: var(--el-text-color-regular); font-size: 13px; }
.form-line .sub { color: var(--el-text-color-secondary); font-size: 12px; }
.submit-line { margin-top: 4px; }
.totals { display: flex; align-items: center; gap: 16px; margin-left: 16px; }
.totals .sum { color: var(--el-text-color-regular); font-size: 13px; }
.totals .sum b { color: var(--el-text-color-primary); font-weight: 600; }
.ok { color: var(--el-color-success); }
.warn { color: var(--el-color-warning); font-weight: 600; }
</style>
