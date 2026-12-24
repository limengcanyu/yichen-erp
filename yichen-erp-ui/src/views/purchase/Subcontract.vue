<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="filters.keyword" placeholder="搜索单号 / 备注..." clearable
        style="width: 200px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option v-for="(label, key) in STATUS_LABELS" :key="key" :label="label" :value="key" />
      </el-select>
      <el-select v-model="filters.supplierId" placeholder="全部供应商" clearable filterable style="width: 190px; margin-right: 12px" @change="load(1)">
        <el-option v-for="s in suppliers" :key="s.id" :label="s.name" :value="s.id!" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('purchase:subcontract:edit')" type="primary" style="margin-left: auto" @click="openCreate">
        新建委外单
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="委外单号" width="152" />
      <el-table-column label="供应商" min-width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.supplierName || supplierMap[row.supplierId] || row.supplierId }}</template>
      </el-table-column>
      <el-table-column label="收料仓库" width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ row.warehouseName || warehouseMap[row.warehouseId] || row.warehouseId }}</template>
      </el-table-column>
      <el-table-column label="成品" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">{{ row.itemSummary || '-' }}</template>
      </el-table-column>
      <el-table-column label="加工费" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalProcessingAmount || 0) }}</template>
      </el-table-column>
      <el-table-column prop="subcontractDate" label="委外日期" width="115" />
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="STATUS_TAGS[row.status] || 'info'">{{ STATUS_LABELS[row.status] || row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="300" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            v-if="hasPerm('purchase:subcontract:edit') && editable(row)"
            link type="primary" @click="openEdit(row)"
          >编辑</el-button>
          <el-button
            v-if="hasPerm('purchase:subcontract:submit') && editable(row)"
            link type="warning" :loading="isBusy('sc-submit:' + row.id)" @click="doSubmit(row)"
          >提交</el-button>
          <el-button
            v-if="hasPerm('purchase:subcontract:audit') && (editable(row) || row.status === 'SUBMITTED')"
            link type="success" :loading="isBusy('sc-audit:' + row.id)" @click="doApprove(row)"
          >{{ row.status === 'SUBMITTED' ? '审批通过' : '审核' }}</el-button>
          <el-button
            v-if="hasPerm('purchase:subcontract:audit') && row.status === 'SUBMITTED'"
            link type="warning" :loading="isBusy('sc-audit:' + row.id)" @click="doReject(row)"
          >驳回</el-button>
          <el-button
            v-if="hasPerm('purchase:subcontract:delete') && editable(row)"
            link type="danger" :loading="isBusy('sc-delete:' + row.id)" @click="handleDelete(row)"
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

    <!-- 新建 / 编辑 -->
    <el-dialog v-model="formVisible" width="1080px" top="5vh" :close-on-click-modal="false">
      <template #header>
        <div class="doc-drawer-title">
          <span class="t">{{ form.id ? '编辑委外加工单' : '新建委外加工单' }}</span>
          <span v-if="form.docNo" class="no">{{ form.docNo }}</span>
        </div>
      </template>

      <div class="doc-section">
        <div class="doc-section__title">基本信息</div>
        <el-form :inline="true" label-width="88px">
          <el-form-item label="供应商" required>
            <el-select v-model="form.supplierId" filterable placeholder="选择供应商" style="width: 220px">
              <el-option v-for="s in suppliers" :key="s.id" :label="s.name" :value="s.id!" />
            </el-select>
          </el-form-item>
          <el-form-item label="收料仓库" required>
            <el-select v-model="form.warehouseId" filterable placeholder="选择仓库" style="width: 190px">
              <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id!" />
            </el-select>
          </el-form-item>
          <el-form-item label="委外日期">
            <el-date-picker v-model="form.subcontractDate" type="date" value-format="YYYY-MM-DD" style="width: 160px" />
          </el-form-item>
          <el-form-item label="备注">
            <el-input v-model="form.remark" placeholder="选填" style="width: 260px" />
          </el-form-item>
        </el-form>
        <div class="muted">组件由我方供料，发料时从上面的仓库出库；成品加工完收回同一仓库。</div>
      </div>

      <div class="doc-section">
        <div class="doc-section__title">
          成品与组件
          <el-button link type="primary" style="margin-left: 8px" @click="addItem">+ 加一行成品</el-button>
        </div>
        <el-table
          :data="form.items" border size="small" row-key="_k"
          :expand-row-keys="expandKeys" @expand-change="onExpandChange"
        >
          <el-table-column type="expand">
            <template #default="{ row }">
              <div class="comp-box">
                <div class="comp-box__title">
                  组件清单（发料依据）
                  <el-button link type="primary" size="small" @click="addComponent(row)">+ 加组件</el-button>
                </div>
                <el-table :data="row.components" border size="small">
                  <el-table-column label="组件物料" min-width="220">
                    <template #default="{ row: c }">
                      <el-select v-model="c.materialId" filterable placeholder="选择组件" style="width: 100%">
                        <el-option v-for="m in materials" :key="m.id" :label="`${m.code} ${m.name}`" :value="m.id!" />
                      </el-select>
                    </template>
                  </el-table-column>
                  <el-table-column label="单位用量" width="130">
                    <template #default="{ row: c }">
                      <el-input-number v-model="c.qtyPerUnit" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
                    </template>
                  </el-table-column>
                  <el-table-column label="应发" width="110" align="right">
                    <template #default="{ row: c }">{{ $qty(Number(c.qtyPerUnit || 0) * Number(row.quantity || 0)) }}</template>
                  </el-table-column>
                  <el-table-column label="操作" width="80">
                    <template #default="{ $index }">
                      <el-button link type="danger" @click="row.components.splice($index, 1)">删</el-button>
                    </template>
                  </el-table-column>
                  <template #empty><span class="muted">这一行成品没有组件，加工完就是我方全料委外</span></template>
                </el-table>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="成品物料" min-width="220">
            <template #default="{ row }">
              <el-select v-model="row.materialId" filterable placeholder="选择成品" style="width: 100%">
                <el-option v-for="m in materials" :key="m.id" :label="`${m.code} ${m.name}`" :value="m.id!" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="数量" width="130">
            <template #default="{ row }">
              <el-input-number v-model="row.quantity" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="加工费单价" width="140">
            <template #default="{ row }">
              <el-input-number v-model="row.unitPrice" :min="0" :precision="4" :controls="false" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="加工费小计" width="120" align="right">
            <template #default="{ row }">¥ {{ $money(Number(row.quantity || 0) * Number(row.unitPrice || 0)) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="80">
            <template #default="{ $index }">
              <el-button link type="danger" @click="form.items.splice($index, 1)">删</el-button>
            </template>
          </el-table-column>
          <template #empty><span class="muted">还没有成品行，点右上「加一行成品」</span></template>
        </el-table>
        <div class="form-total">
          加工费合计：<b>¥ {{ $money(formTotal) }}</b>
          <span class="muted" style="margin-left: 12px">（只算加工费，料钱按发料时的实际成本进成品成本）</span>
        </div>
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" size="880px" :title="detail?.docNo || '委外加工单'">
      <div v-if="detail" class="detail-wrap">
        <div class="detail-actions">
          <el-button v-if="detail.canSubmit" type="warning" size="small" @click="doSubmit(detail)">提交</el-button>
          <el-button v-if="detail.canAudit" type="success" size="small" @click="doApprove(detail)">
            {{ detail.status === 'SUBMITTED' ? '审批通过' : '审核' }}
          </el-button>
          <el-button v-if="detail.status === 'SUBMITTED'" type="warning" size="small" @click="doReject(detail)">驳回</el-button>
          <el-button v-if="detail.canIssue" size="small" @click="openIssue">发料</el-button>
          <el-button v-if="detail.canReceive" type="primary" size="small" @click="openReceive">收货</el-button>
          <el-button v-if="detail.canReceive" size="small" @click="openReturn">退料</el-button>
          <el-button v-if="detail.canClose" type="info" size="small" @click="doClose">关单</el-button>
        </div>

        <el-alert
          v-if="detail.closeNotice" :title="detail.closeNotice" type="warning"
          :closable="false" show-icon style="margin-bottom: 12px"
        />

        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="状态">
            <el-tag :type="STATUS_TAGS[detail.status!] || 'info'">{{ STATUS_LABELS[detail.status!] || detail.status }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="供应商">{{ detail.supplierName }}</el-descriptions-item>
          <el-descriptions-item label="收料仓库">{{ detail.warehouseName }}</el-descriptions-item>
          <el-descriptions-item label="委外日期">{{ detail.subcontractDate }}</el-descriptions-item>
          <el-descriptions-item label="加工费合计">¥ {{ $money(detail.totalProcessingAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="已计加工费">¥ {{ $money(detail.accruedProcessingAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="已开票">¥ {{ $money(detail.invoicedProcessingAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="未开票">¥ {{ $money(detail.uninvoicedProcessingAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="已付加工费">¥ {{ $money(detail.settledProcessingAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="未付加工费">
            <span :class="{ 'danger-text': Number(detail.unpaidProcessingAmount || 0) < 0 }">
              ¥ {{ $money(detail.unpaidProcessingAmount || 0) }}
            </span>
          </el-descriptions-item>
          <el-descriptions-item label="最早到期">
            {{ detail.earliestDueDate || '—' }}
            <span v-if="Number(detail.overdueDays || 0) > 0" class="danger-text">（逾期 {{ detail.overdueDays }} 天）</span>
          </el-descriptions-item>
          <el-descriptions-item label="应付单号" :span="2">{{ detail.payableNos || '—' }}</el-descriptions-item>
          <el-descriptions-item label="成品进度">
            {{ $qty(detail.receivedQty || 0) }} / {{ $qty(detail.orderedQty || 0) }}
          </el-descriptions-item>
          <el-descriptions-item label="已发料金额">¥ {{ $money(detail.issuedAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="在供应商处">¥ {{ $money(detail.outsideMaterialAmount || 0) }}</el-descriptions-item>
          <el-descriptions-item label="备注" :span="3">{{ detail.remark || '—' }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.rejectReason" label="驳回原因" :span="3">
            <span class="danger-text">{{ detail.rejectReason }}</span>
          </el-descriptions-item>
        </el-descriptions>

        <div class="doc-section" style="margin-top: 16px">
          <div class="doc-section__title">成品</div>
          <el-table :data="detail.items" border size="small">
            <el-table-column label="成品" min-width="200">
              <template #default="{ row }">{{ row.materialCode }} {{ row.materialName }}</template>
            </el-table-column>
            <el-table-column label="数量" width="90" align="right">
              <template #default="{ row }">{{ $qty(row.quantity) }}</template>
            </el-table-column>
            <el-table-column label="已收" width="90" align="right">
              <template #default="{ row }">{{ $qty(row.receivedQty) }}</template>
            </el-table-column>
            <el-table-column label="待收" width="90" align="right">
              <template #default="{ row }">{{ $qty(row.pendingQty) }}</template>
            </el-table-column>
            <el-table-column label="加工费单价" width="110" align="right">
              <template #default="{ row }">¥ {{ $money(row.unitPrice) }}</template>
            </el-table-column>
            <el-table-column label="已发料金额" width="120" align="right">
              <template #default="{ row }">¥ {{ $money(row.issuedComponentAmount) }}</template>
            </el-table-column>
            <el-table-column label="已转出料钱" width="120" align="right">
              <template #default="{ row }">¥ {{ $money(row.receivedComponentAmount) }}</template>
            </el-table-column>
          </el-table>
        </div>

        <div class="doc-section">
          <div class="doc-section__title">组件（发料 / 退料依据）</div>
          <el-table :data="componentRows" border size="small">
            <el-table-column label="组件" min-width="200">
              <template #default="{ row }">{{ row.materialCode }} {{ row.materialName }}</template>
            </el-table-column>
            <el-table-column label="应发" width="88" align="right">
              <template #default="{ row }">{{ $qty(row.requiredQty) }}</template>
            </el-table-column>
            <el-table-column label="已发" width="88" align="right">
              <template #default="{ row }">{{ $qty(row.issuedQty) }}</template>
            </el-table-column>
            <el-table-column label="已退" width="88" align="right">
              <template #default="{ row }">{{ $qty(row.returnedQty) }}</template>
            </el-table-column>
            <el-table-column label="可退" width="88" align="right">
              <template #default="{ row }">{{ $qty(row.returnableQty) }}</template>
            </el-table-column>
            <el-table-column label="已发料金额" width="120" align="right">
              <template #default="{ row }">¥ {{ $money(row.issuedAmount) }}</template>
            </el-table-column>
          </el-table>
        </div>

        <el-tabs v-model="docTab" style="margin-top: 12px">
          <el-tab-pane :label="`发料 ${detail.issues?.length || 0}`" name="ISSUE">
            <el-table :data="detail.issues" border size="small">
              <el-table-column prop="docNo" label="发料单号" width="150" />
              <el-table-column prop="bizDate" label="日期" width="110" />
              <el-table-column label="金额" width="110" align="right">
                <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
              </el-table-column>
              <el-table-column prop="voucherNo" label="凭证号" width="150" />
              <el-table-column label="明细" min-width="240">
                <template #default="{ row }">
                  <span v-for="(l, i) in row.lines" :key="i" class="line-chip">
                    {{ l.materialCode }} × {{ $qty(l.quantity) }}（¥ {{ $money(l.amount) }}）
                  </span>
                </template>
              </el-table-column>
            </el-table>
          </el-tab-pane>
          <el-tab-pane :label="`收货 ${detail.receipts?.length || 0}`" name="RECEIPT">
            <el-table :data="detail.receipts" border size="small">
              <el-table-column prop="docNo" label="收货单号" width="150" />
              <el-table-column prop="bizDate" label="日期" width="110" />
              <el-table-column label="金额" width="110" align="right">
                <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
              </el-table-column>
              <el-table-column prop="voucherNo" label="凭证号" width="150" />
              <el-table-column label="明细" min-width="240">
                <template #default="{ row }">
                  <span v-for="(l, i) in row.lines" :key="i" class="line-chip">
                    {{ l.materialCode }} × {{ $qty(l.quantity) }}（单位成本 ¥ {{ $money(l.unitCost) }}）
                  </span>
                </template>
              </el-table-column>
            </el-table>
          </el-tab-pane>
          <el-tab-pane :label="`退料 ${detail.returns?.length || 0}`" name="RETURN">
            <el-table :data="detail.returns" border size="small">
              <el-table-column prop="docNo" label="退料单号" width="150" />
              <el-table-column prop="bizDate" label="日期" width="110" />
              <el-table-column label="金额" width="110" align="right">
                <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
              </el-table-column>
              <el-table-column prop="voucherNo" label="凭证号" width="150" />
              <el-table-column label="明细" min-width="240">
                <template #default="{ row }">
                  <span v-for="(l, i) in row.lines" :key="i" class="line-chip">
                    {{ l.materialCode }} × {{ $qty(l.quantity) }}（¥ {{ $money(l.amount) }}）
                  </span>
                </template>
              </el-table-column>
            </el-table>
          </el-tab-pane>
        </el-tabs>

        <ApprovalTrace v-if="detail.status !== 'DRAFT'" biz-type="SUBCONTRACT" :biz-id="detail.id!" />
      </div>
    </el-drawer>

    <!-- 发料 / 收货 / 退料 -->
    <el-dialog v-model="opVisible" :title="OP_TITLE[opMode]" width="820px" top="8vh">
      <el-table :data="opLines" border size="small">
        <el-table-column label="物料" min-width="200">
          <template #default="{ row }">{{ row.label }}</template>
        </el-table-column>
        <el-table-column :label="opMode === 'RECEIPT' ? '待收' : opMode === 'RETURN' ? '可退' : '还可发'" width="100" align="right">
          <template #default="{ row }">{{ $qty(row.available) }}</template>
        </el-table-column>
        <el-table-column label="本次数量" width="150">
          <template #default="{ row }">
            <el-input-number v-model="row.quantity" :min="0" :max="Number(row.available)" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="批次 / 序列号" width="170">
          <template #default="{ row }">
            <el-input v-model="row.batchNo" size="small" placeholder="留空按先进先出" />
            <!-- 委外发料按件发（序列号物料必须逐号）；收货同理按件回厂 -->
            <SerialNosEditor v-model="row.serialNos" :quantity="row.quantity" />
          </template>
        </el-table-column>
      </el-table>
      <div class="muted" style="margin-top: 8px">
        {{ OP_HINT[opMode] }}
      </div>
      <template #footer>
        <el-button @click="opVisible = false">取消</el-button>
        <el-button type="primary" :loading="opSaving" @click="submitOp">确认{{ OP_TITLE[opMode] }}</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { materialApi, supplierApi, type BaseData } from '@/api/base'
import { warehouseApi } from '@/api/inventory'
import ApprovalTrace from '@/components/ApprovalTrace.vue'
import SerialNosEditor from '@/components/SerialNosEditor.vue'
import { isBusy, rowLocked } from '@/utils/actionLock'
import {
  listSubcontracts, getSubcontract, createSubcontract, updateSubcontract, deleteSubcontract,
  submitSubcontract, approveSubcontract, rejectSubcontract, closeSubcontract,
  issueComponents, receiveProducts, returnComponents,
  type Subcontract, type SubcontractDetail, type SubcontractItem, type SubcontractComponent
} from '@/api/purchaseSubcontract'

const STATUS_LABELS: Record<string, string> = {
  DRAFT: '草稿', SUBMITTED: '待审批', APPROVED: '已批准', REJECTED: '已驳回', CLOSED: '已关单'
}
const STATUS_TAGS: Record<string, string> = {
  DRAFT: 'info', SUBMITTED: 'warning', APPROVED: 'success', REJECTED: 'danger', CLOSED: 'info'
}
const OP_TITLE: Record<string, string> = { ISSUE: '发料', RECEIPT: '收货', RETURN: '退料' }
const OP_HINT: Record<string, string> = {
  ISSUE: '发料按实际出库成本记「借 1408 委外加工物资 / 贷 1405 库存商品」，不产生应付。',
  RECEIPT: '收货成本 =（本行已发料金额 + 加工费），只有加工费生成应付；最后一次收货吸收料钱尾差。',
  RETURN: '退料把料退回仓库：借 1405 / 贷 1408，可退量 = 已发 − 已退 − 已耗用。'
}

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const records = ref<Subcontract[]>([])
const total = ref(0)
const loading = ref(false)
const pageNum = ref(1)
const pageSize = ref(20)
const filters = ref<{ keyword?: string; status?: string; supplierId?: number }>({})

const suppliers = ref<BaseData[]>([])
const materials = ref<BaseData[]>([])
const warehouses = ref<BaseData[]>([])
const supplierMap = computed(() => Object.fromEntries(suppliers.value.map(s => [s.id!, s.name])))
const warehouseMap = computed(() => Object.fromEntries(warehouses.value.map(w => [w.id!, w.name])))

function editable(row: { status?: string }) {
  return row.status === 'DRAFT' || row.status === 'REJECTED'
}

async function load(page = pageNum.value) {
  pageNum.value = page
  loading.value = true
  try {
    const data: any = await listSubcontracts({
      pageNum: pageNum.value, pageSize: pageSize.value, ...filters.value
    })
    records.value = data.records || []
    total.value = Number(data.total || 0)
  } finally {
    loading.value = false
  }
}

// ---------------------------------------------------------------- 新建 / 编辑

const formVisible = ref(false)
const saving = ref(false)
const form = ref<{ id?: number; docNo?: string; supplierId?: number; warehouseId?: number;
  subcontractDate?: string; remark?: string; items: SubcontractItem[] }>({
  items: []
})

const formTotal = computed(() => form.value.items.reduce(
  (sum, it) => sum + Number(it.quantity || 0) * Number(it.unitPrice || 0), 0))

function openCreate() {
  expandKeys.value = []
  form.value = { subcontractDate: new Date().toISOString().slice(0, 10), items: [emptyItem()] }
  formVisible.value = true
}

async function openEdit(row: Subcontract) {
  const data: any = await getSubcontract(row.id!)
  form.value = {
    id: data.id, docNo: data.docNo, supplierId: data.supplierId, warehouseId: data.warehouseId,
    subcontractDate: data.subcontractDate, remark: data.remark,
    items: (data.items || []).map((it: SubcontractItem) => ({
      _k: newKey(), materialId: it.materialId, quantity: Number(it.quantity), unitPrice: Number(it.unitPrice),
      remark: it.remark,
      components: (it.components || []).map((c: SubcontractComponent) => ({
        materialId: c.materialId, qtyPerUnit: Number(c.qtyPerUnit), remark: c.remark
      }))
    }))
  }
  formVisible.value = true
}

/** 行的客户端稳定键：没有 id 的草稿行也要能定位展开态（加组件后 el-table 会重建行内容） */
let rowSeq = 0
function newKey() {
  return 'r' + (++rowSeq)
}

/** 展开态自己管：加/删组件后 Vue 重渲染行内容，交给 el-table 内部状态会被收起（实测点「+ 加组件」后整行合上） */
const expandKeys = ref<string[]>([])
function onExpandChange(_row: SubcontractItem, expanded: SubcontractItem[]) {
  expandKeys.value = expanded.map(r => r._k!)
}

function emptyItem(): SubcontractItem {
  return { _k: newKey(), quantity: 1, unitPrice: 0, components: [] }
}

function addItem() {
  form.value.items.push(emptyItem())
}

function addComponent(row: SubcontractItem) {
  if (!row.components) row.components = []
  row.components.push({ qtyPerUnit: 1 })
  // 加完保持展开，不然用户看不到刚加的那行
  if (row._k && !expandKeys.value.includes(row._k)) expandKeys.value = [...expandKeys.value, row._k]
}

async function save() {
  if (!form.value.supplierId) {
    ElMessage.warning('请选择供应商')
    return
  }
  if (!form.value.warehouseId) {
    ElMessage.warning('请选择收料仓库')
    return
  }
  if (!form.value.items.length) {
    ElMessage.warning('至少要有一行成品')
    return
  }
  for (const it of form.value.items) {
    if (!it.materialId) {
      ElMessage.warning('成品行有物料没选')
      return
    }
    if (!it.quantity || Number(it.quantity) <= 0) {
      ElMessage.warning('成品数量必须大于 0')
      return
    }
    for (const c of it.components || []) {
      if (!c.materialId || !c.qtyPerUnit) {
        ElMessage.warning('组件行有物料没选或用量为 0')
        return
      }
    }
  }
  saving.value = true
  try {
    const payload = {
      supplierId: form.value.supplierId,
      warehouseId: form.value.warehouseId,
      subcontractDate: form.value.subcontractDate,
      remark: form.value.remark,
      items: form.value.items.map(it => ({
        materialId: it.materialId, quantity: it.quantity, unitPrice: it.unitPrice || 0, remark: it.remark,
        components: (it.components || []).map(c => ({
          materialId: c.materialId, qtyPerUnit: c.qtyPerUnit, remark: c.remark
        }))
      }))
    }
    if (form.value.id) {
      await updateSubcontract(form.value.id, payload)
      ElMessage.success('已保存')
    } else {
      await createSubcontract(payload)
      ElMessage.success('已建单（草稿）')
    }
    formVisible.value = false
    await load()
  } finally {
    saving.value = false
  }
}

// ---------------------------------------------------------------- 动作

async function doSubmitRaw(row: Subcontract) {
  await submitSubcontract(row.id!)
  ElMessage.success('已提交')
  await refresh(row.id!)
}
const doSubmit = rowLocked<Subcontract>('sc-submit', doSubmitRaw)

async function doApproveRaw(row: Subcontract) {
  const ok = await ElMessageBox.confirm(
    row.status === 'SUBMITTED'
      ? `确认审批通过「${row.docNo}」吗？通过后即可发料与收货`
      : `确认审核「${row.docNo}」吗？没配审批规则时会直接通过`,
    '提示', { type: 'warning' }
  ).catch(() => null)
  if (!ok) return
  await approveSubcontract(row.id!)
  ElMessage.success('已通过')
  await refresh(row.id!)
}
const doApprove = rowLocked<Subcontract>('sc-audit', doApproveRaw)

async function doReject(row: Subcontract) {
  const input = await ElMessageBox.prompt(`驳回「${row.docNo}」，请填写驳回原因`, '驳回', {
    inputPlaceholder: '驳回原因'
  }).catch(() => null) as any
  if (!input) return
  await rejectSubcontract(row.id!, input.value)
  ElMessage.success('已驳回')
  await refresh(row.id!)
}

async function handleDeleteRaw(row: Subcontract) {
  await ElMessageBox.confirm(`确定删除委外单「${row.docNo}」吗？`, '提示', { type: 'warning' })
  await deleteSubcontract(row.id!)
  ElMessage.success('已删除')
  await load()
}
const handleDelete = rowLocked<Subcontract>('sc-delete', handleDeleteRaw)

async function refresh(id: number) {
  await load()
  if (detailVisible.value && detail.value?.id === id) {
    detail.value = await getSubcontract(id) as any
  }
}

// ---------------------------------------------------------------- 详情

const detailVisible = ref(false)
const detail = ref<SubcontractDetail | null>(null)
const docTab = ref('ISSUE')

const componentRows = computed(() => (detail.value?.items || []).flatMap(it => it.components || []))

async function openDetail(row: Subcontract) {
  detail.value = await getSubcontract(row.id!) as any
  docTab.value = 'ISSUE'
  detailVisible.value = true
}

async function doClose() {
  if (!detail.value) return
  const ok = await ElMessageBox.confirm(
    detail.value.closeNotice
      ? `${detail.value.closeNotice}。仍要关单吗？`
      : `确认关闭「${detail.value.docNo}」吗？关单后不能再发料/收货`,
    '关单', { type: 'warning' }
  ).catch(() => null)
  if (!ok) return
  const data: any = await closeSubcontract(detail.value.id!)
  detail.value = data
  ElMessage.success('已关单')
  await load()
}

// ---------------------------------------------------------------- 发料/收货/退料

const opVisible = ref(false)
const opMode = ref<'ISSUE' | 'RECEIPT' | 'RETURN'>('ISSUE')
const opSaving = ref(false)
const opLines = ref<{ keyId: number; label: string; available: number; quantity: number; batchNo?: string; serialNos?: string }[]>([])

function openIssue() {
  opMode.value = 'ISSUE'
  opLines.value = componentRows.value
    .filter(c => Number(c.pendingQty || 0) > 0)
    .map(c => ({
      keyId: c.id!, label: `${c.materialCode} ${c.materialName}`,
      available: Number(c.pendingQty || 0), quantity: Number(c.pendingQty || 0)
    }))
  opVisible.value = true
}

function openReceive() {
  opMode.value = 'RECEIPT'
  opLines.value = (detail.value?.items || [])
    .filter(it => Number(it.pendingQty || 0) > 0)
    .map(it => ({
      keyId: it.id!, label: `${it.materialCode} ${it.materialName}`,
      available: Number(it.pendingQty || 0), quantity: Number(it.pendingQty || 0)
    }))
  opVisible.value = true
}

function openReturn() {
  opMode.value = 'RETURN'
  opLines.value = componentRows.value
    .filter(c => Number(c.returnableQty || 0) > 0)
    .map(c => ({
      keyId: c.id!, label: `${c.materialCode} ${c.materialName}`,
      available: Number(c.returnableQty || 0), quantity: 0
    }))
  opVisible.value = true
}

async function submitOp() {
  if (!detail.value) return
  const lines = opLines.value.filter(l => Number(l.quantity) > 0)
  if (!lines.length) {
    ElMessage.warning('请填写本次数量')
    return
  }
  opSaving.value = true
  try {
    let data: any
    if (opMode.value === 'ISSUE') {
      data = await issueComponents(detail.value.id!, {
        lines: lines.map(l => ({ componentId: l.keyId, quantity: l.quantity, batchNo: l.batchNo || undefined, serialNos: l.serialNos || undefined }))
      })
    } else if (opMode.value === 'RECEIPT') {
      data = await receiveProducts(detail.value.id!, {
        lines: lines.map(l => ({ itemId: l.keyId, quantity: l.quantity, batchNo: l.batchNo || undefined, serialNos: l.serialNos || undefined }))
      })
    } else {
      data = await returnComponents(detail.value.id!, {
        lines: lines.map(l => ({ componentId: l.keyId, quantity: l.quantity, batchNo: l.batchNo || undefined, serialNos: l.serialNos || undefined }))
      })
    }
    detail.value = data
    opVisible.value = false
    ElMessage.success(`${OP_TITLE[opMode.value]}已过账`)
    await load()
  } finally {
    opSaving.value = false
  }
}

onMounted(async () => {
  const [sRes, mRes, wRes] = await Promise.all([
    supplierApi.list({ pageNum: 1, pageSize: 200 }),
    materialApi.list({ pageNum: 1, pageSize: 200 }),
    warehouseApi.list({ pageNum: 1, pageSize: 100 })
  ]) as any[]
  suppliers.value = sRes.records || []
  materials.value = mRes.records || []
  warehouses.value = wRes.records || []
  await load(1)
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
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.danger-text {
  color: var(--el-color-danger);
}
.comp-box {
  padding: 8px 12px;
  background: var(--el-fill-color-lighter);
}
.comp-box__title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
  margin-bottom: 6px;
}
.form-total {
  margin-top: 8px;
  text-align: right;
}
.detail-wrap {
  padding-bottom: 24px;
}
.detail-actions {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}
.line-chip {
  display: inline-block;
  margin-right: 10px;
  color: var(--el-text-color-regular);
}
</style>
