<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="搜索调拨单号..." clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已审核" value="APPROVED" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('inv:transfer:edit')" type="primary" style="margin-left: auto" @click="openCreate">新建调拨单</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="调拨单号" min-width="150" />
      <el-table-column prop="transferDate" label="调拨日期" width="120" />
      <el-table-column label="调出仓" min-width="110">
        <template #default="{ row }">{{ warehouseMap[row.fromWarehouseId] || row.fromWarehouseId }}</template>
      </el-table-column>
      <el-table-column label="调入仓" min-width="110">
        <template #default="{ row }">{{ warehouseMap[row.toWarehouseId] || row.toWarehouseId }}</template>
      </el-table-column>
      <el-table-column label="总数量" width="110" align="right">
        <template #default="{ row }">{{ $money(row.totalQty || 0) }}</template>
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
            v-if="hasPerm('inv:transfer:audit') && row.status === 'DRAFT'"
            link type="success" :loading="isBusy('transfer-approve:' + row.id)" @click="doApprove(row)"
          >审核</el-button>
          <el-button
            v-if="hasPerm('inv:transfer:delete') && row.status === 'DRAFT'"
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

    <!-- 新建调拨单 -->
    <el-dialog v-model="formVisible" title="新建调拨单" width="760px" top="6vh">
      <div class="doc-section__title">单据信息</div>
      <el-form label-width="90px">
        <el-row :gutter="16">
          <el-col :span="8">
            <el-form-item label="调出仓" required>
              <el-select v-model="form.fromWarehouseId" style="width: 100%">
                <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="调入仓" required>
              <el-select v-model="form.toWarehouseId" style="width: 100%">
                <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="调拨日期">
              <el-date-picker v-model="form.transferDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>

      <div class="doc-section__title" style="margin-top: 6px">调拨明细 <span class="count">{{ form.items.length }} 条</span></div>
      <el-table :data="form.items" border size="small">
        <el-table-column label="物料" min-width="200">
          <template #default="{ row }">
            <el-select v-model="row.materialId" filterable style="width: 100%">
              <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="批次" width="170">
          <template #default="{ row }">
            <el-select
              v-model="row.batchNo" clearable filterable allow-create default-first-option
              placeholder="自动（FIFO）" size="small" style="width: 100%"
            >
              <el-option
                v-for="b in batchOptions[`${form.fromWarehouseId}-${row.materialId}`] || []" :key="b"
                :label="`${b}（余 ${$qty(stockMap[`${form.fromWarehouseId}-${row.materialId}-${b}`] || 0)}）`"
                :value="b"
              />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="调出仓可用" width="120" align="right">
          <template #default="{ row }">
            {{ $qty(stockMap[`${form.fromWarehouseId}-${row.materialId}-${row.batchNo || 'DEFAULT'}`] || 0) }}
          </template>
        </el-table-column>
        <el-table-column label="调拨数量" width="150">
          <template #default="{ row }">
            <el-input-number v-model="row.quantity" :min="0" :precision="4" :controls="false" style="width: 100%" />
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
    <el-drawer v-model="detailVisible" :title="`调拨单详情 - ${detail?.transfer?.docNo || ''}`" size="560px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="单据号">{{ detail?.transfer?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="detail?.transfer?.status === 'APPROVED' ? 'success' : 'info'">
            {{ detail?.transfer?.status === 'APPROVED' ? '已审核' : '草稿' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="调出仓">{{ warehouseMap[detail?.transfer?.fromWarehouseId!] || detail?.transfer?.fromWarehouseId }}</el-descriptions-item>
        <el-descriptions-item label="调入仓">{{ warehouseMap[detail?.transfer?.toWarehouseId!] || detail?.transfer?.toWarehouseId }}</el-descriptions-item>
        <el-descriptions-item label="调拨日期">{{ detail?.transfer?.transferDate }}</el-descriptions-item>
        <el-descriptions-item label="总数量">{{ $money(detail?.transfer?.totalQty || 0) }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.transfer?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section__title" style="margin-top: 20px">明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span></div>
      <el-table :data="detail?.items" border size="small">
        <el-table-column label="物料" min-width="160">
          <template #default="{ row }">{{ materialMap[row.materialId] || row.materialId }}</template>
        </el-table-column>
        <el-table-column label="批次" width="140">
          <template #default="{ row }">{{ row.batchNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="数量" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="结转成本" width="110" align="right">
          <template #default="{ row }">{{ $price(row.price || 0) }}</template>
        </el-table-column>
      </el-table>

      <ApprovalTrace biz-type="INV_TRANSFER" :biz-id="detail?.transfer?.id" />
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
  warehouseApi, listStocks, listTransfers, getTransfer, createTransfer, approveTransfer, deleteTransfer,
  type InvTransfer
} from '@/api/inventory'
import { isBusy, rowLocked } from '@/utils/actionLock'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

interface DraftItem { materialId?: string; quantity?: number; batchNo?: string | null }

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<InvTransfer[]>([])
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
const stockMap = ref<Record<string, number>>({})
/** 批次下拉：键「仓库-物料」，值该物料在此仓的所有批次（M16-B） */
const batchOptions = ref<Record<string, string[]>>({})

const formVisible = ref(false)
const saving = ref(false)
const form = ref<{ fromWarehouseId?: string; toWarehouseId?: string; transferDate?: string; remark?: string; items: DraftItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<any>(null)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listTransfers({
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

function addRow() { form.value.items.push({}) }

async function openCreate() {
  if (warehouses.value.length < 2) {
    ElMessage.warning('至少需要两个仓库才能调拨')
    return
  }
  form.value = {
    fromWarehouseId: warehouses.value[0]?.id,
    toWarehouseId: warehouses.value[1]?.id,
    transferDate: undefined, remark: '', items: [{}]
  }
  // 台账按「物料+仓库+批次」分行，前端提示的可用量也必须按批次取，否则会显示一个提交必超量的数字
  const data = await listStocks({ pageNum: 1, pageSize: 1000 }) as any
  stockMap.value = Object.fromEntries(data.records.map((s: any) =>
    [`${s.warehouseId}-${s.materialId}-${s.batchNo}`, Number(s.quantity || 0)]))
  const grouped: Record<string, string[]> = {}
  for (const s of data.records) {
    const key = `${s.warehouseId}-${s.materialId}`
    grouped[key] = grouped[key] || []
    if (!grouped[key].includes(s.batchNo)) grouped[key].push(s.batchNo)
  }
  batchOptions.value = grouped
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.fromWarehouseId || !form.value.toWarehouseId) {
    ElMessage.warning('请选择调出仓和调入仓')
    return
  }
  if (form.value.fromWarehouseId === form.value.toWarehouseId) {
    ElMessage.warning('调出仓和调入仓不能相同')
    return
  }
  const items = form.value.items
    .filter(it => it.materialId && (it.quantity || 0) > 0)
    .map(it => ({ materialId: it.materialId!, batchNo: it.batchNo || null, quantity: it.quantity! }))
  if (items.length === 0) { ElMessage.warning('请至少填写一条数量大于 0 的明细'); return }
  saving.value = true
  try {
    await createTransfer({ ...form.value, items } as any)
    ElMessage.success('调拨单已保存')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function doApproveRaw(row: InvTransfer) {
  await ElMessageBox.confirm(`确认审核调拨单「${row.docNo}」吗？审核后两个仓库库存同时变动`, '提示', { type: 'warning' })
  await approveTransfer(row.id!)
  ElMessage.success('调拨已生效')
  await load(pageNum.value)
}

const doApprove = rowLocked<any>('transfer-approve', doApproveRaw)

async function handleDeleteRaw(row: InvTransfer) {
  await ElMessageBox.confirm(`确定删除调拨单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteTransfer(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

async function openDetail(row: InvTransfer) {
  detail.value = await getTransfer(row.id!)
  detailVisible.value = true
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
</style>
