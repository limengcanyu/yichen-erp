<template>
  <el-card>
    <div class="toolbar no-print">
      <el-radio-group v-model="type" style="margin-right: 12px" @change="onTypeChange">
        <el-radio-button value="RECEIVABLE">客户对账单</el-radio-button>
        <el-radio-button value="PAYABLE">供应商对账单</el-radio-button>
      </el-radio-group>

      <el-select v-model="partnerId" filterable remote clearable :remote-method="searchPartner"
        :loading="searching" placeholder="输入编码或名称搜索往来单位" style="width: 300px; margin-right: 12px"
        @change="onPartnerChange">
        <el-option v-for="p in partnerOptions" :key="p.id" :label="`${p.code} ${p.name}`" :value="p.id!" />
      </el-select>

      <el-date-picker v-model="range" type="daterange" unlink-panels value-format="YYYY-MM-DD"
        start-placeholder="起始日期" end-placeholder="截止日期" :shortcuts="shortcuts"
        style="width: 260px; margin-right: 12px" @change="load" />

      <el-button type="primary" :disabled="!partnerId" @click="load">查询</el-button>
      <el-button :disabled="!data" @click="doPrint">打印</el-button>
      <span class="generated" v-if="data?.generatedAt">
        取数时间 {{ data.generatedAt.replace('T', ' ').slice(0, 19) }}
      </span>
    </div>

    <div class="hint no-print">
      一份账单只对一个往来单位：<b>期初余额 → 本期逐笔往来 → 期末余额</b>，随后是期末未结清单。
      明细含四类事件：单据发生、金额冲减（退货）、核销（收款/付款）、核销作废。金额一律正数，方向由借贷两列表达。
      期初/期末都是<b>时点值</b>（退货冲减会按发生日倒推），不是今天的余额。
      「差异」正常恒为 0，不为 0 说明有一类调整没留痕或在期外发生——此时页面会显红，别忽略。
    </div>

    <el-empty v-if="!partnerId" description="请先选一个往来单位，再查询它的对账单" :image-size="90" />

    <template v-else-if="data">
      <!-- 抬头（打印时保留） -->
      <div class="sheet-head">
        <div class="sheet-title">{{ type === 'RECEIVABLE' ? '客户往来对账单' : '供应商往来对账单' }}</div>
        <div class="sheet-sub">
          对账期间：{{ data.from }} 至 {{ data.to }} ｜ 制单时间：{{ fmtTime(data.generatedAt) }}
        </div>
        <el-descriptions :column="3" border size="small" class="head-info">
          <el-descriptions-item label="单位名称">{{ data.partner?.name || '（主数据已删除）' }}</el-descriptions-item>
          <el-descriptions-item label="单位编码">{{ data.partner?.code || '-' }}</el-descriptions-item>
          <el-descriptions-item label="账期">
            {{ data.partner?.creditDays != null ? data.partner.creditDays + ' 天' : '未设置' }}
          </el-descriptions-item>
          <el-descriptions-item label="联系人">{{ data.partner?.contact || '-' }}</el-descriptions-item>
          <el-descriptions-item label="电话">{{ data.partner?.phone || '-' }}</el-descriptions-item>
          <el-descriptions-item label="邮箱">{{ data.partner?.email || '-' }}</el-descriptions-item>
          <el-descriptions-item label="地址" :span="3">{{ data.partner?.address || '-' }}</el-descriptions-item>
        </el-descriptions>
      </div>

      <!-- 恒等式不成立：绝不抹平，直接显红 -->
      <el-alert v-if="diffNonZero" type="error" :closable="false" show-icon class="no-print"
        :title="`恒等式不成立：期末余额与按时点重放的账面余额相差 ${money(data.diff)}`"
        description="说明有一类调整没有留痕（V79 之前的历史退货），或核销/作废的日期落在期间之外。请到应收/应付与核销页面核对后再出账。" />

      <el-alert v-if="data.approximateAdjust" type="warning" :closable="false" show-icon class="no-print"
        title="本期发生额是净额口径"
        description="该往来单位存在「V79 之前被退货冲减、但没有冲减流水」的历史单据。这些单据的发生额显示为冲减后的净额，明细里不会单独出现那行冲减，因此与客户手上的原始单据金额可能差这笔冲减。金额与余额本身是准的。" />

      <el-alert v-if="data.truncated" type="warning" :closable="false" show-icon class="no-print"
        title="明细或未结清单超过上限已截断，但合计与期末余额仍按全量计算" />

      <!-- 汇总条 -->
      <el-row :gutter="12" class="stats">
        <el-col :span="6">
          <div class="stat">
            <div class="stat-label">期初余额</div>
            <div class="stat-value">{{ money(data.beginBalance) }}</div>
            <div class="stat-sub">截至 {{ prevDay(data.from) }}</div>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="stat">
            <div class="stat-label">本期增加</div>
            <div class="stat-value">{{ money(data.periodIncrease) }}</div>
            <div class="stat-sub">
              发生 {{ money(data.periodIncreaseBiz) }}
              <template v-if="num(data.periodIncreaseReverse) > 0">
                ／ 作废回加 {{ money(data.periodIncreaseReverse) }}
              </template>
            </div>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="stat">
            <div class="stat-label">本期减少</div>
            <div class="stat-value">{{ money(data.periodDecrease) }}</div>
            <div class="stat-sub">
              冲减 {{ money(data.periodDecreaseAdjust) }} ／ 核销 {{ money(data.periodDecreaseSettle) }}
            </div>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="stat">
            <div class="stat-label">期末余额</div>
            <div class="stat-value" :class="{ warn: diffNonZero }">{{ money(data.endBalance) }}</div>
            <div class="stat-sub">
              差异 {{ money(data.diff) }} ｜ 逾期 {{ money(data.overdueAmount) }}
              <template v-if="num(data.overdueCount) > 0">（{{ data.overdueCount }} 笔）</template>
            </div>
          </div>
        </el-col>
      </el-row>

      <!-- 明细：期初一行 + 本期逐笔 + 期末一行，客户能顺着核 -->
      <div class="section-title">一、本期往来明细</div>
      <el-table :data="data.lines || []" border size="small" class="print-table" v-loading="loading"
        :empty-text="'本期没有发生额（只有期初余额）'">
        <el-table-column prop="date" label="日期" width="108" />
        <el-table-column label="类型" width="112">
          <template #default="{ row }">
            <el-tag :type="kindTag(row.kind)" size="small" effect="light">{{ kindText(row.kind) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="单据类型" width="104" show-overflow-tooltip>
          <template #default="{ row }">{{ row.bizTypeName || bizLabel(row.bizType) || '-' }}</template>
        </el-table-column>
        <el-table-column prop="docNo" label="账面单号" width="140" show-overflow-tooltip />
        <el-table-column prop="bizNo" label="业务单号" width="140" show-overflow-tooltip />
        <el-table-column prop="dueDate" label="到期日" width="112" />
        <el-table-column label="借方" width="116" align="right">
          <template #header>
            借方<span class="col-note">{{ isReceivable ? '增加' : '减少' }}</span>
          </template>
          <template #default="{ row }">
            <span :class="{ zero: !num(row.debit) }">{{ money(row.debit) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="贷方" width="116" align="right">
          <template #header>
            贷方<span class="col-note">{{ isReceivable ? '减少' : '增加' }}</span>
          </template>
          <template #default="{ row }">
            <span :class="{ zero: !num(row.credit) }">{{ money(row.credit) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="余额" width="124" align="right">
          <template #default="{ row }">{{ money(row.balance) }}</template>
        </el-table-column>
        <el-table-column prop="remark" label="摘要" min-width="180" show-overflow-tooltip />
      </el-table>

      <!-- 期初/期末两行不放进明细表：append 行会和排序打架，改成表下一行小计 -->
      <div class="subtotal">
        <span>期初余额 <b>{{ money(data.beginBalance) }}</b></span>
        <span>本期增加 <b>{{ money(data.periodIncrease) }}</b></span>
        <span>本期减少 <b>{{ money(data.periodDecrease) }}</b></span>
        <span>期末余额 <b>{{ money(data.endBalance) }}</b></span>
      </div>

      <div class="section-title">二、期末未结清单（截至 {{ data.to }}）</div>
      <el-table :data="data.openItems || []" border size="small" class="print-table"
        :empty-text="'期末没有未结清的单据（余额为 0）'">
        <el-table-column prop="docNo" label="账面单号" min-width="140" show-overflow-tooltip />
        <el-table-column label="单据类型" width="104" show-overflow-tooltip>
          <template #default="{ row }">{{ row.bizTypeName || bizLabel(row.bizType) || '-' }}</template>
        </el-table-column>
        <el-table-column prop="bizNo" label="业务单号" min-width="150" show-overflow-tooltip />
        <el-table-column prop="bizDate" label="业务日期" width="108" />
        <el-table-column prop="dueDate" label="到期日" width="112" />
        <el-table-column label="原金额" width="116" align="right">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="已核销" width="116" align="right">
          <template #default="{ row }">{{ money(row.settled) }}</template>
        </el-table-column>
        <el-table-column label="未结" width="116" align="right">
          <template #default="{ row }"><b>{{ money(row.outstanding) }}</b></template>
        </el-table-column>
        <el-table-column label="逾期" width="90" align="right">
          <template #default="{ row }">
            <span :class="{ warn: num(row.overdueDays) > 0 }">
              {{ num(row.overdueDays) > 0 ? num(row.overdueDays) + ' 天' : '-' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="bucket" label="账龄档" width="88" />
      </el-table>

      <div class="subtotal">
        <span>未结合计 <b>{{ money(data.openTotal) }}</b></span>
        <span>其中逾期 <b>{{ money(data.overdueAmount) }}</b></span>
        <span>最老逾期 <b>{{ num(data.oldestOverdueDays) }} 天</b></span>
        <span v-if="data.maxBucket">最大账龄档 <b>{{ data.maxBucket }}</b></span>
      </div>

      <div class="sign">
        <span>本单位盖章：____________________</span>
        <span>对账确认（对方盖章）：____________________</span>
        <span>日期：____________________</span>
      </div>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getArapStatement,
  searchArapPartners,
  type ArapStatement,
  type ArapStatementPartner
} from '@/api/finance'
import { bizTypeLabel, ensureBizTypes } from '@/utils/voucher'

/** 日期一律用 'YYYY-MM-DD' 字符串：跨时区 new Date('2026-12-01') 会被当成 UTC 零点（M83 刻意不用 Date 对象） */
const type = ref<'RECEIVABLE' | 'PAYABLE'>('RECEIVABLE')
const partnerId = ref<string | undefined>(undefined)
const partnerOptions = ref<ArapStatementPartner[]>([])
const searching = ref(false)
const range = ref<[string, string] | null>(defaultRange())
const data = ref<ArapStatement | null>(null)
const loading = ref(false)

const isReceivable = computed(() => type.value === 'RECEIVABLE')
const diffNonZero = computed(() => Math.abs(num(data.value?.diff)) >= 0.005)

const shortcuts = [
  { text: '本月', value: () => defaultRange() },
  { text: '上月', value: () => lastMonthRange() },
  { text: '近三个月', value: () => [addMonths(today(), -2, true), today()] as [string, string] }
]

onMounted(() => {
  // 单据类型中文名由后端字典灌入；灌不到也不影响账单，只是标签退化成原始码
  ensureBizTypes().catch(() => undefined)
})

function today(): string {
  const d = new Date()
  return ymd(d)
}

function ymd(d: Date): string {
  const m = `${d.getMonth() + 1}`.padStart(2, '0')
  const day = `${d.getDate()}`.padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

/** 本月 1 日 ~ 今天 */
function defaultRange(): [string, string] {
  const d = new Date()
  return [ymd(new Date(d.getFullYear(), d.getMonth(), 1)), ymd(d)]
}

function lastMonthRange(): [string, string] {
  const d = new Date()
  return [ymd(new Date(d.getFullYear(), d.getMonth() - 1, 1)),
    ymd(new Date(d.getFullYear(), d.getMonth(), 0))]
}

function addMonths(base: string, months: number, firstDay = false): string {
  const [y, m] = base.split('-').map(Number)
  const d = new Date(y, m - 1 + months, firstDay ? 1 : 1)
  return ymd(d)
}

function prevDay(date?: string): string {
  if (!date) return '-'
  const [y, m, d] = date.split('-').map(Number)
  const prev = new Date(y, m - 1, d - 1)
  return ymd(prev)
}

function fmtTime(v?: string): string {
  return v ? v.replace('T', ' ').slice(0, 19) : '-'
}

function num(v?: number | null): number {
  return v == null ? 0 : Number(v)
}

function money(v?: number | null): string {
  return num(v).toFixed(2)
}

function bizLabel(code?: string): string {
  return code ? bizTypeLabel(code) : ''
}

function kindText(kind?: string): string {
  switch (kind) {
    case 'BIZ': return '单据发生'
    case 'ADJUST': return '金额冲减'
    case 'SETTLE': return '核销'
    case 'REVERSE': return '核销作废'
    default: return kind || '-'
  }
}

function kindTag(kind?: string): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  switch (kind) {
    case 'BIZ': return 'primary'
    case 'ADJUST': return 'warning'
    case 'SETTLE': return 'success'
    case 'REVERSE': return 'danger'
    default: return 'info'
  }
}

function onTypeChange() {
  // 类型一换，往来单位必须重选：客户 id 与供应商 id 是两套主数据
  partnerId.value = undefined
  partnerOptions.value = []
  data.value = null
}

function onPartnerChange() {
  if (partnerId.value) load()
}

async function searchPartner(keyword: string) {
  const kw = (keyword || '').trim()
  if (!kw) {
    partnerOptions.value = []
    return
  }
  searching.value = true
  try {
    partnerOptions.value = await searchArapPartners({ type: type.value, keyword: kw })
  } catch {
    partnerOptions.value = []
  } finally {
    searching.value = false
  }
}

async function load() {
  if (!partnerId.value || !range.value || range.value.length !== 2) return
  loading.value = true
  try {
    data.value = await getArapStatement({
      type: type.value,
      partnerId: partnerId.value,
      from: range.value[0],
      to: range.value[1]
    })
  } catch (e: any) {
    data.value = null
    ElMessage.error(e?.message || '查询失败')
  } finally {
    loading.value = false
  }
}

function doPrint() {
  if (!data.value) return
  // 打印样式在 styles/print.css：隐藏侧栏/顶栏/工具栏，表格表头逐页重复
  window.print()
}
</script>

<style scoped>
.toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 10px; }
.generated { color: var(--el-text-color-secondary); font-size: 12px; margin-left: auto; }
.hint {
  background: var(--el-fill-color-lighter);
  border-radius: 6px;
  padding: 8px 12px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--el-text-color-regular);
  margin-bottom: 12px;
}
.sheet-head { margin-bottom: 12px; }
.sheet-title { font-size: 18px; font-weight: 600; text-align: center; margin-bottom: 4px; }
.sheet-sub { font-size: 12px; text-align: center; color: var(--el-text-color-secondary); margin-bottom: 10px; }
.head-info { margin-bottom: 10px; }
.stats { margin-bottom: 14px; }
.stat {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  padding: 10px 14px;
  height: 100%;
}
.stat-label { font-size: 12px; color: var(--el-text-color-secondary); }
.stat-value { font-size: 20px; font-weight: 600; margin: 4px 0; color: var(--el-text-color-primary); }
.stat-value.warn { color: var(--el-color-danger); }
.stat-sub { font-size: 12px; color: var(--el-text-color-secondary); }
.section-title {
  font-size: 13px;
  font-weight: 600;
  margin: 16px 0 8px;
  padding-left: 8px;
  border-left: 3px solid var(--el-color-primary);
}
.col-note { font-weight: 400; font-size: 11px; color: var(--el-text-color-secondary); margin-left: 4px; }
.zero { color: var(--el-text-color-placeholder); }
.warn { color: var(--el-color-danger); }
.subtotal {
  display: flex;
  gap: 24px;
  justify-content: flex-end;
  padding: 8px 12px;
  font-size: 13px;
  background: var(--el-fill-color-lighter);
  border-radius: 0 0 6px 6px;
}
.sign {
  display: flex;
  justify-content: space-between;
  margin-top: 28px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}
</style>
