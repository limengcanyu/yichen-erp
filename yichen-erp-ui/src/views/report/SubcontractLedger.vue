<template>
  <el-card>
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <!-- 单据台账 -->
      <el-tab-pane label="单据台账" name="ledger">
        <div class="toolbar">
          <el-input v-model="ledgerQuery.keyword" placeholder="单号 / 备注" clearable style="width: 170px"
            @keyup.enter="loadLedger(1)" @clear="loadLedger(1)" />
          <el-select v-model="ledgerQuery.supplierId" clearable filterable placeholder="全部供应商"
            style="width: 200px" @change="loadLedger(1)">
            <el-option v-for="s in suppliers" :key="s.id" :label="s.name!" :value="s.id!" />
          </el-select>
          <el-select v-model="ledgerQuery.status" clearable placeholder="全部状态" style="width: 130px"
            @change="loadLedger(1)">
            <el-option v-for="s in statusOptions" :key="s.value" :label="s.label" :value="s.value" />
          </el-select>
          <el-date-picker v-model="ledgerRange" type="daterange" value-format="YYYY-MM-DD"
            start-placeholder="委外开始" end-placeholder="委外结束" style="width: 240px"
            @change="loadLedger(1)" />
          <el-checkbox v-model="ledgerQuery.onlyOpen" @change="loadLedger(1)">只看在途</el-checkbox>
          <el-checkbox v-model="ledgerQuery.hasOutside" @change="loadLedger(1)">只看还有在外料</el-checkbox>
          <el-button @click="loadLedger(1)">刷新</el-button>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="4">
            <el-card shadow="never"><div class="label">单据数</div>
              <div class="value">{{ summary.docCount || 0 }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">订单 / 已收（数量）</div>
              <div class="value">{{ qty(summary.orderedQty) }} / {{ qty(summary.receivedQty) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">加工费合计</div>
              <div class="value">¥ {{ money(summary.processingTotal) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">已发料 / 已转出 / 已退</div>
              <div class="value">¥ {{ money(summary.issuedAmount) }}</div>
              <div class="sub">转出 ¥ {{ money(summary.receivedComponentAmount) }} ·
                退料 ¥ {{ money(summary.returnedAmount) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">在供应商处</div>
              <div class="value warn">¥ {{ money(summary.outsideAmount) }}</div>
              <div class="sub">其中损耗待处理 ¥ {{ money(summary.lossAmount) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">已关单仍有在外料</div>
              <div class="value" :class="summary.closedWithOutsideCount ? 'danger' : 'ok'">
                {{ summary.closedWithOutsideCount || 0 }} 单</div>
              <div class="sub">这些单的料还没收（退）回来</div></el-card>
          </el-col>
        </el-row>

        <el-table :data="ledgerRows" v-loading="ledgerLoading" border stripe size="small"
          :row-class-name="ledgerRowClass">
          <el-table-column prop="docNo" label="委外单号" width="140" show-overflow-tooltip />
          <el-table-column prop="supplierName" label="供应商" min-width="150" show-overflow-tooltip />
          <el-table-column prop="subcontractDate" label="委外日期" width="106" />
          <el-table-column label="状态" width="86">
            <template #default="{ row }">
              <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="订单 / 已收 / 待收" width="150" align="right">
            <template #default="{ row }">
              {{ qty(row.orderedQty) }} / {{ qty(row.receivedQty) }}
              <span :class="{ danger: Number(row.pendingQty) > 0 }">/ {{ qty(row.pendingQty) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="加工费" width="104" align="right">
            <template #default="{ row }">¥ {{ money(row.totalProcessingAmount) }}</template>
          </el-table-column>
          <el-table-column label="已发料" width="104" align="right">
            <template #default="{ row }">¥ {{ money(row.issuedAmount) }}</template>
          </el-table-column>
          <el-table-column label="已转出/已退" width="118" align="right">
            <template #default="{ row }">
              ¥ {{ money(row.receivedComponentAmount) }} / {{ money(row.returnedAmount) }}
            </template>
          </el-table-column>
          <el-table-column label="在供应商处" width="118" align="right">
            <template #default="{ row }">
              <span :class="{ warn: Number(row.outsideAmount) > 0 }">¥ {{ money(row.outsideAmount) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="已计加工费" width="106" align="right">
            <template #default="{ row }">¥ {{ money(row.accruedProcessingAmount) }}</template>
          </el-table-column>
          <el-table-column prop="lastMoveDate" label="最后变动" width="106" />
          <el-table-column label="在外天数" width="90" align="right">
            <template #default="{ row }">
              <span :class="{ danger: Number(row.daysOutside) > 90 }">{{ row.daysOutside ?? '-' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="标记" width="150">
            <template #default="{ row }">
              <el-tag v-if="row.lossPending" type="warning" size="small" style="margin-right: 4px">损耗待处理</el-tag>
              <el-tag v-if="row.closedWithOutside" type="danger" size="small">已关单仍有在外</el-tag>
              <span v-if="!row.lossPending && !row.closedWithOutside" class="hint">—</span>
            </template>
          </el-table-column>
        </el-table>

        <el-pagination v-model:current-page="ledgerQuery.pageNum" v-model:page-size="ledgerQuery.pageSize"
          :total="ledgerTotal" :page-sizes="[20, 50, 100]" layout="total, sizes, prev, pager, next"
          style="margin-top: 12px" @current-change="loadLedger()" @size-change="loadLedger(1)" />

        <div class="hint footnote">
          本页合计口径：卡片和合计行<b>跟筛选</b>（回答「我看到的这批一共多少」），不是当前页的合计。
          与「在外物资」页的全量对账口径刻意不同。
        </div>
      </el-tab-pane>

      <!-- 在外物资余额 -->
      <el-tab-pane label="在外物资余额" name="outside">
        <div class="toolbar">
          <span class="field-label">截止日期</span>
          <el-date-picker v-model="outsideAsOf" type="date" value-format="YYYY-MM-DD" :disabled-date="futureDate"
            style="width: 150px" @change="loadOutside" />
          <el-button @click="loadOutside">刷新</el-button>
          <span class="hint">按供应商汇总「我发出去还没收（退）回来的料值多少钱」，点一行看具体单据</span>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="4">
            <el-card shadow="never"><div class="label">在外金额（全量）</div>
              <div class="value warn">¥ {{ money(outside.totalOutside) }}</div>
              <div class="sub">{{ outside.docCount || 0 }} 张单</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">1408 委托加工物资</div>
              <div class="value">¥ {{ money(outside.glBalance) }}</div>
              <div class="sub">截至 {{ outsideAsOf }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">差额（总账 − 在外）</div>
              <div class="value" :class="outside.balanced ? 'ok' : 'danger'">
                {{ outside.balanced ? '平' : money(outside.variance) }}</div>
              <div class="sub">{{ outside.balanced ? '与 1408 一致' : '看下方可能原因' }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">供应商数</div>
              <div class="value">{{ (outside.rows || []).length }}</div></el-card>
          </el-col>
        </el-row>

        <el-alert v-if="outside.balanced === false" type="warning" show-icon :closable="false"
          style="margin-bottom: 12px"
          :title="`与 1408 差 ¥ ${money(outside.variance)}（口径：1408 余额 − 全部在外金额，容差 1 分）`">
          <div v-for="(r, i) in outside.reasons || []" :key="i">· {{ r }}</div>
        </el-alert>
        <el-alert v-if="outside.anySubcontract === false" type="info" show-icon :closable="false"
          style="margin-bottom: 12px" title="还没有任何委外单，所以没有在外物资" />

        <el-table :data="outside.rows || []" v-loading="outsideLoading" border stripe size="small"
          @row-click="openLines">
          <el-table-column prop="supplierName" label="供应商" min-width="180" show-overflow-tooltip />
          <el-table-column label="在外金额" width="126" align="right">
            <template #default="{ row }">
              <span class="warn">¥ {{ money(row.outsideAmount) }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="docCount" label="占用单数" width="94" align="right" />
          <el-table-column prop="earliestDate" label="最早委外日" width="112" />
          <el-table-column prop="lastMoveDate" label="最近变动" width="106" />
          <el-table-column label="最长在外天数" width="118" align="right">
            <template #default="{ row }">
              <span :class="{ danger: Number(row.maxDaysOutside) > 90 }">{{ row.maxDaysOutside ?? '-' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="0-30 天" width="110" align="right">
            <template #default="{ row }">¥ {{ money(row.bucket0to30) }}</template>
          </el-table-column>
          <el-table-column label="31-60 天" width="110" align="right">
            <template #default="{ row }">¥ {{ money(row.bucket31to60) }}</template>
          </el-table-column>
          <el-table-column label="61-90 天" width="110" align="right">
            <template #default="{ row }">¥ {{ money(row.bucket61to90) }}</template>
          </el-table-column>
          <el-table-column label="90 天以上" width="114" align="right">
            <template #default="{ row }">
              <span :class="{ danger: Number(row.bucketOver90) > 0 }">¥ {{ money(row.bucketOver90) }}</span>
            </template>
          </el-table-column>
        </el-table>

        <div class="hint footnote">
          账龄按「最后变动日」（最后一次发料/退货/收货）算，不按批次 FIFO——委外单没有「这次收的是哪批料」的事实，
          硬算就是编数。合计与对账用全量，不受供应商筛选影响。
        </div>
      </el-tab-pane>

      <!-- 加工费结算（M62） -->
      <el-tab-pane label="加工费结算" name="settlement">
        <div class="toolbar">
          <el-date-picker v-model="settleAsOf" type="date" value-format="YYYY-MM-DD"
            placeholder="截止日" style="width: 150px" :disabled-date="futureDate"
            @change="loadSettlement" />
          <el-checkbox v-model="settleOnlyUnpaid" @change="loadSettlement">只看未付</el-checkbox>
          <el-button @click="loadSettlement">刷新</el-button>
          <span class="field-label">核销与付款在「财务 → 应付账款」，这里只读</span>
        </div>

        <el-alert v-if="settle.check && settle.check.healthy === false" type="warning" show-icon
          :closable="false" style="margin-bottom: 12px"
          title="账目体检发现单笔异常（合计恒等，问题只在单笔）">
          <div v-if="settle.check.receiptWithoutPayableCount">
            · 有加工费没挂应付 {{ settle.check.receiptWithoutPayableCount }} 单：
            {{ (settle.check.receiptWithoutPayable || []).join('、') }}
          </div>
          <div v-if="settle.check.payableWithoutReceiptCount">
            · 应付找不到收货单 {{ settle.check.payableWithoutReceiptCount }} 张：
            {{ (settle.check.payableWithoutReceipt || []).join('、') }}
          </div>
          <div v-if="settle.check.amountMismatchCount">
            · 应付金额与加工费不等 {{ settle.check.amountMismatchCount }} 单：
            {{ (settle.check.amountMismatch || []).join('、') }}
          </div>
          <div v-if="settle.check.invoicedMismatchCount">
            · 应付已开票额与发票净额不等 {{ settle.check.invoicedMismatchCount }} 单：
            {{ (settle.check.invoicedMismatch || []).join('、') }}
          </div>
        </el-alert>

        <div class="metrics metrics-flex">
          <el-card shadow="never"><div class="label">应计加工费</div>
            <div class="value">¥ {{ money(settle.total?.accruedAmount) }}</div>
            <div class="sub">{{ settle.total?.docCount || 0 }} 张收货单 · {{ settle.total?.supplierCount || 0 }} 个供应商</div></el-card>
          <el-card shadow="never"><div class="label">已开票</div>
            <div class="value">¥ {{ money(settle.total?.invoicedAmount) }}</div>
            <div class="sub">进项票截至 {{ settle.asOf }} 重放</div></el-card>
          <el-card shadow="never"><div class="label">未开票</div>
            <div class="value warn">¥ {{ money(settle.total?.uninvoicedAmount) }}</div>
            <div class="sub">应计 − 已开票</div></el-card>
          <el-card shadow="never"><div class="label">已付</div>
            <div class="value ok">¥ {{ money(settle.total?.settledAmount) }}</div>
            <div class="sub">核销流水重放（含预付冲抵）</div></el-card>
          <el-card shadow="never"><div class="label">未付</div>
            <div class="value warn">¥ {{ money(settle.total?.unpaidAmount) }}</div>
            <div class="sub">其中逾期 ¥ {{ money(settle.total?.overdueAmount) }}</div></el-card>
        </div>

        <el-table :data="settle.rows || []" v-loading="settleLoading" border stripe size="small"
          @row-click="openSettleLines">
          <el-table-column prop="supplierName" label="供应商" min-width="180" show-overflow-tooltip />
          <el-table-column prop="docCount" label="收货单" width="84" align="right" />
          <el-table-column label="应计" width="116" align="right">
            <template #default="{ row }">¥ {{ money(row.accruedAmount) }}</template>
          </el-table-column>
          <el-table-column label="已开票" width="112" align="right">
            <template #default="{ row }">¥ {{ money(row.invoicedAmount) }}</template>
          </el-table-column>
          <el-table-column label="未开票" width="112" align="right">
            <template #default="{ row }">
              <span :class="{ warn: Number(row.uninvoicedAmount) > 0 }">¥ {{ money(row.uninvoicedAmount) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="已付" width="112" align="right">
            <template #default="{ row }">¥ {{ money(row.settledAmount) }}</template>
          </el-table-column>
          <el-table-column label="未付" width="112" align="right">
            <template #default="{ row }">
              <span :class="{ danger: Number(row.unpaidAmount) < 0 }">¥ {{ money(row.unpaidAmount) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="逾期未付" width="116" align="right">
            <template #default="{ row }">
              <span :class="{ danger: Number(row.overdueAmount) > 0 }">¥ {{ money(row.overdueAmount) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="最长逾期" width="94" align="right">
            <template #default="{ row }">
              <span :class="{ danger: Number(row.maxOverdueDays) > 0 }">
                {{ Number(row.maxOverdueDays) > 0 ? `${row.maxOverdueDays} 天` : '—' }}
              </span>
            </template>
          </el-table-column>
          <el-table-column prop="earliestDueDate" label="最早到期" width="106" />
          <el-table-column label="标记" width="130">
            <template #default="{ row }">
              <el-tag v-if="Number(row.problemCount) > 0" type="warning" size="small">
                {{ row.problemCount }} 处待查
              </el-tag>
            </template>
          </el-table-column>
        </el-table>

        <div class="hint footnote">
          应计 = 收货单上的加工费（不含料钱）；已付 = 该应付的核销流水按截止日重放，不读「已核销」当前值；
          已开票 = 进项发票按开票日重放（正常票加、红字减、作废不计），同样不读应付上的「已开票」当前值。
          <b>四个数互不包含</b>：应计 50 / 已开票 20 / 已付 10 / 未付 40 可以同时成立（开了票不等于付了钱）。
          合计跟筛选走（回答「我现在看到的这些一共欠多少」），不跟 2202 总账对——2202 还含采购货款。
          M64 起预付冲抵也进「已付」：钱在「财务 → 预付款」登记时就已付出，冲抵只是从 1123 转到 2202，
          所以本页不单列「已预付」——那会把同一笔钱数两次。
          到期日为空的历史应付按「收货日 + 供应商账期」推算，明细里会标「推算」。
        </div>
      </el-tab-pane>
    </el-tabs>

    <el-drawer v-model="linesVisible" :title="linesTitle" size="60%">
      <el-table :data="lines" v-loading="linesLoading" border stripe size="small">
        <el-table-column prop="docNo" label="委外单号" width="140" show-overflow-tooltip />
        <el-table-column prop="subcontractDate" label="委外日期" width="106" />
        <el-table-column label="状态" width="86">
          <template #default="{ row }">
            <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="已发料" width="106" align="right">
          <template #default="{ row }">¥ {{ money(row.issuedAmount) }}</template>
        </el-table-column>
        <el-table-column label="已转出" width="106" align="right">
          <template #default="{ row }">¥ {{ money(row.receivedComponentAmount) }}</template>
        </el-table-column>
        <el-table-column label="已退料" width="106" align="right">
          <template #default="{ row }">¥ {{ money(row.returnedAmount) }}</template>
        </el-table-column>
        <el-table-column label="在外金额" width="112" align="right">
          <template #default="{ row }">
            <span class="warn">¥ {{ money(row.outsideAmount) }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="lastMoveDate" label="最后变动" width="106" />
        <el-table-column label="在外天数" width="94" align="right">
          <template #default="{ row }">
            <span :class="{ danger: Number(row.daysOutside) > 90 }">{{ row.daysOutside ?? '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="标记" width="120">
          <template #default="{ row }">
            <el-tag v-if="row.closedWithOutside" type="danger" size="small">已关单仍有在外</el-tag>
          </template>
        </el-table-column>
      </el-table>
      <div class="hint" style="margin-top: 10px">
        最多列 200 行，按最后变动日升序（最老的在前）。需要处理请回「采购 → 委外加工」里收货或退料。
      </div>
    </el-drawer>

    <el-drawer v-model="settleLinesVisible" :title="settleLinesTitle" size="64%">
      <el-table :data="settleLines" v-loading="settleLinesLoading" border stripe size="small">
        <el-table-column prop="receiptNo" label="收货单号" width="140" show-overflow-tooltip />
        <el-table-column prop="receiptDate" label="收货日期" width="106" />
        <el-table-column prop="subcontractNo" label="委外单号" width="140" show-overflow-tooltip />
        <el-table-column label="加工费" width="106" align="right">
          <template #default="{ row }">¥ {{ money(row.processingAmount) }}</template>
        </el-table-column>
        <el-table-column prop="payableNo" label="应付单号" width="140" show-overflow-tooltip />
        <el-table-column label="已开票" width="106" align="right">
          <template #default="{ row }">¥ {{ money(row.invoicedAmount) }}</template>
        </el-table-column>
        <el-table-column label="未开票" width="106" align="right">
          <template #default="{ row }">
            <span :class="{ warn: Number(row.uninvoicedAmount) > 0 }">¥ {{ money(row.uninvoicedAmount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="已付" width="106" align="right">
          <template #default="{ row }">¥ {{ money(row.settledAmount) }}</template>
        </el-table-column>
        <el-table-column label="未付" width="106" align="right">
          <template #default="{ row }">
            <span :class="{ danger: Number(row.unpaidAmount) < 0 }">¥ {{ money(row.unpaidAmount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="到期日" width="140">
          <template #default="{ row }">
            {{ row.dueDate || '—' }}
            <el-tag v-if="row.estimatedDue" type="info" size="small">推算</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="逾期" width="84" align="right">
          <template #default="{ row }">
            <span :class="{ danger: Number(row.overdueDays) > 0 }">
              {{ Number(row.overdueDays) > 0 ? `${row.overdueDays} 天` : '—' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="标记" width="150">
          <template #default="{ row }">
            <el-tag v-if="row.missingPayable" type="warning" size="small">没挂应付</el-tag>
            <el-tag v-else-if="row.amountMismatch" type="warning" size="small">金额不等</el-tag>
            <el-tag v-else-if="row.invoicedMismatch" type="warning" size="small">开票额不等</el-tag>
            <el-tag v-else-if="!Number(row.processingAmount)" type="info" size="small">无加工费</el-tag>
          </template>
        </el-table-column>
      </el-table>
      <div class="hint" style="margin-top: 10px">
        按到期日升序（无到期日的排最后）。去「财务 → 应付账款」核销后回到本页刷新即可看到已付变化；
        开票去「财务 → 发票管理」按应付总额开进项票、开错可开红字票，回到本页刷新即可看到未开票变化。
      </div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { supplierApi, type BaseData } from '@/api/base'
import { money, qty } from '@/utils/format'
import {
  subcontractLedgerReport, subcontractOutsideLines, subcontractOutsideReport,
  subcontractSettlementLines, subcontractSettlementReport,
  type SubcontractLedgerRow, type SubcontractLedgerSummary, type SubcontractOutsideLine,
  type SubcontractOutsideResponse, type SubcontractSettlementLine, type SubcontractSettlementResponse
} from '@/api/reportSubcontract'

const activeTab = ref('ledger')

const suppliers = ref<BaseData[]>([])
const statusOptions = [
  { value: 'DRAFT', label: '草稿' },
  { value: 'SUBMITTED', label: '已提交' },
  { value: 'APPROVED', label: '已批准' },
  { value: 'REJECTED', label: '已驳回' },
  { value: 'CLOSED', label: '已关单' }
]

// ---------------- 台账
const ledgerLoading = ref(false)
const ledgerRange = ref<string[]>()
const ledgerQuery = reactive({
  pageNum: 1,
  pageSize: 20,
  keyword: '',
  supplierId: undefined as string | undefined,
  status: undefined as string | undefined,
  onlyOpen: false,
  hasOutside: false
})
const ledgerRows = ref<SubcontractLedgerRow[]>([])
const ledgerTotal = ref(0)
const summary = ref<SubcontractLedgerSummary>({})

// ---------------- 在外物资
const outsideLoading = ref(false)
const outsideAsOf = ref(fmt(new Date()))
const outside = ref<SubcontractOutsideResponse>({})

// ---------------- 加工费结算（M62）
const settleLoading = ref(false)
const settleAsOf = ref(fmt(new Date()))
const settleOnlyUnpaid = ref(false)
const settle = ref<SubcontractSettlementResponse>({})
const settleLinesVisible = ref(false)
const settleLinesLoading = ref(false)
const settleLines = ref<SubcontractSettlementLine[]>([])
const settleLinesSupplier = ref('')

const settleLinesTitle = computed(() => `加工费明细 · ${settleLinesSupplier.value}`)

// ---------------- 下钻
const linesVisible = ref(false)
const linesLoading = ref(false)
const lines = ref<SubcontractOutsideLine[]>([])
const linesSupplier = ref<string>('')

const linesTitle = computed(() => `在外明细 · ${linesSupplier.value}`)

onMounted(async () => {
  await loadSuppliers()
  // 注意：先算好区间再传参，不读 v-model——el-date-picker 挂载会回写一次，把刚设的初值清掉（AGENTS.md 坑 68）
  await loadLedger(1)
})

async function loadSuppliers() {
  try {
    // request 拦截器已解包 body.data，但 makeApi 的返回类型仍是 AxiosResponse，故按 any 取（坑 9）
    const data = (await supplierApi.list({ pageNum: 1, pageSize: 500 })) as any
    suppliers.value = data.records || []
  } catch {
    suppliers.value = []
  }
}

async function loadLedger(page?: number) {
  if (page) {
    ledgerQuery.pageNum = page
  }
  ledgerLoading.value = true
  try {
    const [from, to] = ledgerRange.value && ledgerRange.value.length === 2 ? ledgerRange.value : [undefined, undefined]
    const data = await subcontractLedgerReport({
      pageNum: ledgerQuery.pageNum,
      pageSize: ledgerQuery.pageSize,
      keyword: ledgerQuery.keyword || undefined,
      supplierId: ledgerQuery.supplierId,
      status: ledgerQuery.status,
      from,
      to,
      onlyOpen: ledgerQuery.onlyOpen,
      hasOutside: ledgerQuery.hasOutside
    })
    ledgerRows.value = data.records || []
    ledgerTotal.value = data.total || 0
    summary.value = data.summary || {}
  } finally {
    ledgerLoading.value = false
  }
}

async function loadOutside() {
  outsideLoading.value = true
  try {
    outside.value = await subcontractOutsideReport({ asOf: outsideAsOf.value })
  } finally {
    outsideLoading.value = false
  }
}

async function openLines(row: any) {
  linesSupplier.value = row.supplierName || ''
  linesVisible.value = true
  linesLoading.value = true
  try {
    lines.value = await subcontractOutsideLines({ supplierId: row.supplierId, asOf: outsideAsOf.value })
  } catch {
    lines.value = []
  } finally {
    linesLoading.value = false
  }
}

async function loadSettlement() {
  settleLoading.value = true
  try {
    settle.value = await subcontractSettlementReport({
      asOf: settleAsOf.value || undefined,
      onlyUnpaid: settleOnlyUnpaid.value
    })
  } finally {
    settleLoading.value = false
  }
}

async function openSettleLines(row: any) {
  settleLinesSupplier.value = row.supplierName || ''
  settleLinesVisible.value = true
  settleLinesLoading.value = true
  try {
    settleLines.value = await subcontractSettlementLines({
      supplierId: row.supplierId,
      asOf: settleAsOf.value || undefined
    })
  } catch {
    settleLines.value = []
  } finally {
    settleLinesLoading.value = false
  }
}

function onTabChange(name: string) {
  // 两个非默认 tab 都懒加载：台账是默认页，别为了一个 tab 多打接口
  if (name === 'outside' && !(outside.value.rows || []).length) {
    loadOutside()
  }
  if (name === 'settlement' && !(settle.value.rows || []).length && !settle.value.check) {
    loadSettlement()
  }
}

function futureDate(d: Date) {
  return d.getTime() > Date.now()
}

function ledgerRowClass({ row }: { row: SubcontractLedgerRow }) {
  if (row.closedWithOutside) return 'row-danger'
  if (row.lossPending) return 'row-warn'
  return ''
}

function statusLabel(status?: string) {
  return statusOptions.find((s) => s.value === status)?.label || status || '-'
}

function statusType(status?: string) {
  switch (status) {
    case 'APPROVED': return 'success'
    case 'CLOSED': return 'info'
    case 'REJECTED': return 'danger'
    case 'SUBMITTED': return 'warning'
    default: return ''
  }
}

function fmt(d: Date) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.field-label {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.metrics-flex {
  display: flex;
  gap: 12px;
}
.metrics-flex > * {
  flex: 1;
  min-width: 0;
}
.metrics-flex :deep(.el-card__body) {
  padding: 12px 14px;
}
.metrics {
  margin-bottom: 14px;
}
.metrics .label {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.metrics .value {
  font-size: 18px;
  font-weight: 600;
  margin-top: 4px;
}
.metrics .sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-top: 2px;
}
.value.ok { color: var(--el-color-success); }
.value.warn, .warn { color: var(--el-color-warning); }
.value.danger, .danger { color: var(--el-color-danger); }
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.footnote {
  margin-top: 12px;
  line-height: 1.7;
}
:deep(.row-danger) {
  background: var(--el-color-danger-light-9);
}
:deep(.row-warn) {
  background: var(--el-color-warning-light-9);
}
</style>
