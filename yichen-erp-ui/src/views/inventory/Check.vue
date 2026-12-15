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
        <template #default="{ row }">{{ Number(row.totalBookQty || 0).toFixed(2) }}</template>
      </el-table-column>
      <el-table-column label="实盘合计" width="110" align="right">
        <template #default="{ row }">{{ Number(row.totalRealQty || 0).toFixed(2) }}</template>
      </el-table-column>
      <el-table-column label="差异合计" width="110" align="right">
        <template #default="{ row }">
          <span :style="{ color: Number(row.totalDiffQty) > 0 ? '#67c23a' : Number(row.totalDiffQty) < 0 ? '#f56c6c' : '' }">
            {{ Number(row.totalDiffQty || 0) > 0 ? '+' : '' }}{{ Number(row.totalDiffQty || 0).toFixed(2) }}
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
            <el-select v-model="row.materialId" filterable style="width: 100%" @change="refreshBook">
              <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="账面数量" width="110" align="right">
          <template #default="{ row }">{{ Number(bookMap[row.materialId] || 0).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="实盘数量" width="150">
          <template #default="{ row }">
            <el-input-number v-model="row.realQty" :min="0" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="差异" width="100" align="right">
          <template #default="{ row }">
            {{ Number(row.realQty || 0) > Number(bookMap[row.materialId] || 0) ? '+' : '' }}
            {{ (Number(row.realQty || 0) - Number(bookMap[row.materialId] || 0)).toFixed(2) }}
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
        <el-descriptions-item label="账面合计">{{ Number(detail?.check?.totalBookQty || 0).toFixed(2) }}</el-descriptions-item>
        <el-descriptions-item label="实盘合计">{{ Number(detail?.check?.totalRealQty || 0).toFixed(2) }}</el-descriptions-item>
        <el-descriptions-item label="差异合计" :span="2">{{ Number(detail?.check?.totalDiffQty || 0).toFixed(2) }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.check?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section__title" style="margin-top: 20px">明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span></div>
      <el-table :data="detail?.items" border size="small">
        <el-table-column label="物料" min-width="150">
          <template #default="{ row }">{{ materialMap[row.materialId] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="账面" width="90" align="right">
          <template #default="{ row }">{{ Number(row.bookQty).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="实盘" width="90" align="right">
          <template #default="{ row }">{{ Number(row.realQty).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="差异" width="90" align="right">
          <template #default="{ row }">{{ Number(row.diffQty) > 0 ? '+' : '' }}{{ Number(row.diffQty).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="成本单价" width="100" align="right">
          <template #default="{ row }">{{ Number(row.price).toFixed(4) }}</template>
        </el-table-column>
        <el-table-column label="差异金额" width="110" align="right">
          <template #default="{ row }">¥ {{ Number(row.amount).toFixed(2) }}</template>
        </el-table-column>
      </el-table>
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

interface DraftItem { materialId?: number; realQty?: number }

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
const bookMap = ref<Record<number, number>>({})

const formVisible = ref(false)
const saving = ref(false)
const form = ref<{ warehouseId?: number; checkDate?: string; remark?: string; items: DraftItem[] }>({ items: [] })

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
  const data = await listStocks({ pageNum: 1, pageSize: 200, warehouseId: form.value.warehouseId }) as any
  bookMap.value = Object.fromEntries(data.records.map((s: any) => [s.materialId, Number(s.quantity || 0)]))
}

function refreshBook() { /* 账面数量按创建时台账快照，选择物料不改变 bookMap */ }
function addRow() { form.value.items.push({}) }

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
    .map(it => ({ materialId: it.materialId!, realQty: it.realQty! }))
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
