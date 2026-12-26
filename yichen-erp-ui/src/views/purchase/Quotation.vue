<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="filters.keyword"
        placeholder="搜索单据号 / 来源请购..."
        clearable
        style="width: 220px; margin-right: 12px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, key) in STATUS_LABELS" :key="key" :label="label" :value="key" />
      </el-select>
      <el-checkbox v-model="filters.onlyOpen" style="margin-right: 12px" @change="load(1)">只看未结</el-checkbox>
      <el-checkbox v-model="filters.onlyExpired" style="margin-right: 12px" @change="load(1)">只看已过期</el-checkbox>
      <el-button @click="load(1)">搜索</el-button>
      <el-button style="margin-left: auto" @click="openCompare">比价</el-button>
      <el-button :loading="exporting" @click="exportCsv">导出 CSV</el-button>
      <el-button v-if="hasPerm('purchase:quotation:edit')" type="primary" @click="openCreate">
        新建报价单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="单据号" min-width="150" />
      <el-table-column label="供应商" min-width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.supplierName || row.supplierId }}</template>
      </el-table-column>
      <el-table-column prop="quotationDate" label="报价日期" width="112" />
      <el-table-column label="有效期至" width="150">
        <template #default="{ row }">
          <template v-if="row.validUntil">
            <span :class="{ 'is-expired': row.expired }">{{ row.validUntil }}</span>
            <el-tag v-if="row.expired" type="danger" size="small" effect="plain" style="margin-left: 4px">
              过期{{ row.expiredDays }}天
            </el-tag>
          </template>
          <span v-else class="muted">长期有效</span>
        </template>
      </el-table-column>
      <el-table-column label="总金额" width="128" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalAmount || 0) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="104">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAGS[row.status] || 'info'">{{ STATUS_LABELS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="转成订单" width="150">
        <template #default="{ row }">
          <span v-if="row.convertedOrderNo">{{ row.convertedOrderNo }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="336" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:edit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:submit') && (row.status === 'DRAFT' || row.status === 'REJECTED')"
            link type="warning" :loading="isBusy('pq-action:' + row.id)" @click="doAction(submitQuotation, row, '已提交')"
          >提交</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:submit') && row.status === 'REJECTED'"
            link type="info" :loading="isBusy('pq-action:' + row.id)" @click="doAction(reopenQuotation, row, '已回退草稿')"
          >回草稿</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:audit') && row.status === 'SUBMITTED'"
            link type="success" :loading="isBusy('pq-action:' + row.id)" @click="doAction(approveQuotation, row, '已批准')"
          >批准</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('pq-action:' + row.id)" @click="handleReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:convert') && row.status === 'APPROVED' && !row.expired"
            link type="primary" :loading="isBusy('pq-convert:' + row.id)" @click="handleConvert(row)"
          >转订单</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:close') && canClose(row)"
            link type="info" :loading="isBusy('pq-action:' + row.id)" @click="doAction(closeQuotation, row, '已关闭')"
          >关闭</el-button>
          <el-button
            v-if="hasPerm('purchase:quotation:delete') && row.status === 'DRAFT'"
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
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="total"
      :page-sizes="sizes"
      :page-size="pageSize"
      :current-page="pageNum"
      @size-change="onSizeChange"
      @current-change="load"
    />

    <!-- 新建 / 编辑 -->
    <el-dialog v-model="formVisible" width="1040px" top="6vh" :close-on-click-modal="false">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">{{ form.id ? '编辑报价单' : '新建报价单' }}</span>
          <span v-if="form.docNo" class="no">{{ form.docNo }}</span>
        </div>
      </template>

      <div class="doc-section">
        <div class="doc-section__title">基本信息</div>
        <el-form :model="form" label-width="86px">
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="供应商" required>
                <el-select v-model="form.supplierId" placeholder="选择供应商" filterable style="width: 100%">
                  <el-option v-for="s in suppliers" :key="s.id" :label="`${s.code} - ${s.name}`" :value="s.id!" />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="报价日期" required>
                <el-date-picker v-model="form.quotationDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="有效期至">
                <el-date-picker v-model="form.validUntil" type="date" value-format="YYYY-MM-DD"
                                placeholder="留空 = 长期有效" clearable style="width: 100%" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="账期(天)">
                <el-input-number v-model="form.paymentDays" :min="0" :max="365" :precision="0" :controls="false"
                                 placeholder="留空用供应商账期，0=现结" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="18">
            <el-col :span="12">
              <el-form-item label="来源请购">
                <el-input v-model="form.sourceRequisitionNo" placeholder="关联请购单号（选填，仅追溯）" clearable />
              </el-form-item>
            </el-col>
          </el-row>
          <div class="hint" style="margin: -4px 0 4px 86px">
            有效期过后<b>不允许提交、不允许转单</b>；过期判定按日期动态比较，不需要手工关闭。
          </div>
        </el-form>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">
          报价明细 <span class="count">{{ form.items?.length || 0 }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="form.items" border size="small">
            <el-table-column type="index" label="#" width="46" align="center" />
            <el-table-column label="物料" min-width="192">
              <template #default="{ row }">
                <el-select v-model="row.materialId" placeholder="选择物料" filterable @change="row.price = defaultPrice(row.materialId)">
                  <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="数量" width="100">
              <template #default="{ row }">
                <el-input-number v-model="row.quantity" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="原价" width="120">
              <template #default="{ row }">
                <el-input-number v-model="row.price" :min="0" :precision="4" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="折扣%" width="102">
              <template #default="{ row }">
                <el-input-number v-model="row.discountRate" :min="0" :max="100" :precision="2" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="折后单价" width="106" align="right">
              <template #default="{ row }">
                <span class="muted">{{ rowUnitPrice(row).toFixed(4) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="交期" width="150">
              <template #default="{ row }">
                <el-date-picker v-model="row.deliveryDate" type="date" value-format="YYYY-MM-DD"
                                placeholder="按提前期推算" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="金额" width="112" align="right" class-name="amount">
              <template #default="{ row }">¥ {{ $money(rowAmount(row)) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="58" align="center">
              <template #default="{ $index }">
                <el-button link type="danger" @click="form.items!.splice($index, 1)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
          <button type="button" class="doc-add" @click="addItem">
            <el-icon><Plus /></el-icon>
            添加明细行
          </button>
        </div>
        <div class="hint" style="margin-top: 6px">
          同一物料可以分多行录<b>不同交期</b>（分批到货）；同一物料同一交期（含都留空）算重复，会被拒。
        </div>
        <div class="doc-total">
          <span class="doc-total__label">合计金额</span>
          <span class="doc-total__value"><span class="cur">¥</span>{{ $money(formTotal) }}</span>
        </div>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">备注</div>
        <el-input v-model="form.remark" type="textarea" :rows="2" placeholder="报价条件、运输方式、付款方式等（选填）" />
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" size="780px">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">采购报价单</span>
          <span class="no">{{ detail?.quotation?.docNo }}</span>
          <el-tag :type="STATUS_TAGS[detail?.quotation?.status || ''] || 'info'" size="small">
            {{ STATUS_LABELS[detail?.quotation?.status || ''] || detail?.quotation?.status }}
          </el-tag>
          <el-tag v-if="detail?.quotation?.expired" type="danger" size="small" effect="plain">
            已过期 {{ detail?.quotation?.expiredDays }} 天
          </el-tag>
        </div>
      </template>

      <el-descriptions :column="2" border>
        <el-descriptions-item label="供应商">{{ detail?.quotation?.supplierName || detail?.quotation?.supplierId }}</el-descriptions-item>
        <el-descriptions-item label="报价日期">{{ detail?.quotation?.quotationDate }}</el-descriptions-item>
        <el-descriptions-item label="有效期至">{{ detail?.quotation?.validUntil || '长期有效' }}</el-descriptions-item>
        <el-descriptions-item label="账期">{{ detail?.quotation?.paymentDays ?? '供应商账期' }} 天</el-descriptions-item>
        <el-descriptions-item label="总金额">¥ {{ $money(detail?.quotation?.totalAmount || 0) }}</el-descriptions-item>
        <el-descriptions-item label="来源请购">{{ detail?.quotation?.sourceRequisitionNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="审核时间" :span="2">{{ detail?.quotation?.auditTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="转成订单" :span="2">
          <span v-if="detail?.quotation?.convertedOrderNo">
            {{ detail?.quotation?.convertedOrderNo }}
            <span class="muted">（{{ detail?.quotation?.convertedTime }}）</span>
          </span>
          <span v-else class="muted">尚未转单</span>
        </el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.quotation?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section" style="margin-top: 20px">
        <div class="doc-section__title">
          报价明细 <span class="count">{{ detail?.items?.length || 0 }} 条</span>
        </div>
        <div class="doc-items">
          <el-table :data="detail?.items" border size="small">
            <el-table-column type="index" label="#" width="44" align="center" />
            <el-table-column label="物料" min-width="150" show-overflow-tooltip>
              <template #default="{ row }">{{ materialNameMap[row.materialId] || row.materialId }}</template>
            </el-table-column>
            <el-table-column label="数量" width="74" align="right">
              <template #default="{ row }">{{ $qty(row.quantity) }}</template>
            </el-table-column>
            <el-table-column label="原价" width="88" align="right">
              <template #default="{ row }">{{ Number(row.price || 0).toFixed(4) }}</template>
            </el-table-column>
            <el-table-column label="折扣" width="76" align="right">
              <template #default="{ row }">{{ Number(row.discountRate || 0).toFixed(2) }}%</template>
            </el-table-column>
            <el-table-column label="折后价" width="96" align="right">
              <template #default="{ row }">{{ Number(row.unitPrice || 0).toFixed(4) }}</template>
            </el-table-column>
            <el-table-column label="交期" width="112" align="center">
              <template #default="{ row }">{{ row.deliveryDate || '按提前期' }}</template>
            </el-table-column>
            <el-table-column label="金额" width="96" align="right" class-name="amount">
              <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
            </el-table-column>
          </el-table>
        </div>
        <div class="doc-total">
          <span class="doc-total__label">合计金额</span>
          <span class="doc-total__value"><span class="cur">¥</span>{{ $money(detail?.quotation?.totalAmount || 0) }}</span>
        </div>
      </div>

      <div v-if="detail?.quotation?.status === 'APPROVED'" class="drawer-actions">
        <el-button
          v-if="hasPerm('purchase:quotation:convert') && !detail?.quotation?.expired"
          type="primary"
          @click="handleConvert(detail!.quotation)"
        >转采购订单</el-button>
        <span v-if="detail?.quotation?.expired" class="hint">报价已过期，不能转单：请回到草稿改有效期或重新报价。</span>
      </div>

      <ApprovalTrace biz-type="PURCHASE_QUOTATION" :biz-id="detail?.quotation?.id" />
    </el-drawer>

    <!-- 比价（M49 核心价值点）：同一物料横向看多家供应商 -->
    <el-drawer v-model="compareVisible" size="1000px" title="比价">
      <div class="compare-bar">
        <el-select v-model="compareMaterialId" placeholder="选择要比较的物料" filterable style="width: 320px">
          <el-option v-for="m in materials" :key="m.id" :label="`${m.code} - ${m.name}`" :value="m.id!" />
        </el-select>
        <el-checkbox v-model="compareIncludeUnapproved" style="margin-left: 12px" @change="runCompare">
          含未审批
        </el-checkbox>
        <el-button type="primary" :disabled="!compareMaterialId" style="margin-left: auto" @click="runCompare">
          查询
        </el-button>
      </div>
      <div class="hint" style="margin: 8px 0 12px">
        默认只显示<b>已批准且未过期</b>的报价，按折后单价从低到高；已成交/已关闭的报价不参与比价。
        「含未审批」会把草稿与在审的报价一起列出来，便于报价刚录进来时先看横向水平。
      </div>
      <el-table :data="compareRows" v-loading="comparing" border size="small" empty-text="没有可比较的报价">
        <el-table-column type="index" label="#" width="40" align="center" />
        <el-table-column label="供应商" min-width="132" show-overflow-tooltip>
          <template #default="{ row }">{{ row.supplierName || row.supplierCode || row.supplierId }}</template>
        </el-table-column>
        <el-table-column label="折后单价" width="88" align="right">
          <template #default="{ row }">
            <span :class="{ 'best-price': row === compareRows[0] }">{{ Number(row.unitPrice || 0).toFixed(4) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="原价" width="84" align="right">
          <template #default="{ row }">{{ Number(row.price || 0).toFixed(4) }}</template>
        </el-table-column>
        <el-table-column label="折扣" width="74" align="right">
          <template #default="{ row }">{{ Number(row.discountRate || 0).toFixed(2) }}%</template>
        </el-table-column>
        <el-table-column label="数量" width="70" align="right">
          <template #default="{ row }">{{ $qty(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="交期" width="104" align="center">
          <template #default="{ row }">{{ row.deliveryDate || '未承诺' }}</template>
        </el-table-column>
        <el-table-column label="有效期至" width="104" align="center">
          <template #default="{ row }">{{ row.validUntil || '长期' }}</template>
        </el-table-column>
        <el-table-column label="报价单" width="142">
          <template #default="{ row }">{{ row.docNo }}</template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="88">
          <template #default="{ row }">
            <el-tag :type="STATUS_TAGS[row.status] || 'info'" size="small">
              {{ STATUS_LABELS[row.status] || row.status }}
            </el-tag>
          </template>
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
import { materialApi, supplierApi, type BaseData } from '@/api/base'
import {
  listQuotations, getQuotation, createQuotation, updateQuotation, deleteQuotation,
  submitQuotation, approveQuotation, rejectQuotation, reopenQuotation, closeQuotation, convertQuotation,
  compareQuotations,
  type PurchaseQuotation, type PurchaseQuotationItem, type PurchaseQuotationDetail, type QuotationCompareRow
} from '@/api/purchaseQuotation'
import { isBusy, runLocked, rowLocked } from '@/utils/actionLock'
import { collectAll, downloadCsv, stampedName, toCsv, type CsvColumn } from '@/utils/csv'
import { useListQuery } from '@/composables/useListQuery'
import ApprovalTrace from '@/components/ApprovalTrace.vue'

const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '已提交', APPROVED: '已批准', REJECTED: '已驳回',
  CONVERTED: '已转订单', CLOSED: '已关闭'
}
const STATUS_TAGS: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger',
  CONVERTED: 'primary', CLOSED: 'info'
}

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<PurchaseQuotation[]>([])
const total = ref(0)
const loading = ref(false)
const exporting = ref(false)
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } = useListQuery({
  filters: { keyword: 'string', status: 'string', onlyOpen: 'boolean', onlyExpired: 'boolean' }
})

const suppliers = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const materialNameMap = computed(() =>
  Object.fromEntries(materials.value.map(m => [m.id!, `${m.code} - ${m.name}`])))

const formVisible = ref(false)
const saving = ref(false)
const form = ref<PurchaseQuotation & { items: PurchaseQuotationItem[] }>({ items: [] })

const detailVisible = ref(false)
const detail = ref<PurchaseQuotationDetail | null>(null)

const compareVisible = ref(false)
const comparing = ref(false)
const compareMaterialId = ref<string | undefined>(undefined)
const compareIncludeUnapproved = ref(false)
const compareRows = ref<QuotationCompareRow[]>([])

/**
 * 折后单价与金额在前端**只做展示**，口径必须与后端一致：
 * unitPrice = price × (100-折扣)/100（4 位），amount = unitPrice × 数量（4 位）。
 * 保存后一律以重新拉取的明细为准（前端不落库）。
 */
function rowUnitPrice(row: PurchaseQuotationItem) {
  const price = Number(row.price || 0)
  const rate = Number(row.discountRate || 0)
  return Math.round(price * (100 - rate)) / 100
}
function rowAmount(row: PurchaseQuotationItem) {
  return Math.round(rowUnitPrice(row) * Number(row.quantity || 0) * 10000) / 10000
}
const formTotal = computed(() =>
  (form.value.items || []).reduce((sum, it) => sum + rowAmount(it), 0))

function defaultPrice(materialId?: number) {
  const hit = materials.value.find(m => m.id === materialId)
  return hit ? Number(hit.purchasePrice || 0) : 0
}

/** 已转单/已关闭是终态：不显示关闭按钮（否则点了必然被后端拒一次） */
function canClose(row: PurchaseQuotation) {
  return row.status !== 'CONVERTED' && row.status !== 'CLOSED'
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listQuotations({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      keyword: filters.keyword ? String(filters.keyword) : undefined,
      status: filters.status ? String(filters.status) : undefined,
      onlyOpen: filters.onlyOpen === true ? true : undefined,
      onlyExpired: filters.onlyExpired === true ? true : undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
    syncQuery()
  } finally {
    loading.value = false
  }
}

async function exportCsv() {
  if (exporting.value) return
  exporting.value = true
  try {
    const { rows, truncated } = await collectAll<PurchaseQuotation>((pageNum, pageSize) =>
      listQuotations({
        pageNum, pageSize,
        keyword: filters.keyword ? String(filters.keyword) : undefined,
        status: filters.status ? String(filters.status) : undefined,
        onlyOpen: filters.onlyOpen === true ? true : undefined,
        onlyExpired: filters.onlyExpired === true ? true : undefined
      }) as any
    )
    const columns: CsvColumn<PurchaseQuotation>[] = [
      { title: '单据号', value: row => row.docNo },
      { title: '供应商', value: row => row.supplierName || row.supplierId },
      { title: '报价日期', value: row => row.quotationDate },
      { title: '有效期至', value: row => row.validUntil || '长期有效' },
      { title: '已过期', value: row => (row.expired ? '是' : '否') },
      { title: '总金额', value: row => row.totalAmount ?? 0, digits: 2 },
      { title: '状态', value: row => STATUS_LABELS[row.status as string] || row.status },
      { title: '转成订单', value: row => row.convertedOrderNo || '' },
      { title: '来源请购', value: row => row.sourceRequisitionNo || '' },
      { title: '审核时间', value: row => row.auditTime },
      { title: '备注', value: row => row.remark }
    ]
    downloadCsv(stampedName('采购报价单'), toCsv(columns, rows))
    ElMessage.success(truncated ? `已导出 ${rows.length} 行（超出单次上限，余下未导出）` : `已导出 ${rows.length} 行`)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    exporting.value = false
  }
}

async function loadOptions() {
  const [sRes, mRes] = await Promise.all([
    supplierApi.list({ pageNum: 1, pageSize: 200 }),
    materialApi.list({ pageNum: 1, pageSize: 200 })
  ]) as any[]
  suppliers.value = sRes.records
  materials.value = mRes.records
}

function addItem() {
  form.value.items.push({ materialId: undefined, quantity: 1, price: 0, discountRate: 0, deliveryDate: undefined })
}

function openCreate() {
  form.value = {
    supplierId: undefined, quotationDate: today(), validUntil: undefined, paymentDays: undefined,
    sourceRequisitionId: undefined, sourceRequisitionNo: undefined, remark: '',
    items: [{ materialId: undefined, quantity: 1, price: 0, discountRate: 0, deliveryDate: undefined }]
  }
  formVisible.value = true
}

async function openEdit(row: PurchaseQuotation) {
  const resp = await getQuotation(row.id!) as any
  form.value = {
    ...resp.quotation,
    items: (resp.items || []).map((it: any) => ({
      materialId: it.materialId, quantity: Number(it.quantity), price: Number(it.price),
      discountRate: Number(it.discountRate || 0),
      deliveryDate: it.deliveryDate || undefined, remark: it.remark
    }))
  }
  formVisible.value = true
}

async function save() {
  if (saving.value) return
  if (!form.value.supplierId) {
    ElMessage.warning('请选择供应商')
    return
  }
  const items = (form.value.items || []).filter(it => it.materialId)
  if (items.length === 0) {
    ElMessage.warning('请至少添加一条明细并选择物料')
    return
  }
  saving.value = true
  try {
    if (form.value.id) {
      await updateQuotation(form.value.id, { ...form.value, items })
    } else {
      await createQuotation({ ...form.value, items })
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function openDetail(row: PurchaseQuotation) {
  const resp = await getQuotation(row.id!) as any
  detail.value = { quotation: resp.quotation, items: resp.items }
  detailVisible.value = true
}

async function doActionRaw(fn: (id: string | number) => Promise<any>, row: PurchaseQuotation, successMsg: string) {
  await fn(row.id!)
  ElMessage.success(successMsg)
  await load(pageNum.value)
}

const doAction = (fn: (id: string | number) => Promise<any>, row: any, successMsg: string) =>
  runLocked('pq-action:' + row.id, () => doActionRaw(fn, row, successMsg))

const handleReject = (row: any) => runLocked('pq-action:' + row.id, async () => {
  const r = await ElMessageBox.prompt('驳回原因（会记入单据审批记录，提交人可修改后重新提交）', '驳回采购报价单', {
    inputType: 'textarea',
    inputPlaceholder: '如：该供应商价格高于市场价，请再询两家',
    confirmButtonText: '确认驳回',
    cancelButtonText: '取消'
  }).catch(() => null) as any
  if (!r) return
  await rejectQuotation(row.id, (r.value || '').trim() || undefined)
  ElMessage.success('已驳回')
  await load(pageNum.value)
})

/** 转单：生成草稿采购订单，任何调整都在订单草稿上做（报价单是快照） */
const handleConvert = (row: any) => runLocked('pq-convert:' + row.id, async () => {
  const ok = await ElMessageBox.confirm(
    `确定把报价「${row.docNo}」转成采购订单吗？\n将生成一张**草稿**订单（明细与账期全继承），还需在订单页提交并经审批才成立合同。`,
    '转采购订单',
    { confirmButtonText: '确认转单', cancelButtonText: '取消', type: 'info' }
  ).catch(() => null)
  if (ok === null) return
  const resp = await convertQuotation(row.id) as any
  ElMessage.success(`已生成采购订单 ${resp.orderNo}（草稿）`)
  detailVisible.value = false
  await load(pageNum.value)
})

async function handleDeleteRaw(row: PurchaseQuotation) {
  await ElMessageBox.confirm(`确定删除报价「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteQuotation(row.id!)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

const handleDelete = rowLocked<any>('delete', handleDeleteRaw)

function openCompare() {
  compareRows.value = []
  compareIncludeUnapproved.value = false
  compareVisible.value = true
}

async function runCompare() {
  if (!compareMaterialId.value) return
  comparing.value = true
  try {
    compareRows.value = await compareQuotations({
      materialId: compareMaterialId.value,
      validOnly: !compareIncludeUnapproved.value
    }) as any
  } finally {
    comparing.value = false
  }
}

function today() {
  return new Date().toISOString().slice(0, 10)
}

onMounted(async () => {
  await Promise.all([load(pageNum.value), loadOptions()])
  watchUrl(() => load(pageNum.value))
})

function onSizeChange(size: number) {
  changeSize(size)
  load(1)
}
</script>

<style scoped>
/* 过期日期用警示色，色值取主题令牌，换肤时自动跟随 */
.is-expired {
  color: var(--el-color-danger);
  font-weight: 600;
}
.muted {
  color: var(--el-text-color-secondary);
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
.drawer-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 16px 0 0;
}
/* 比价表里最低价高亮：采购员一眼看到「选这家」 */
.best-price {
  color: var(--el-color-success);
  font-weight: 700;
}
.compare-bar {
  display: flex;
  align-items: center;
  gap: 8px;
}
</style>
