<template>
  <el-card>
    <el-tabs v-model="tab">
      <!-- ---------------------------------------------------------------- 档案 -->
      <el-tab-pane label="序列号档案" name="archive">
        <div class="toolbar">
          <el-input
            v-model="keywordFilter"
            placeholder="序列号"
            clearable
            style="width: 200px; margin-right: 12px"
            @keyup.enter="load(1)"
            @clear="load(1)"
          />
          <el-select v-model="materialId" placeholder="全部物料" clearable filterable style="width: 220px; margin-right: 12px" @change="load(1)">
            <el-option v-for="m in serialMaterials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
          </el-select>
          <el-checkbox v-model="onlyInStock" style="margin-right: 12px" @change="load(1)">仅看在库</el-checkbox>
          <el-button @click="load(1)">查询</el-button>
          <el-button v-if="hasPerm('base:serial:edit')" type="primary" style="margin-left: auto" @click="openCreate">登记序列号</el-button>
        </div>

        <el-table :data="rows" v-loading="loading" border>
          <el-table-column prop="serialNo" label="序列号" width="170" fixed />
          <el-table-column label="物料" min-width="170">
            <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
          </el-table-column>
          <el-table-column label="档案状态" width="110">
            <template #default="{ row }">
              <el-tooltip v-if="row.status === 'SCRAPPED'" :content="scrapTip(row)" placement="top">
                <el-tag size="small" type="info" effect="dark">已报废</el-tag>
              </el-tooltip>
              <el-tooltip v-else-if="row.status === 'FROZEN'" :content="freezeTip(row)" placement="top">
                <el-tag size="small" type="danger" effect="dark">冻结</el-tag>
              </el-tooltip>
              <el-tag v-else size="small" type="success">可用</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="在库" width="90" align="right">
            <template #default="{ row }">
              <span v-if="Number(row.onHandQty) > 0">{{ $qty(row.onHandQty) }}</span>
              <span v-else class="muted">不在库</span>
            </template>
          </el-table-column>
          <el-table-column label="所在仓库" width="130">
            <template #default="{ row }">
              <span v-if="Number(row.onHandQty) > 0">{{ warehouseMap[row.warehouseId!] || '—' }}</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="建档来源" min-width="150">
            <template #default="{ row }">
              {{ SOURCE[row.sourceType || 'MANUAL'] || row.sourceType || '—' }}
              <span v-if="row.sourceDocNo" class="muted"> · {{ row.sourceDocNo }}</span>
            </template>
          </el-table-column>
          <el-table-column label="检验结论" width="104">
            <template #default="{ row }">
              <el-tooltip
                v-if="row.inspectionStatus && row.inspectionStatus !== 'NONE'"
                :content="inspectionTip(row)"
                placement="top"
              >
                <el-tag size="small" :type="INSPECTION[row.inspectionStatus]?.type || 'info'">
                  {{ INSPECTION[row.inspectionStatus]?.label || row.inspectionStatus }}
                </el-tag>
              </el-tooltip>
              <span v-else class="muted">未检</span>
            </template>
          </el-table-column>
          <el-table-column label="生产 / 保修" min-width="168">
            <template #default="{ row }">
              {{ row.productionDate || '—' }} <span class="muted">/</span> {{ row.warrantyEnd || '—' }}
            </template>
          </el-table-column>
          <el-table-column label="操作" width="280" fixed="right" class-name="op-col">
            <template #default="{ row }">
              <el-button link type="primary" @click="openTrace(row)">追溯</el-button>
              <el-button v-if="hasPerm('base:serial:edit')" link type="primary" @click="openEdit(row)">编辑</el-button>
              <el-button
                v-if="hasPerm('base:serial:edit') && row.status !== 'SCRAPPED'"
                link type="primary" @click="openInspection(row)"
              >判定</el-button>
              <el-button v-if="hasPerm('base:serial:edit') && row.status !== 'SCRAPPED'" link type="warning" @click="toggleStatus(row)">
                {{ row.status === 'FROZEN' ? '解冻' : '冻结' }}
              </el-button>
              <el-button v-if="hasPerm('base:serial:delete')" link type="danger" @click="handleDelete(row)">删除</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <span>暂无序列号档案。物料追踪方式设为「按序列号」后，入库逐件给号会自动建档</span>
          </template>
        </el-table>

        <el-pagination
          class="pager"
          layout="total, sizes, prev, pager, next"
          :total="total" :page-sizes="[20, 50, 100]" :page-size="pageSize" :current-page="pageNum"
          @size-change="onSizeChange"
          @current-change="load"
        />
      </el-tab-pane>

      <!-- ---------------------------------------------------------------- 反查 -->
      <el-tab-pane label="按客户反查" name="byCustomer">
        <div class="toolbar">
          <el-select v-model="customerId" placeholder="选择客户" filterable style="width: 240px; margin-right: 12px" @change="searchByCustomer">
            <el-option v-for="c in customers" :key="c.id" :label="`${c.code} - ${c.name}`" :value="c.id!" />
          </el-select>
          <el-input
            v-model="customerKeyword"
            placeholder="序列号 / 物料编码或名称"
            clearable
            style="width: 240px; margin-right: 12px"
            @keyup.enter="searchByCustomer"
          />
          <el-button @click="searchByCustomer">查询</el-button>
          <span class="hint" style="margin-left: 12px">回答「这台设备卖给了谁」的反向问题：客户 → 买过的序列号</span>
        </div>
        <el-table :data="customerRows" v-loading="customerLoading" border>
          <el-table-column prop="serialNo" label="序列号" width="170" />
          <el-table-column label="物料" min-width="180">
            <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
          </el-table-column>
          <el-table-column prop="docNo" label="出库单号" width="160" />
          <el-table-column label="出库时间" width="165">
            <template #default="{ row }">{{ (row.transTime || '').replace('T', ' ').slice(0, 19) }}</template>
          </el-table-column>
          <el-table-column label="数量" width="90" align="right">
            <template #default="{ row }">{{ $qty(row.quantity) }}</template>
          </el-table-column>
          <el-table-column prop="customerName" label="客户" min-width="160" />
          <template #empty>
            <span>{{ customerId ? '该客户没有买到过序列号管理的物料' : '先选一个客户' }}</span>
          </template>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <!-- 登记 / 编辑 -->
    <el-dialog v-model="formVisible" :title="form.id ? '编辑序列号档案' : '登记序列号'" width="520px">
      <el-form :model="form" label-width="100px">
        <el-form-item label="物料" required>
          <el-select v-model="form.materialId" filterable :disabled="!!form.id" style="width: 100%">
            <el-option v-for="m in serialMaterials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
          </el-select>
        </el-form-item>
        <el-form-item label="序列号" required>
          <el-input v-model="form.serialNo" :disabled="!!form.id" placeholder="如 SN-2026-0001（入库时也可自动建档）" />
        </el-form-item>
        <el-form-item label="生产日期">
          <el-date-picker v-model="form.productionDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="保修到期">
          <el-date-picker v-model="form.warrantyEnd" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 检验结论判定（M69） -->
    <el-dialog v-model="inspectionVisible" :title="`检验结论 - ${inspectionTarget?.serialNo || ''}`" width="480px">
      <el-alert
        v-if="inspectionForm.status === 'FAILED'"
        type="error"
        :closable="false"
        show-icon
        title="判不合格会自动冻结该件，销售出库/委外发料/采购退货/调拨/盘亏全部会被拦住"
        style="margin-bottom: 12px"
      />
      <el-alert
        v-else-if="inspectionForm.status === 'PASSED' && inspectionTarget?.status === 'FROZEN'"
        type="warning"
        :closable="false"
        show-icon
        title="判合格不会自动解冻；如需放行，请在列表里单独解冻并填写原因"
        style="margin-bottom: 12px"
      />
      <el-form :model="inspectionForm" label-width="90px">
        <el-form-item label="检验结论" required>
          <el-radio-group v-model="inspectionForm.status">
            <el-radio-button value="PASSED">合格</el-radio-button>
            <el-radio-button value="FAILED">不合格</el-radio-button>
            <el-radio-button value="PENDING">待检</el-radio-button>
            <el-radio-button value="NONE">撤销</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item :label="inspectionForm.status === 'FAILED' ? '不合格原因' : '说明'"
                      :required="inspectionForm.status === 'FAILED'">
          <el-input
            v-model="inspectionForm.note"
            type="textarea"
            :rows="3"
            :placeholder="inspectionForm.status === 'FAILED'
              ? '写清来源与缺陷，如：来料检验 IQC-20261224-003 外观划伤，整批退回'
              : '可选，如检验单号或复检结论'"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="inspectionVisible = false">取消</el-button>
        <el-button type="primary" :loading="inspectionSaving" @click="submitInspection">确定</el-button>
      </template>
    </el-dialog>

    <!-- 追溯 -->
    <el-drawer v-model="traceVisible" :title="`序列号追溯 - ${trace?.serialNo || ''}`" size="820px">
      <div v-loading="traceLoading">
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="物料">{{ trace?.materialCode }} - {{ trace?.materialName }}</el-descriptions-item>
          <el-descriptions-item label="当前状态">
            <el-tag size="small" :type="statusTagType(trace?.status)">{{ trace?.statusName || '—' }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="当前在库">
            <template v-if="(trace?.onHand || []).length">
              <span v-for="(h, i) in trace?.onHand" :key="i">
                {{ h.warehouseName }} {{ $qty(h.quantity) }}<span v-if="i < (trace!.onHand!.length - 1)">、</span>
              </span>
            </template>
            <span v-else class="muted">不在库</span>
          </el-descriptions-item>
          <el-descriptions-item label="建档来源">
            {{ SOURCE[trace?.sourceType || 'MANUAL'] || '—' }}{{ trace?.sourceDocNo ? ' · ' + trace.sourceDocNo : '' }}
          </el-descriptions-item>
          <el-descriptions-item label="首次入库">
            {{ (trace?.firstInAt || '').replace('T', ' ').slice(0, 19) || '—' }}
          </el-descriptions-item>
          <el-descriptions-item label="关联工单">{{ trace?.workOrderNo || '—' }}</el-descriptions-item>
        </el-descriptions>

        <h4 class="section">履历时间线（{{ trace?.events?.length || 0 }} 条）</h4>
        <el-table :data="trace?.events || []" border size="small">
          <el-table-column label="时间" width="150">
            <template #default="{ row }">{{ (row.transTime || '').replace('T', ' ').slice(0, 19) }}</template>
          </el-table-column>
          <el-table-column prop="transTypeName" label="类型" width="100" />
          <el-table-column label="单据号" min-width="140">
            <template #default="{ row }">{{ row.bizNo || '—' }}</template>
          </el-table-column>
          <el-table-column label="数量" width="80" align="right">
            <template #default="{ row }">{{ $qty(row.quantity) }}</template>
          </el-table-column>
          <el-table-column label="单价" width="95" align="right">
            <template #default="{ row }">¥ {{ $price(row.unitCost) }}</template>
          </el-table-column>
          <el-table-column prop="warehouseName" label="仓库" width="110" />
          <el-table-column label="往来单位" min-width="140">
            <template #default="{ row }">{{ row.partnerName || '—' }}</template>
          </el-table-column>
        </el-table>

        <template v-if="(trace?.workOrderComponents || []).length">
          <h4 class="section">同工单用料（{{ trace?.workOrderComponents?.length }} 行）</h4>
          <el-table :data="trace?.workOrderComponents || []" border size="small">
            <el-table-column label="物料" min-width="180">
              <template #default="{ row }">{{ row.materialCode }} - {{ row.materialName }}</template>
            </el-table-column>
            <el-table-column prop="batchNo" label="批次 / 序列号" min-width="180" />
            <el-table-column label="数量" width="95" align="right">
              <template #default="{ row }">{{ $qty(row.quantity) }}</template>
            </el-table-column>
          </el-table>
        </template>
        <p class="hint">
          口径：全部取自库存流水（同一工单的领料与完工共用 biz_id）。一期只给「同工单范围内」的用料关联，
          不做「一台成品精确吃掉哪几个原材料序列号」的件级配比——那需要 MES 报工级绑定。
        </p>
      </div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { customerApi, materialApi, type BaseData } from '@/api/base'
import { warehouseApi } from '@/api/inventory'
import {
  changeSerialStatus,
  createSerial,
  deleteSerial,
  getSerialTrace,
  judgeInspection,
  listSerials,
  serialsByCustomer,
  updateSerial,
  type SerialRow,
  type SerialSearchRow,
  type SerialTrace
} from '@/api/serial'

/** 检验结论（M69）：label + tag 类型；FAILED 会自动冻结，页面靠这列让人一眼看出为什么出不去 */
const INSPECTION: Record<string, { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  NONE: { label: '未检', type: 'info' },
  PENDING: { label: '待检', type: 'warning' },
  PASSED: { label: '合格', type: 'success' },
  FAILED: { label: '不合格', type: 'danger' }
}

const SOURCE: Record<string, string> = {
  PURCHASE: '采购入库',
  PRODUCTION: '生产/委外完工',
  ADJUST: '盘点/期初',
  MANUAL: '手工登记'
}

const userStore = useUserStore()
function hasPerm(code: string) {
  return userStore.permissionCodes.includes(code)
}

const tab = ref<'archive' | 'byCustomer'>('archive')

// ---------------- 档案列表
const rows = ref<SerialRow[]>([])
const loading = ref(false)
const total = ref(0)
const pageNum = ref(1)
const pageSize = ref(20)
const keywordFilter = ref('')
const materialId = ref<number | undefined>()
const onlyInStock = ref(false)

const materials = ref<BaseData[]>([])
const customers = ref<BaseData[]>([])
const warehouseMap = ref<Record<number, string>>({})

/** 只把「按序列号管理」的物料放进下拉：其它物料不该出现在这个页面里 */
const serialMaterials = computed(() => materials.value.filter((m: any) => m.tracking === 'SERIAL'))

async function load(page = pageNum.value) {
  loading.value = true
  pageNum.value = page
  try {
    const res = await listSerials({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: keywordFilter.value || undefined,
      materialId: materialId.value,
      inStock: onlyInStock.value || undefined
    }) as any
    rows.value = res.records || []
    total.value = res.total || 0
  } finally {
    loading.value = false
  }
}

function onSizeChange(size: number) {
  pageSize.value = size
  load(1)
}

// ---------------- 登记 / 编辑
const formVisible = ref(false)
const saving = ref(false)
const form = ref<Partial<SerialRow>>({})

function openCreate() {
  form.value = { materialId: undefined, serialNo: '', productionDate: undefined, warrantyEnd: undefined, remark: '' }
  formVisible.value = true
}

function openEdit(row: SerialRow) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (!form.value.materialId) return ElMessage.warning('请选择物料')
  if (!form.value.serialNo || !form.value.serialNo.trim()) return ElMessage.warning('请填序列号')
  saving.value = true
  try {
    if (form.value.id) {
      await updateSerial(form.value.id, {
        productionDate: form.value.productionDate,
        warrantyEnd: form.value.warrantyEnd,
        remark: form.value.remark
      })
    } else {
      await createSerial({
        materialId: form.value.materialId,
        serialNo: form.value.serialNo.trim(),
        productionDate: form.value.productionDate,
        warrantyEnd: form.value.warrantyEnd,
        remark: form.value.remark,
        sourceType: 'MANUAL'
      })
    }
    ElMessage.success('已保存')
    formVisible.value = false
    load()
  } finally {
    saving.value = false
  }
}

/** 检验结论判定弹窗（M69） */
const inspectionVisible = ref(false)
const inspectionSaving = ref(false)
const inspectionTarget = ref<SerialRow | null>(null)
const inspectionForm = ref<{ status: 'NONE' | 'PENDING' | 'PASSED' | 'FAILED'; note: string }>({
  status: 'PASSED',
  note: ''
})

function openInspection(row: SerialRow) {
  inspectionTarget.value = row
  const current = (row.inspectionStatus || 'NONE') as 'NONE' | 'PENDING' | 'PASSED' | 'FAILED'
  inspectionForm.value = { status: current === 'NONE' ? 'PASSED' : current, note: row.inspectionNote || '' }
  inspectionVisible.value = true
}

async function submitInspection() {
  const form = inspectionForm.value
  if (form.status === 'FAILED' && !form.note.trim()) {
    return ElMessage.warning('判不合格必须写清原因（会作为冻结原因带给出库报错）')
  }
  inspectionSaving.value = true
  try {
    await judgeInspection(inspectionTarget.value!.id!, form.status, form.note.trim() || undefined)
    ElMessage.success(form.status === 'FAILED' ? '已判不合格，该件已冻结' : '检验结论已保存')
    inspectionVisible.value = false
    load()
  } finally {
    inspectionSaving.value = false
  }
}

/** 检验列悬浮说明：结论说明 + 判定时间 */
function inspectionTip(row: SerialRow) {
  const note = row.inspectionNote ? `说明：${row.inspectionNote}` : '说明：未填'
  const when = row.inspectionAt ? ` · 判定于 ${String(row.inspectionAt).slice(0, 10)}` : ''
  return note + when
}

async function toggleStatus(row: SerialRow) {
  if (row.status === 'FROZEN') {
    if (row.inspectionStatus === 'FAILED') {
      // 放行一件判了不合格的货，是全链路风险最高的动作（M69 D8）：原因必填，别等后端 10001
      const { value } = await ElMessageBox.prompt(
        `${row.serialNo} 的检验结论是「不合格」。放行必须写清依据（谁批准、凭什么）：`, '解冻确认（不合格件）',
        {
          type: 'warning',
          inputPlaceholder: '例如：让步接收，技术部特批 2026-12-24',
          inputValidator: (v: string) => (v && v.trim() ? true : '放行不合格品必须填写原因')
        }
      )
      await changeSerialStatus(row.id!, 'ACTIVE', value.trim())
      ElMessage.success('已解冻')
      load()
      return
    }
    await ElMessageBox.confirm(
      `解冻后 ${row.serialNo} 可以正常出库，确定放行？`, '解冻确认', { type: 'warning' }
    )
    await changeSerialStatus(row.id!, 'ACTIVE')
    ElMessage.success('已解冻')
    load()
    return
  }
  // 冻结必须写原因：出库被拦时要把原因原样告诉仓库，否则只能去翻聊天记录
  const { value } = await ElMessageBox.prompt(
    `冻结 ${row.serialNo} 后，它在销售出库、委外发料、采购退货、调拨、盘亏都出不去。请填冻结原因：`,
    '冻结序列号',
    {
      inputPlaceholder: '例如：客户投诉异响，待质量判定',
      inputValidator: (v: string) => (v && v.trim() ? (v.trim().length <= 200 || '原因不能超过 200 字') : '请填写冻结原因')
    }
  )
  await changeSerialStatus(row.id!, 'FROZEN', value.trim())
  ElMessage.success('已冻结')
  load()
}

async function handleDelete(row: SerialRow) {
  await ElMessageBox.confirm(
    `删除序列号 ${row.serialNo} 的档案？有在库量时会被拒绝。`, '删除确认', { type: 'warning' }
  )
  await deleteSerial(row.id!)
  ElMessage.success('已删除')
  load()
}

// ---------------- 追溯
const traceVisible = ref(false)
const traceLoading = ref(false)
const trace = ref<SerialTrace | null>(null)

async function openTrace(row: SerialRow) {
  traceVisible.value = true
  traceLoading.value = true
  trace.value = null
  try {
    trace.value = await getSerialTrace(row.serialNo!) as any
  } finally {
    traceLoading.value = false
  }
}

/** 冻结 tag 的悬浮说明：原因 + 冻结日期，出库被拦时仓库能第一时间看到 */
function freezeTip(row: SerialRow) {
  const reason = row.statusReason ? `原因：${row.statusReason}` : '原因：未填'
  const when = row.statusChangedAt ? ` · 冻结于 ${String(row.statusChangedAt).slice(0, 10)}` : ''
  return reason + when
}

/** 已报废 tag 的悬浮说明：报废原因里带处置单号，直接看得到是哪张单报的 */
function scrapTip(row: SerialRow) {
  const reason = row.statusReason ? row.statusReason : '报废原因未填'
  const when = row.statusChangedAt ? ` · 报废于 ${String(row.statusChangedAt).slice(0, 10)}` : ''
  return reason + when
}

function statusTagType(status?: string) {
  if (status === 'IN_STOCK') return 'success'
  if (status === 'SOLD' || status === 'CONSUMED') return 'warning'
  if (status === 'SCRAPPED') return 'danger'
  return 'info'
}

// ---------------- 按客户反查
const customerId = ref<number | undefined>()
const customerKeyword = ref('')
const customerRows = ref<SerialSearchRow[]>([])
const customerLoading = ref(false)

async function searchByCustomer() {
  if (!customerId.value) {
    customerRows.value = []
    return
  }
  customerLoading.value = true
  try {
    customerRows.value = await serialsByCustomer({
      customerId: customerId.value,
      keyword: customerKeyword.value || undefined,
      limit: 200
    }) as any
  } finally {
    customerLoading.value = false
  }
}

onMounted(async () => {
  const [m, c, w] = await Promise.all([
    materialApi.list({ pageNum: 1, pageSize: 500 }) as any,
    customerApi.list({ pageNum: 1, pageSize: 200 }) as any,
    warehouseApi.list({ pageNum: 1, pageSize: 200 }) as any
  ])
  materials.value = m.records || []
  customers.value = c.records || []
  const map: Record<number, string> = {}
  for (const row of w.records || []) map[row.id] = row.name
  warehouseMap.value = map
  load(1)
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.section {
  margin: 18px 0 8px;
  font-size: 14px;
  color: var(--el-text-color-primary);
}
.hint {
  margin-top: 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}
.muted {
  color: var(--el-text-color-placeholder);
}
</style>
