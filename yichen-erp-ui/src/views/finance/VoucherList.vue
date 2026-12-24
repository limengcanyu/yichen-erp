<template>
  <el-card>
    <div class="toolbar">
      <el-input
        v-model="keyword" placeholder="搜索凭证号/来源单号..." clearable
        style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)"
      />
      <el-select v-model="bizType" placeholder="全部来源" clearable style="width: 150px; margin-right: 12px" @change="load(1)">
        <el-option label="采购入库" value="PURCHASE_RECEIVE" />
        <el-option label="采购退货" value="PURCHASE_RETURN" />
        <el-option label="销售出库" value="SALES_DELIVERY" />
        <el-option label="销售退货" value="SALES_RETURN" />
        <el-option label="收款核销" value="RECEIPT" />
        <el-option label="付款核销" value="PAYMENT" />
        <el-option label="核销冲销" value="SETTLE_REVERSAL" />
        <el-option label="预付货款" value="PREPAYMENT" />
        <el-option label="预付作废" value="PREPAYMENT_REVERSAL" />
      </el-select>
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="已记账" value="POSTED" />
        <el-option label="已冲销" value="VOID" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="凭证号" min-width="150" />
      <el-table-column prop="voucherDate" label="记账日期" width="120" />
      <el-table-column label="业务来源" width="130">
        <template #default="{ row }">{{ BIZ_LABELS[row.bizType] || row.bizType }}</template>
      </el-table-column>
      <el-table-column prop="bizNo" label="来源单号" min-width="150" />
      <el-table-column label="借方合计" width="130" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalDebit || 0) }}</template>
      </el-table-column>
      <el-table-column label="贷方合计" width="130" align="right">
        <template #default="{ row }">¥ {{ $money(row.totalCredit || 0) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'POSTED' ? 'success' : 'info'">
            {{ row.status === 'POSTED' ? '已记账' : '已冲销' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="auditTime" label="记账时间" width="160">
        <template #default="{ row }">{{ (row.auditTime || '-').replace('T', ' ').slice(0, 19) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="160" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">分录</el-button>
          <el-button
            v-if="hasPerm('fin:voucher:void') && row.status === 'POSTED'"
            link type="danger" :loading="isBusy('voucher-void:' + row.id)" @click="doVoid(row)"
          >冲销</el-button>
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

    <el-drawer v-model="detailVisible" :title="`记账凭证 - ${detail?.voucher?.docNo || ''}`" size="680px">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="凭证号">{{ detail?.voucher?.docNo }}</el-descriptions-item>
        <el-descriptions-item label="记账日期">{{ detail?.voucher?.voucherDate }}</el-descriptions-item>
        <el-descriptions-item label="来源单号">{{ detail?.voucher?.bizNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="detail?.voucher?.status === 'POSTED' ? 'success' : 'info'">
            {{ detail?.voucher?.status === 'POSTED' ? '已记账' : '已冲销' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="借方合计">¥ {{ $money(detail?.voucher?.totalDebit || 0) }}</el-descriptions-item>
        <el-descriptions-item label="贷方合计">¥ {{ $money(detail?.voucher?.totalCredit || 0) }}</el-descriptions-item>
        <el-descriptions-item label="备注" :span="2">{{ detail?.voucher?.remark || '-' }}</el-descriptions-item>
      </el-descriptions>

      <div class="doc-section__title" style="margin-top: 20px">会计分录 <span class="count">{{ detail?.lines?.length || 0 }} 条</span></div>
      <el-table :data="detail?.lines" border size="small">
        <el-table-column prop="lineNo" label="# " width="50" />
        <el-table-column prop="subjectCode" label="科目编码" width="100" />
        <el-table-column prop="subjectName" label="科目名称" min-width="130" />
        <el-table-column prop="summary" label="摘要" min-width="160" />
        <el-table-column label="借方" width="120" align="right">
          <template #default="{ row }">{{ Number(row.debitAmount || 0) > 0 ? $money(row.debitAmount) : '-' }}</template>
        </el-table-column>
        <el-table-column label="贷方" width="120" align="right">
          <template #default="{ row }">{{ Number(row.creditAmount || 0) > 0 ? $money(row.creditAmount) : '-' }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { listVouchers, getVoucher, voidVoucher, type FinVoucher } from '@/api/finance'
import { isBusy, rowLocked } from '@/utils/actionLock'

/**
 * 凭证业务类型中文名。
 * <p>M64 一次性补全（坑 61：这份字典早就只登记了 7 类，其余业务早已在记账，
 * 列表一直把 SUBCONTRACT_/ASSET_/OVERHEAD_ 显示成原始码）。新增 bizType 时这里必须同步加。
 */
const BIZ_LABELS: Record<string, string> = {
  PURCHASE_RECEIVE: '采购入库', PURCHASE_RETURN: '采购退货', SALES_DELIVERY: '销售出库', SALES_RETURN: '销售退货',
  RECEIPT: '收款核销', PAYMENT: '付款核销', SETTLE_REVERSAL: '核销冲销',
  PREPAYMENT: '预付货款', PREPAYMENT_REVERSAL: '预付作废',
  PURCHASE_SUBCONTRACT_ISSUE: '委外发料', PURCHASE_SUBCONTRACT_RECEIPT: '委外收货', PURCHASE_SUBCONTRACT_RETURN: '委外退料',
  PERIOD_CLOSING: '期末结转', YEAR_CLOSING: '年度结转', OPENING: '期初余额',
  ASSET_ACQUISITION: '资产购置', ASSET_DEPRECIATION: '计提折旧', ASSET_DISPOSAL: '资产处置',
  OVERHEAD_COLLECT: '制造费用归集', OVERHEAD_ALLOC: '制造费用分配',
  COST_ADJUST: '成本重估', STOCK_OPENING: '库存期初'
}

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<FinVoucher[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const bizType = ref('')
const status = ref('')
const loading = ref(false)

const detailVisible = ref(false)
const detail = ref<any>(null)

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listVouchers({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined,
      bizType: bizType.value || undefined,
      status: status.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally {
    loading.value = false
  }
}

async function openDetail(row: FinVoucher) {
  detail.value = await getVoucher(row.id!)
  detailVisible.value = true
}

async function doVoidRaw(row: FinVoucher) {
  await ElMessageBox.confirm(`确认冲销凭证「${row.docNo}」吗？冲销后不计入科目余额`, '提示', { type: 'warning' })
  await voidVoucher(row.id!)
  ElMessage.success('凭证已冲销')
  await load(pageNum.value)
}

const doVoid = rowLocked<any>('voucher-void', doVoidRaw)

onMounted(() => load())
</script>

<style scoped>
</style>
