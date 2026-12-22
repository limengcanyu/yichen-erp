<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="materialId" placeholder="全部物料" clearable filterable style="width: 220px; margin-right: 12px" @change="load(1)">
        <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
      </el-select>
      <el-select v-model="warehouseId" placeholder="全部仓库" clearable style="width: 180px; margin-right: 12px" @change="load(1)">
        <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
      </el-select>
      <el-select v-model="stockStatusFilter" placeholder="全部库存状态" clearable style="width: 170px; margin-right: 12px" @change="load(1)">
        <el-option label="有质检库存" value="HAS_QC" />
        <el-option label="有冻结库存" value="HAS_BLOCKED" />
        <el-option label="有隔离库存（任一）" value="RESTRICTED" />
      </el-select>
      <el-input v-model="batchNoFilter" placeholder="批次号（模糊）" clearable style="width: 160px; margin-right: 12px" @keyup.enter="load(1)" @clear="load(1)">
        <template #prefix>批次</template>
      </el-input>
      <el-button @click="load(1)">查询</el-button>
      <el-button :type="warningOnly ? 'warning' : 'default'" @click="toggleWarning">
        {{ warningOnly ? '显示全部' : '只看预警' }}
      </el-button>
      <el-button v-if="hasPerm('inv:stock:safety')" @click="openSafety">安全库存</el-button>
      <el-button :loading="exporting" style="margin-left: auto" @click="exportCsv">导出 CSV</el-button>
      <el-button
        v-if="hasPerm('inv:stock:adjust')"
        type="primary" @click="openAdjust"
      >库存调整</el-button>
    </div>

    <el-table :data="stocks" v-loading="loading" border>
      <el-table-column label="物料" min-width="190">
        <template #default="{ row }">{{ materialMap[row.materialId] || row.materialId }}</template>
      </el-table-column>
      <el-table-column label="仓库" min-width="110">
        <template #default="{ row }">{{ warehouseMap[row.warehouseId] || row.warehouseId }}</template>
      </el-table-column>
      <el-table-column label="批次" width="95">
        <template #default="{ row }">
          <!-- 批次可点击：跳到批次档案看效期与正反向追溯（批次档案页按 keyword 筛选） -->
          <el-button link type="primary" @click="goBatch(row.batchNo)">{{ row.batchNo }}</el-button>
        </template>
      </el-table-column>
      <el-table-column label="可用量" width="95" align="right">
        <template #header>
          <el-tooltip content="非限制使用库存（SAP LABST），可直接出库" placement="top">
            <span>可用量</span>
          </el-tooltip>
        </template>
        <template #default="{ row }">
          <span :style="{ color: isWarning(row) ? '#f56c6c' : '' , fontWeight: isWarning(row) ? 600 : 400 }">
            {{ $qty(row.quantity || 0) }}
          </span>
          <el-tag v-if="isWarning(row)" type="danger" size="small" style="margin-left: 4px">低库存</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="质检库存" width="95" align="right">
        <template #default="{ row }">
          <span :style="{ color: Number(row.qcQty || 0) > 0 ? '#e6a23c' : '' }">
            {{ Number(row.qcQty || 0) > 0 ? $qty(row.qcQty) : '-' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="冻结库存" width="95" align="right">
        <template #default="{ row }">
          <span :style="{ color: Number(row.blockedQty || 0) > 0 ? '#f56c6c' : '' }">
            {{ Number(row.blockedQty || 0) > 0 ? $qty(row.blockedQty) : '-' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="安全库存" width="85" align="right">
        <template #default="{ row }">{{ $qty(row.safetyQty || 0) }}</template>
      </el-table-column>
      <el-table-column label="锁定数量" width="85" align="right">
        <template #default="{ row }">{{ $qty(row.lockedQty || 0) }}</template>
      </el-table-column>
      <el-table-column label="成本单价" width="105" align="right">
        <template #default="{ row }">¥ {{ $price(row.costPrice || 0) }}</template>
      </el-table-column>
      <el-table-column label="库存金额" width="115" align="right">
        <template #default="{ row }">¥ {{ $money(totalQty(row) * Number(row.costPrice || 0)) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openTx(row)">流水</el-button>
          <el-button
            v-if="hasPerm('inv:status:edit')"
            link type="warning" @click="goStatusTransfer(row)"
          >转移</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="total" :page-sizes="sizes" :page-size="pageSize" :current-page="pageNum"
      @size-change="onSizeChange"
      @current-change="load"
    />

    <!-- 安全库存设置 -->
    <el-dialog v-model="safetyVisible" title="设置安全库存（预警线）" width="480px">
      <el-form :model="safetyForm" label-width="90px">
        <el-form-item label="物料" required>
          <el-select v-model="safetyForm.materialId" filterable style="width: 100%">
            <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="仓库" required>
          <el-select v-model="safetyForm.warehouseId" style="width: 100%">
            <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="安全库存" required>
          <el-input-number v-model="safetyForm.safetyQty" :min="0" :precision="4" :controls="false" style="width: 100%" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="safetyVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveSafety">保存</el-button>
      </template>
    </el-dialog>

    <!-- 库存调整 -->
    <el-dialog v-model="adjustVisible" title="库存调整（其他出入库）" width="480px">
      <el-form :model="adjustForm" label-width="90px">
        <el-form-item label="物料" required>
          <el-select v-model="adjustForm.materialId" filterable style="width: 100%">
            <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="仓库" required>
          <el-select v-model="adjustForm.warehouseId" style="width: 100%">
            <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="方向" required>
          <el-radio-group v-model="adjustForm.direction">
            <el-radio value="IN">入库（盘盈/其他入）</el-radio>
            <el-radio value="OUT">出库（盘亏/其他出）</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="数量" required>
          <el-input-number v-model="adjustForm.quantity" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="单价">
          <el-input-number v-model="adjustForm.price" :min="0" :precision="4" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="adjustForm.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="adjustVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveAdjust">确认调整</el-button>
      </template>
    </el-dialog>

    <!-- 流水抽屉 -->
    <el-drawer v-model="txVisible" :title="`库存流水 - ${txMaterial}`" size="640px">
      <el-table :data="txRecords" v-loading="txLoading" border size="small">
        <el-table-column label="时间" width="160">
          <template #default="{ row }">{{ (row.createdTime || '').replace('T', ' ').slice(0, 19) }}</template>
        </el-table-column>
        <el-table-column label="类型" width="100">
          <template #default="{ row }">{{ TRANS_LABELS[row.transType] || row.transType }}</template>
        </el-table-column>
        <el-table-column label="来源" min-width="140">
          <template #default="{ row }">{{ row.bizNo || row.bizType || '-' }}</template>
        </el-table-column>
        <el-table-column label="库存状态" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.stockStatus && row.stockStatus !== 'UNRESTRICTED'" size="small"
                    :type="row.stockStatus === 'QC' ? 'warning' : 'danger'">
              {{ row.stockStatus === 'QC' ? '质检' : '冻结' }}
            </el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column label="质量" width="110">
          <template #default="{ row }">
            <el-tooltip v-if="row.qualityStatus" :content="row.inspectionNo ? `检验单 ${row.inspectionNo}` : '无检验单'">
              <el-tag size="small" :type="QUALITY_TAGS[row.qualityStatus]?.type || 'info'">
                {{ QUALITY_TAGS[row.qualityStatus]?.label || row.qualityStatus }}
              </el-tag>
            </el-tooltip>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column label="数量" width="110" align="right">
          <template #default="{ row }">
            <span :style="{ color: Number(row.quantity) > 0 ? '#67c23a' : '#f56c6c' }">
              {{ Number(row.quantity) > 0 ? '+' : '' }}{{ $qty(row.quantity) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="结存" width="110" align="right">
          <template #default="{ row }">{{ $money(row.balanceQty) }}</template>
        </el-table-column>
      </el-table>
      <el-pagination
        style="margin-top: 10px; justify-content: flex-end"
        layout="total, prev, pager, next"
        :total="txTotal" :page-size="txPageSize" :current-page="txPageNum"
        @current-change="loadTx"
      />
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/store/user'
import { materialApi, type BaseData } from '@/api/base'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { useListQuery } from '@/composables/useListQuery'
import {
  warehouseApi, listStocks, listWarnings, listTransactions, adjustStock, setSafetyQty,
  type InvStock, type InvTransaction
} from '@/api/inventory'

const TRANS_LABELS: Record<string, string> = {
  PUR_IN: '采购入库', PUR_RET: '采购退货', SALE_OUT: '销售出库', SALE_RET: '销售退货',
  OTHER_IN: '其他入库', OTHER_OUT: '其他出库',
  CHECK_IN: '盘盈', CHECK_OUT: '盘亏', TRANSFER_IN: '调拨入库', TRANSFER_OUT: '调拨出库',
  MES_IN: 'MES 完工入库', MES_OUT: 'MES 领料出库'
}

/** 质量结论：只对 MES 完工入库有意义，其它流水为空 */
const QUALITY_TAGS: Record<string, { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  QUALIFIED: { label: '合格', type: 'success' },
  CONCESSION: { label: '让步接收', type: 'warning' },
  UNQUALIFIED: { label: '不合格', type: 'danger' },
  UNINSPECTED: { label: '未检验', type: 'info' }
}

const router = useRouter()
const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const materials = ref<BaseData[]>([])
const warehouses = ref<BaseData[]>([])
const materialMap = computed(() =>
  Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))
const warehouseMap = computed(() =>
  Object.fromEntries(warehouses.value.map(w => [w.id!, w.name as string])))

const stocks = ref<InvStock[]>([])
const total = ref(0)
const loading = ref(false)
const exporting = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  // 物料/仓库 ID 是雪花 ID，超过 JS 安全整数，必须按字符串收发
  filters: { materialId: 'string', warehouseId: 'string', warn: 'boolean', stockStatus: 'string', batchNo: 'string' }
})

/** 筛选控件继续用原有变量名，内部读写 URL 同步的 filters，模板与逻辑都不必改 */
const materialId = computed<any>({
  get: () => filters.materialId,
  set: value => { filters.materialId = value }
})
const warehouseId = computed<any>({
  get: () => filters.warehouseId,
  set: value => { filters.warehouseId = value }
})
const stockStatusFilter = computed<any>({
  get: () => filters.stockStatus,
  set: value => { filters.stockStatus = value }
})
const batchNoFilter = computed<any>({
  get: () => filters.batchNo,
  set: value => { filters.batchNo = value || undefined }
})
const warningOnly = computed<boolean>({
  get: () => filters.warn === true,
  set: value => { filters.warn = value }
})

const safetyVisible = ref(false)
const safetyForm = ref<{ materialId?: number; warehouseId?: number; safetyQty?: number }>({})

const adjustVisible = ref(false)
const saving = ref(false)
const adjustForm = ref<{ materialId?: number; warehouseId?: number; direction: 'IN' | 'OUT'; quantity?: number; price?: number; remark?: string }>({ direction: 'IN' })

const txVisible = ref(false)
const txLoading = ref(false)
const txRecords = ref<InvTransaction[]>([])
const txTotal = ref(0)
const txPageNum = ref(1)
const txPageSize = 50
const txMaterialId = ref<number | undefined>()
const txMaterial = ref('')

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const params = {
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      materialId: materialId.value,
      warehouseId: warehouseId.value,
      stockStatus: stockStatusFilter.value || undefined,
      batchNo: batchNoFilter.value || undefined
    }
    // 预警只看「可用（非限制）」口径，故不叠加库存状态筛选
    const data = (warningOnly.value
      ? await listWarnings({ pageNum: params.pageNum, pageSize: params.pageSize, warehouseId: params.warehouseId })
      : await listStocks(params)) as any
    stocks.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

/** 导出当前筛选条件下的全量库存（含预警模式），成本单价 4 位、库存金额 2 位 */
async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows, truncated } = await collectAll<InvStock>((pageNum, pageSize) => {
      const params = {
        pageNum, pageSize, materialId: materialId.value, warehouseId: warehouseId.value,
        stockStatus: stockStatusFilter.value || undefined, batchNo: batchNoFilter.value || undefined
      }
      return (warningOnly.value
        ? listWarnings({ pageNum, pageSize, warehouseId: params.warehouseId })
        : listStocks(params)) as any
    })
    const columns: CsvColumn<InvStock>[] = [
      { title: '物料', value: row => materialMap.value[row.materialId!] || row.materialId },
      { title: '仓库', value: row => warehouseMap.value[row.warehouseId!] || row.warehouseId },
      { title: '批次', value: row => row.batchNo || '' },
      { title: '可用（非限制）', value: row => row.quantity ?? 0, digits: 2 },
      { title: '质检库存', value: row => row.qcQty ?? 0, digits: 2 },
      { title: '冻结库存', value: row => row.blockedQty ?? 0, digits: 2 },
      { title: '锁定数量', value: row => row.lockedQty ?? 0, digits: 2 },
      { title: '安全库存', value: row => row.safetyQty ?? 0, digits: 2 },
      { title: '成本单价', value: row => row.costPrice ?? 0, digits: 4 },
      { title: '库存金额', value: row => totalQty(row) * Number(row.costPrice ?? 0), digits: 2 }
    ]
    downloadCsv(stampedName('库存台账'), toCsv(columns, rows))
    ElMessage.success(truncated ? `已导出 ${rows.length} 行（超出单次上限，余下未导出）` : `已导出 ${rows.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
  }
}

/** 三状态总量：质检与冻结也是本企业的存货，金额要一起算 */
function totalQty(row: InvStock) {
  return Number(row.quantity || 0) + Number(row.qcQty || 0) + Number(row.blockedQty || 0)
}

/** 带物料/仓库跳到状态转移单，新单自动预填一行 */
function goBatch(batchNo?: string) {
  if (!batchNo || batchNo === 'DEFAULT') return
  router.push({ path: '/base/batches', query: { keyword: batchNo } })
}

function goStatusTransfer(row: InvStock) {
  router.push({
    path: '/inventory/status-transfers',
    query: { materialId: String(row.materialId), warehouseId: String(row.warehouseId) }
  })
}

function isWarning(row: InvStock) {
  return Number(row.safetyQty || 0) > 0 && Number(row.quantity || 0) < Number(row.safetyQty!)
}

function toggleWarning() {
  warningOnly.value = !warningOnly.value
  load(1)
}

function openSafety() {
  safetyForm.value = { materialId: undefined, warehouseId: warehouseId.value, safetyQty: 0 }
  safetyVisible.value = true
}

async function saveSafety() {
  if (saving.value) return
  const f = safetyForm.value
  if (!f.materialId || !f.warehouseId || f.safetyQty === undefined) {
    ElMessage.warning('物料、仓库和安全库存不能为空')
    return
  }
  saving.value = true
  try {
    await setSafetyQty({ materialId: f.materialId, warehouseId: f.warehouseId, safetyQty: f.safetyQty })
    ElMessage.success('安全库存已保存')
    safetyVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function loadOptions() {
  const [mRes, wRes] = await Promise.all([
    materialApi.list({ pageNum: 1, pageSize: 200 }),
    warehouseApi.list({ pageNum: 1, pageSize: 100 })
  ]) as any[]
  materials.value = mRes.records
  warehouses.value = wRes.records
}

function openAdjust() {
  adjustForm.value = { direction: 'IN' }
  adjustVisible.value = true
}

async function saveAdjust() {
  if (saving.value) return
  const f = adjustForm.value
  if (!f.materialId || !f.warehouseId || !f.quantity) {
    ElMessage.warning('物料、仓库和数量不能为空')
    return
  }
  saving.value = true
  try {
    await adjustStock({
      materialId: f.materialId, warehouseId: f.warehouseId,
      direction: f.direction, quantity: f.quantity,
      price: f.price || 0, remark: f.remark
    })
    ElMessage.success('调整成功')
    adjustVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function openTx(row: InvStock) {
  txMaterialId.value = row.materialId
  txMaterial.value = materialMap.value[row.materialId!] || String(row.materialId)
  txVisible.value = true
  await loadTx(1)
}

async function loadTx(page = 1) {
  txPageNum.value = page
  txLoading.value = true
  try {
    const data = await listTransactions({
      pageNum: txPageNum.value, pageSize: txPageSize, materialId: txMaterialId.value
    }) as any
    txRecords.value = data.records
    txTotal.value = Number(data.total)
  } finally {
    txLoading.value = false
  }
}

onMounted(async () => {
  await Promise.all([load(pageNum.value), loadOptions()])
  // 浏览器前进/后退时按 URL 还原
  watchUrl(() => load(pageNum.value))
})

function onSizeChange(size: number) {
  changeSize(size)
  load(1)
}
</script>

<style scoped>
</style>
