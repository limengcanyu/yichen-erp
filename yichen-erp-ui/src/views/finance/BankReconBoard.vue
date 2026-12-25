<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="accountCode" placeholder="全部账户" clearable style="width: 200px; margin-right: 12px"
        @change="reload">
        <el-option v-for="a in accountOptions" :key="a.code" :label="`${a.code} ${a.name}`" :value="a.code" />
      </el-select>
      <el-select v-model="months" style="width: 130px; margin-right: 12px" @change="reload">
        <el-option v-for="m in MONTH_OPTIONS" :key="m" :label="`近 ${m} 个月`" :value="m" />
      </el-select>
      <el-button @click="reload">刷新</el-button>
      <span class="generated" v-if="matrix?.generatedAt">取数时间 {{ matrix.generatedAt.replace('T', ' ').slice(0, 19) }}</span>
    </div>

    <div class="hint">
      只读看板：矩阵追问「哪个月没对账」，指标卡看「一共挂了多少」，点矩阵里任一已确认的格查出该期间未达账项与账龄。
      账龄基准是<b>该账户最新已确认期间的期末日</b>，不是今天——所以历史月份的数字不会每天漂移。
      指标卡合计<b>跟账户筛选走</b>（只在页面内自证，不与总账对账）。此处一处写动作都没有，勾对与调账仍在「银行对账」页。
    </div>

    <!-- 指标卡 -->
    <el-row :gutter="12" class="stats" v-loading="loading">
      <el-col :span="5">
        <div class="stat">
          <div class="stat-label">当月已对账</div>
          <div class="stat-value">
            {{ summary?.confirmedCurrent ?? 0 }}
            <span class="stat-unit">/ {{ summary?.totalAccounts ?? 0 }} 个账户</span>
          </div>
          <div class="stat-sub">{{ summary?.currentPeriod ?? '' }} 已确认对账单</div>
        </div>
      </el-col>
      <el-col :span="5">
        <div class="stat">
          <div class="stat-label">逾期未对账</div>
          <div class="stat-value" :class="{ warn: (summary?.overdueCells ?? 0) > 0 }">
            {{ summary?.overdueCells ?? 0 }}
            <span class="stat-unit">个月份格</span>
          </div>
          <div class="stat-sub">已结束的月却没有对账单</div>
        </div>
      </el-col>
      <el-col :span="5">
        <div class="stat">
          <div class="stat-label">自平不成立</div>
          <div class="stat-value" :class="{ warn: (summary?.mismatchCells ?? 0) > 0 }">
            {{ summary?.mismatchCells ?? 0 }}
            <span class="stat-unit">个月份格</span>
          </div>
          <div class="stat-sub">期末 ≠ 期初 + 收入 − 支出</div>
        </div>
      </el-col>
      <el-col :span="5">
        <div class="stat">
          <div class="stat-label">未达账项</div>
          <div class="stat-value">
            {{ summary?.openItemCount ?? 0 }}
            <span class="stat-unit">条</span>
          </div>
          <div class="stat-sub">
            企业侧 {{ money(summary?.bookOpenAmount ?? 0) }} / 银行侧 {{ money(summary?.bankOpenAmount ?? 0) }}
          </div>
        </div>
      </el-col>
      <el-col :span="4">
        <div class="stat">
          <div class="stat-label">最老一条</div>
          <div class="stat-value" :class="{ warn: (summary?.oldest?.ageDays ?? 0) > 90 }">
            {{ summary?.oldest?.ageDays ?? 0 }}
            <span class="stat-unit">天</span>
          </div>
          <div class="stat-sub" v-if="summary?.oldest">
            {{ summary.oldest.side === 'BANK' ? '银行侧' : '企业侧' }}
            {{ summary.oldest.docNo }} / {{ money(summary.oldest.amount ?? 0) }}
          </div>
          <div class="stat-sub" v-else>暂无未达</div>
        </div>
      </el-col>
    </el-row>

    <el-alert v-if="matrix?.truncated || summary?.truncated" type="warning" :closable="false" show-icon
      class="trunc"
      title="账户数超过 50 个上限，只统计了前 50 个，请用账户筛选查看其余账户" />

    <!-- 月结对账矩阵 -->
    <el-table :data="matrix?.rows || []" v-loading="loading" border size="small" class="matrix"
      :empty-text="'暂无 1002 银行存款科目'">
      <el-table-column label="账户" min-width="180" fixed show-overflow-tooltip>
        <template #default="{ row }">{{ row.accountCode }} {{ row.accountName }}</template>
      </el-table-column>
      <el-table-column v-for="p in matrix?.periods || []" :key="p" :label="p" width="126" align="center">
        <template #default="{ row }">
          <div class="cell" :class="{ clickable: isConfirmed(cellOf(row, p)) }"
            @click="openItems(row, p)" :title="cellTitle(cellOf(row, p))">
            <el-tag :type="statusTagType(cellOf(row, p)?.status)" size="small" :effect="cellOf(row, p)?.status === 'MISSING' ? 'plain' : 'light'">
              {{ statusText(cellOf(row, p)?.status) }}
            </el-tag>
            <div class="cell-sub" v-if="isConfirmed(cellOf(row, p))">
              {{ money(cellOf(row, p)?.end ?? 0) }}
            </div>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <div class="legend">
      图例：<b>自平</b> 已确认且期末 = 期初 + 收 − 支 ｜ <b>不平</b> 已确认但三者不等
      ｜ <b>草稿</b> 有单未确认 ｜ <b>缺</b> 该月已结束却没单 ｜ <b>当月</b> 当月未结束、还没到对账时间。
      点「自平 / 不平」的格查看该期间未达账项。
    </div>

    <!-- 未达账项明细 -->
    <el-drawer v-model="itemsVisible" :title="itemsTitle" size="82%" @closed="items = null">
      <template v-if="items">
        <el-descriptions :column="4" border size="small">
          <el-descriptions-item label="账户">
            {{ items.accountCode }} {{ items.accountName }}
          </el-descriptions-item>
          <el-descriptions-item label="期间">{{ items.period }}</el-descriptions-item>
          <el-descriptions-item label="账龄基准日">{{ items.asOf }}</el-descriptions-item>
          <el-descriptions-item label="未达起点">{{ items.periodFrom }}</el-descriptions-item>
        </el-descriptions>

        <el-row :gutter="12" class="totals">
          <el-col :span="6">
            <div class="total"><span>企业已收、银行未收</span>{{ money(items.totals?.bookReceiptNotBank ?? 0) }}</div>
          </el-col>
          <el-col :span="6">
            <div class="total"><span>企业已付、银行未付</span>{{ money(items.totals?.bookPaymentNotBank ?? 0) }}</div>
          </el-col>
          <el-col :span="6">
            <div class="total"><span>银行已收、企业未收</span>{{ money(items.totals?.bankReceiptNotBook ?? 0) }}</div>
          </el-col>
          <el-col :span="6">
            <div class="total"><span>银行已付、企业未付</span>{{ money(items.totals?.bankPaymentNotBook ?? 0) }}</div>
          </el-col>
        </el-row>

        <div class="hint">
          四类金额与「银行对账」页的余额调节表必须一致（同一份未达列表算出）。账龄 = 基准日 − 单据日期；
          分档按 0-30 / 31-60 / 61-90 / 90+。<b>可勾对</b>＝相反侧有同方向同额的一条，现在就能去勾对；
          <b>疑似重复</b>＝同侧还有一条同向同额；<b>长期挂账</b>＝超过 90 天。
        </div>

        <el-alert v-if="items.truncated" type="warning" :closable="false" show-icon
          title="未达条数超过 2000 条上限，两侧只展示前 2000 条，四类金额仍按全量计算" />

        <div class="side-title">企业侧未达（凭证里的 1002 分录未勾对）：{{ items.bookItems?.length ?? 0 }} 条</div>
        <el-table :data="items.bookItems || []" border size="small" empty-text="企业侧没有未达项">
          <el-table-column prop="date" label="凭证日期" width="104" />
          <el-table-column prop="docNo" label="凭证号" width="150" show-overflow-tooltip />
          <el-table-column label="分录" width="62" align="center">
            <template #default="{ row }">#{{ row.lineRef }}</template>
          </el-table-column>
          <el-table-column label="方向" width="62" align="center">
            <template #default="{ row }">
              <span :class="row.direction === 'IN' ? 'in' : 'out'">{{ row.direction === 'IN' ? '收' : '支' }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="summary" label="摘要" min-width="180" show-overflow-tooltip />
          <el-table-column label="金额" width="126" align="right">
            <template #default="{ row }">{{ money(row.amount) }}</template>
          </el-table-column>
          <el-table-column label="账龄" width="66" align="center">
            <template #default="{ row }">{{ row.ageDays }} 天</template>
          </el-table-column>
          <el-table-column prop="bucket" label="分档" width="72" align="center" />
          <el-table-column label="标记" width="196">
            <template #default="{ row }"><FlagTags :item="row" /></template>
          </el-table-column>
          <el-table-column label="挂账" width="128" show-overflow-tooltip>
            <template #default="{ row }">
              {{ row.firstSeenPeriod }} 起 {{ row.periodsOutstanding }} 期
            </template>
          </el-table-column>
        </el-table>

        <div class="side-title">银行侧未达（对账单流水未勾对）：{{ items.bankItems?.length ?? 0 }} 条</div>
        <el-table :data="items.bankItems || []" border size="small" empty-text="银行侧没有未达项">
          <el-table-column prop="date" label="交易日期" width="104" />
          <el-table-column prop="docNo" label="对账单号" width="150" show-overflow-tooltip />
          <el-table-column label="序号" width="62" align="center">
            <template #default="{ row }">#{{ row.lineRef }}</template>
          </el-table-column>
          <el-table-column label="方向" width="62" align="center">
            <template #default="{ row }">
              <span :class="row.direction === 'IN' ? 'in' : 'out'">{{ row.direction === 'IN' ? '收' : '支' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="摘要 / 对方" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">
              {{ row.summary }}<span class="sub" v-if="row.counterparty"> / {{ row.counterparty }}</span>
            </template>
          </el-table-column>
          <el-table-column label="金额" width="126" align="right">
            <template #default="{ row }">{{ money(row.amount) }}</template>
          </el-table-column>
          <el-table-column label="账龄" width="66" align="center">
            <template #default="{ row }">{{ row.ageDays }} 天</template>
          </el-table-column>
          <el-table-column prop="bucket" label="分档" width="72" align="center" />
          <el-table-column label="标记" width="196">
            <template #default="{ row }"><FlagTags :item="row" /></template>
          </el-table-column>
          <el-table-column label="挂账" width="128" show-overflow-tooltip>
            <template #default="{ row }">
              {{ row.firstSeenPeriod }} 起 {{ row.periodsOutstanding }} 期
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { ElMessage, ElTag } from 'element-plus'
import { money } from '@/utils/format'
import {
  getBankReconMatrix, getBankReconBoardSummary, getBankReconOpenItems, listBankAccounts,
  type BankMatrixCell, type BankMatrixRow, type BankReconMatrix, type BankReconBoardSummary,
  type BankReconOpenItems, type BankOpenItem
} from '@/api/finance'

const MONTH_OPTIONS = [3, 6, 12, 24]
const STATUS_TEXT: Record<string, string> = {
  OK: '自平', MISMATCH: '不平', DRAFT: '草稿', MISSING: '缺', CURRENT: '当月'
}
type TagType = 'success' | 'warning' | 'info' | 'danger'
const STATUS_TAG: Record<string, TagType> = {
  OK: 'success', MISMATCH: 'warning', DRAFT: 'info', MISSING: 'danger', CURRENT: 'info'
}
const FLAG_TEXT: Record<string, string> = {
  PAIRABLE: '可勾对', SUSPECT_DUPLICATE: '疑似重复', AGED: '长期挂账'
}
const FLAG_TAG: Record<string, TagType> = {
  PAIRABLE: 'success', SUSPECT_DUPLICATE: 'warning', AGED: 'danger'
}

const accountCode = ref<string>('')
const months = ref<number>(6)
const loading = ref(false)
const matrix = ref<BankReconMatrix | null>(null)
const summary = ref<BankReconBoardSummary | null>(null)
const accountOptions = ref<{ code: string; name: string }[]>([])

const itemsVisible = ref(false)
const items = ref<BankReconOpenItems | null>(null)
const itemsTitle = ref('')

const itemsTitleComputed = computed(() => itemsTitle.value)
void itemsTitleComputed

const statusText = (s?: string) => STATUS_TEXT[s || ''] || s || ''
const statusTagType = (s?: string): TagType => STATUS_TAG[s || ''] ?? 'info'
/** 只有已确认的格（自平 / 不平）才能查未达：草稿与缺单都会被后端拒 */
const isConfirmed = (cell?: BankMatrixCell) => cell?.status === 'OK' || cell?.status === 'MISMATCH'

function cellOf(row: BankMatrixRow, period: string): BankMatrixCell | undefined {
  return (row.cells || []).find(c => c.period === period)
}

function cellTitle(cell?: BankMatrixCell): string {
  if (!cell) return ''
  if (cell.status === 'MISSING') return '该月已结束但没有对账单'
  if (cell.status === 'CURRENT') return '当月未结束，还没到对账时间'
  if (cell.status === 'DRAFT') return `草稿 ${cell.statementNo || ''}（未确认，不能查未达）`
  return `${cell.statementNo || ''}：期末 ${money(cell.end ?? 0)}，差异 ${money(cell.selfDiff ?? 0)}，点开看未达`
}

async function load() {
  loading.value = true
  try {
    const [m, s] = await Promise.all([
      getBankReconMatrix({ accountCode: accountCode.value || undefined, months: months.value }),
      getBankReconBoardSummary({ accountCode: accountCode.value || undefined, months: months.value })
    ])
    matrix.value = m
    summary.value = s
  } finally {
    loading.value = false
  }
}

function reload() {
  void load()
}

async function openItems(row: BankMatrixRow, period: string) {
  const cell = cellOf(row, period)
  if (!isConfirmed(cell) || !row.accountCode) return
  itemsTitle.value = `${row.accountCode} ${row.accountName || ''} / ${period} 未达账项`
  try {
    items.value = await getBankReconOpenItems({ accountCode: row.accountCode, period })
    itemsVisible.value = true
  } catch (e: any) {
    ElMessage.error(e?.message || '查询未达账项失败')
  }
}

const FlagTags = {
  props: { item: { type: Object as () => BankOpenItem, required: true } },
  setup(props: { item: BankOpenItem }) {
    return () => {
      const flags = props.item.flags || []
      const nodes = flags.map(f => h(ElTag, {
        type: (FLAG_TAG[f] ?? 'info') as TagType, size: 'small', style: 'margin-right:4px'
      }, () => FLAG_TEXT[f] || f))
      if (props.item.pairWith) {
        nodes.push(h('span', { class: 'pair' }, `↔ ${props.item.pairWith}`))
      }
      return h('div', { class: 'flags' }, nodes)
    }
  }
}

onMounted(async () => {
  try {
    accountOptions.value = await listBankAccounts() as unknown as { code: string; name: string }[]
  } catch {
    accountOptions.value = []
  }
  await load()
})
</script>

<style scoped>
.toolbar { display: flex; align-items: center; margin-bottom: 12px; }
.generated { margin-left: auto; color: var(--el-text-color-secondary); font-size: 12px; }
.hint {
  margin-bottom: 12px; padding: 8px 12px; background: var(--el-fill-color-lighter);
  border-radius: 4px; color: var(--el-text-color-regular); font-size: 12px; line-height: 1.7;
}
.stats { margin-bottom: 12px; }
.stat {
  border: 1px solid var(--el-border-color-light); border-radius: 4px; padding: 10px 12px; height: 84px;
}
.stat-label { font-size: 12px; color: var(--el-text-color-secondary); }
.stat-value { font-size: 22px; font-weight: 600; line-height: 1.5; }
.stat-value.warn { color: var(--el-color-warning); }
.stat-unit { font-size: 12px; font-weight: 400; color: var(--el-text-color-secondary); }
.stat-sub { font-size: 12px; color: var(--el-text-color-secondary); white-space: nowrap;
  overflow: hidden; text-overflow: ellipsis; }
.trunc { margin-bottom: 12px; }
.matrix { margin-bottom: 8px; }
.cell { padding: 2px 0; border-radius: 4px; }
.cell.clickable { cursor: pointer; }
.cell.clickable:hover { background: var(--el-fill-color-light); }
.cell-sub { font-size: 12px; color: var(--el-text-color-secondary); margin-top: 2px; }
.legend { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.8; }
.totals { margin: 12px 0; }
.total {
  border: 1px solid var(--el-border-color-light); border-radius: 4px; padding: 8px 10px;
  display: flex; flex-direction: column; gap: 2px; font-size: 15px; font-weight: 600;
}
.total span { font-size: 12px; font-weight: 400; color: var(--el-text-color-secondary); }
.side-title { margin: 14px 0 8px; font-weight: 600; font-size: 13px; }
.in { color: var(--el-color-success); }
.out { color: var(--el-color-danger); }
.sub { color: var(--el-text-color-secondary); }
.flags { display: flex; flex-wrap: wrap; align-items: center; gap: 2px; }
.pair { font-size: 12px; color: var(--el-text-color-secondary); }
</style>
