<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="搜索盘点单号..." clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已审核" value="APPROVED" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('inv:check:edit')" type="primary" style="margin-left: auto" @click="openCreate">新建盘点单</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="盘点单号" min-width="150" />
      <el-table-column prop="checkDate" label="盘点日期" width="120" />
      <el-table-column label="仓库" min-width="120">
        <template #default="{ row }">{{ warehouseMap[row.warehouseId] || row.warehouseId }}</template>
      </el-table-column>
      <el-table-column label="账面合计" width="110" align="right">
        <template #default="{ row }">{{ $qty(row.totalBookQty || 0) }}</template>
      </el-table-column>
      <el-table-column label="实盘合计" width="110" align="right">
        <template #default="{ row }">{{ $qty(row.totalRealQty || 0) }}</template>
      </el-table-column>
      <el-table-column label="差异合计" width="110" align="right">
        <template #default="{ row }">
          <span :style="{ color: Number(row.totalDiffQty) > 0 ? '#67c23a' : Number(row.totalDiffQty) < 0 ? '#f56c6c' : '' }">
            {{ Number(row.totalDiffQty || 0) > 0 ? '+' : '' }}{{ $qty(row.totalDiffQty || 0) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'APPROVED' ? 'success' : 'info'">
            {{ row.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="auditTime" label="审核时间" width="160">
        <template #default="{ row }">{{ (row.auditTime || '-').replace('T', ' ').slice(0, 19) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="200" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('inv:check:audit') && row.status === 'DRAFT'"
            link type="success" :loading="isBusy('check-approve:' + row.id)" @click="doApprove(row)"
          >审核</el-button>
          <el-button
            v-if="hasPerm('inv:check:delete') && row.status === 'DRAFT'"
            link type="danger" :loading="isBusy('delete:' + row.id)" @click="handleDelete(row)"
          >删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination
      class="pager" layout="total, prev, pager, next"
      :total="total" :page-size="pageSize" :current-page="pageNum"
      @current-change="load"
    />

    <!-- 新建盘点单 -->
    <el-dialog v-model="formVisible" title="新建盘点单" width="760px" top="6vh">
      <div class="doc-section__title">单据信息</div>
      <el-form label-width="90px">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="盘点仓库" required>
              <el-select v-model="form.warehouseId" style="width: 100%" @change="loadStockMap">
                <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="盘点日期">
              <el-date-picker v-model="form.checkDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>

      <div class="doc-section__title" style="margin-top: 6px">盘点明细 <span class="count">{{ form.items.length }} 条</span></div>
      <el-table :data="form.items" border size="small">
        <el-table-column label="物料" min-width="180">
          <template #default="{ row }">
            <el-select v-model="row.materialId" filterable style="width: 100%" @change="onMaterialChange(row)">
              <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="批次" width="170">
          <template #default="{ row }">
            <el-select
              v-model="row.batchNo" clearable filterable allow-create default-first-option
              placeholder="默认桶" size="small" style="width: 100%" @change="onBatchChange(row)"
            >
              <el-option
                v-for="b in batchOptions[row.materialId!] || []" :key="b"
                :label="`${b}（账面 ${$qty(bookMap[`${row.materialId}-${b}`] || 0)}）`" :value="b"
              />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="账面数量" width="110" align="right">
          <template #default="{ row }">{{ $qty(bookOf(row)) }}</template>
        </el-table-column>
        <el-table-column label="实盘数量" width="150">
          <template #default="{ row }">
            <el-input-number v-model="row.realQty" :min="0" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="差异" width="100" align="right">
          <template #default="{ row }">
            <!-- 未填实盘时不算差异：否则刚选完物料就显示「-账面数量」，看着像已经盘亏 -->
            <template v-if="row.realQty === undefined || row.realQty === null || row.realQty === ''">—</template>
            <template v-else>
              {{ Number(row.realQty) > bookOf(row) ? '+' : '' }}{{ $qty(Number(row.realQty) - bookOf(row)) }}
            </template>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="64" align="center">
          <template #default="{ $index }">
            <el-button link type="danger" @click="form.items.splice($index, 1)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <button type="button" class="doc-add" @click="addRow">
        <el-icon><Plus /></el-icon>
        添加物料
      </button>
      <el-button type="primary" plain size="small" style="margin-left: 8px" @click="openSerialBatch">
        批量加序列号
      </el-button>

      <!-- 序列号物料盘点必须逐件一行（一行一个号），粘贴一列号 → 展开成 N 行 -->
      <el-dialog v-model="serialBatchVisible" title="批量加序列号" width="520px" append-to-body>
        <el-form label-width="80px">
          <el-form-item label="物料">
            <el-select v-model="serialBatch.materialId" filterable placeholder="选序列号管理的物料" style="width: 100%">
              <el-option v-for="m in serialMaterials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </el-form-item>
          <el-form-item label="序列号">
            <el-input v-model="serialBatch.text" type="textarea" :rows="10"
                      placeholder="每行一个，或用逗号/分号分隔" />
          </el-form-item>
        </el-form>
        <p class="serial-tip">将展开 <b>{{ serialBatchCount }}</b> 行，每行实盘数量默认 1（可逐行改）。</p>
        <template #footer>
          <el-button @click="serialBatchVisible = false">取消</el-button>
          <el-button type="primary" @click="applySerialBatch">展开为明细行</el-button>
        </template>
      </el-dialog>

      <el-form label-width="90px" style="margin-top: 8px">
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" :title="`盘点单详情 - ${detail?.check?.docNo || ''}`" size="640px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.check?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="detail?.check?.status === 'APPROVED' ? 'success' : 'info'">
            {{ detail?.check?.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="仓库">{{ warehouseMap[detail?.check?.warehouseId!] || detail?.check?.warehouseId }}</el-descriptions-item>
        <el-descriptions-item label="盘点日期">{{ detail?.check?.checkDate }}</el-descriptions-item>
        <el-descriptions-item label="账面合计">{{ $qty(detail?.check?.totalBookQty || 0) }}</el-descriptions-item>
        <el-descriptions-item label="实盘合计">{{ $qty(detail?.check?.totalRealQty || 0) }}</el-descriptions-item>
        <el-descriptions-item label="差异合计" :span="2">{{ $qty(detail?.check?.totalDiffQty || 0) }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.check?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section__title" style="margin-top: 20px">明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span></div>
      <el-table :data="detail?.items" border size="small">
        <el-table-column label="物料" min-width="150">
          <template #default="{ row }">{{ materialMap[row.materialId] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="批次" width="130">
          <template #default="{ row }">{{ row.batchNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="账面" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.bookQty) }}</template>
        </el-table-column>
        <el-table-column label="实盘" width="90" align="right">
          <template #default="{ row }">{{ $qty(row.realQty) }}</template>
        </el-table-column>
        <el-table-column label="差异" width="90" align="right">
          <template #default="{ row }">{{ Number(row.diffQty) > 0 ? '+' : '' }}{{ $qty(row.diffQty) }}</template>
        </el-table-column>
        <el-table-column label="成本单价" width="100" align="right">
          <template #default="{ row }">{{ $price(row.price) }}</template>
        </el-table-column>
        <el-table-column label="差异金额" width="110" align="right">
          <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
        </el-table-column>
      </el-table>

      <ApprovalTrace biz-type="INV_CHECK" :biz-id="detail?.check?.id" />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { useUserStore } from '@/store/user'
import { materialApi, type BaseData } from '@/api/base'
import {
  warehouseApi, listStocks, listChecks, getCheck, createCheck, approveCheck, deleteCheck,
  type InvCheck
} from '@/api/inventory'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

interface DraftItem { materialId?: string; realQty?: number; batchNo?: string | null }

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<InvCheck[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const loading = ref(false)

const warehouses = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))
const materialMap = computed(() => Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))
const bookMap = ref<Record<string, number>>({})
/** 批次下拉：键「物料」，值该物料在本仓的批次（M16-B） */
const batchOptions = ref<Record<string, string[]>>({})

const formVisible = ref(false)
const saving = ref(false)
const form = ref<{ warehouseId?: string; checkDate?: string; remark?: string; items: DraftItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<any>(null)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listChecks({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined, status: status.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [wRes, mRes] = await Promise.all([
    warehouseApi.list({ pageNum: 1, pageSize: 100 }),
    materialApi.list({ pageNum: 1, pageSize: 200 })
  ]) as any[]
  warehouses.value = wRes.records
  materials.value = mRes.records
}

async function loadStockMap() {
  if (!form.value.warehouseId) return
  // 账面必须按批次快照：多批次物料按物料汇总会显示「合计」，盘任何一批都会算出假差异
  const data = await listStocks({ pageNum: 1, pageSize: 1000, warehouseId: form.value.warehouseId }) as any
  bookMap.value = Object.fromEntries(data.records.map((s: any) =>
    [`${s.materialId}-${s.batchNo}`, Number(s.quantity || 0)]))
  const grouped: Record<string, string[]> = {}
  for (const s of data.records) {
    grouped[s.materialId] = grouped[s.materialId] || []
    if (!grouped[s.materialId].includes(s.batchNo)) grouped[s.materialId].push(s.batchNo)
  }
  batchOptions.value = grouped
}

/** 当前行的账面数量：选了批次按该批，未选按默认桶 */
function bookOf(row: DraftItem) {
  return Number(bookMap.value[`${row.materialId}-${row.batchNo || 'DEFAULT'}`] || 0)
}

/** 该物料有真实批次时，不指定批次后端会拒绝（默认桶读成 0 会算成盘盈），提前提示 */
function hasRealBatch(materialId?: string) {
  return (batchOptions.value[materialId!] || []).some(b => b !== 'DEFAULT')
}

function onMaterialChange(row: DraftItem) {
  row.batchNo = null
  if (hasRealBatch(row.materialId)) {
    ElMessage.warning('该物料在本仓已按批次记账，请选择要盘的批次')
  }
}

function onBatchChange(row: DraftItem) {
  if (!row.batchNo && hasRealBatch(row.materialId)) {
    ElMessage.warning('未选批次按默认桶（DEFAULT）盘点，该桶账面通常为 0')
  }
}
function addRow() { form.value.items.push({}) }

const serialBatchVisible = ref(false)
const serialBatch = ref<{ materialId?: string; text: string }>({ materialId: undefined, text: '' })
const serialMaterials = computed(() => materials.value.filter(m => (m as any).tracking === 'SERIAL'))
const serialBatchCount = computed(() =>
  serialBatch.value.text.split(/[\s,;，；、]+/).map(t => t.trim()).filter(Boolean).length)

function openSerialBatch() {
  serialBatch.value = { materialId: undefined, text: '' }
  serialBatchVisible.value = true
}

function applySerialBatch() {
  const nos = serialBatch.value.text.split(/[\s,;，；、]+/).map(t => t.trim()).filter(Boolean)
  if (!serialBatch.value.materialId) {
    ElMessage.warning('请选择物料')
    return
  }
  if (nos.length === 0) {
    ElMessage.warning('请粘贴至少一个序列号')
    return
  }
  const exists = new Set(form.value.items.filter(i => i.materialId === serialBatch.value.materialId).map(i => i.batchNo))
  let skipped = 0
  for (const no of nos) {
    if (exists.has(no)) { skipped++; continue }
    exists.add(no)
    form.value.items.push({ materialId: serialBatch.value.materialId, batchNo: no, realQty: 1 })
  }
  serialBatchVisible.value = false
  ElMessage.success(skipped ? `已展开 ${nos.length - skipped} 行，跳过 ${skipped} 个重复号` : `已展开 ${nos.length} 行`)
}

function openCreate() {
  form.value = { warehouseId: warehouses.value[0]?.id, checkDate: undefined, remark: '', items: [{}] }
  bookMap.value = {}
  loadStockMap()
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.warehouseId) { ElMessage.warning('请选择盘点仓库'); return }
  const items = form.value.items
    .filter(it => it.materialId && it.realQty !== undefined && it.realQty !== null)
    .map(it => ({ materialId: it.materialId!, batchNo: it.batchNo || null, realQty: it.realQty! }))
  if (items.length === 0) { ElMessage.warning('请至少填写一条盘点明细'); return }
  saving.value = true
  try {
    await createCheck({ ...form.value, items } as any)
    ElMessage.success('盘点单已保存')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function doApproveRaw(row: InvCheck) {
  await ElMessageBox.confirm(`确认审核盘点单「${row.docNo}」吗？审核后按差异修正库存台账`, '提示', { type: 'warning' })
  await approveCheck(row.id!)
  ElMessage.success('盘点已生效')
  await load(pageNum.value)
}

const doApprove = rowLocked<any>('check-approve', doApproveRaw)

async function handleDeleteRaw(row: InvCheck) {
  await ElMessageBox.confirm(`确定删除盘点单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteCheck(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: InvCheck) {
  detail.value = await getCheck(row.id!)
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
</style>
