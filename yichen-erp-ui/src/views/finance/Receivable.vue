<template>
  <el-card>
    <div class="toolbar">
      <el-input v-model="keyword" placeholder="搜索应收单号/来源单号..." clearable style="width: 240px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px; margin-right: 12px" @change="load(1)">
        <el-option label="未核销" value="OPEN" />
        <el-option label="部分核销" value="PARTIAL" />
        <el-option label="已结清" value="SETTLED" />
      </el-select>
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('fin:settle')" :loading="backfilling" @click="doBackfill">历史补账</el-button>
      <!-- M85 待跟进：承诺违约 / 承诺即将到期 / 逾期从未催收，数字取 total 不是 rows.length -->
      <el-button v-if="hasPerm('fin:receivable')" :loading="followLoading" @click="openFollowUp">
        待跟进
        <span v-if="followCount > 0" class="follow-badge">{{ followCount }}</span>
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="应收单号" min-width="140" />
      <el-table-column prop="bizNo" label="来源出库单" min-width="140" />
      <el-table-column label="客户" min-width="136">
        <template #default="{ row }">{{ customerMap[row.customerId] || row.customerId }}</template>
      </el-table-column>
      <!-- M84 业务员：建单时的快照，改客户归属或换签单人都不会改这里 -->
      <el-table-column label="业务员" width="82">
        <template #default="{ row }">
          <span v-if="row.salesmanName">{{ row.salesmanName }}</span>
          <span v-else class="muted">未分派</span>
        </template>
      </el-table-column>
      <el-table-column label="应收金额" width="106" align="right">
        <template #default="{ row }">¥ {{ $money(row.amount || 0) }}</template>
      </el-table-column>
      <el-table-column label="已核销" width="96" align="right">
        <template #default="{ row }">¥ {{ $money(row.settledAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="已开票" width="90" align="right">
        <template #default="{ row }">¥ {{ $money(row.invoicedAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="未结金额" width="106" align="right">
        <template #default="{ row }">
          <span class="due">¥ {{ $money((Number(row.amount || 0) - Number(row.settledAmount || 0))) }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="dueDate" label="到期日" width="104" />
      <el-table-column label="状态" width="96">
        <template #default="{ row }">
          <el-tag :type="row.status === 'SETTLED' ? 'success' : row.status === 'PARTIAL' ? 'warning' : 'info'">
            {{ STATUS[row.status] || row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <!-- M85 催收概况：一眼看出哪笔催过、客户答应过什么。状态是算出来的，承诺日收到钱会自己变 -->
      <el-table-column label="催收" width="126">
        <template #default="{ row }">
          <el-tag v-if="row.promiseStatus && row.promiseStatus !== 'NONE'"
            :type="promiseTag(row).type" size="small" effect="light">
            {{ promiseTag(row).text }}
          </el-tag>
          <span v-else-if="row.collectCount" class="muted">已催 {{ row.collectCount }} 次</span>
          <span v-else class="date-fallback">从未催收</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="240" fixed="right">
        <template #default="{ row }">
          <el-button v-if="hasPerm('fin:settle') && row.status !== 'SETTLED'" link type="primary" @click="openSettle(row)">收款核销</el-button>
          <el-button link @click="openHistory(row)">核销记录</el-button>
          <el-button v-if="hasPerm('fin:receivable')" link type="primary" @click="openCollection(row)">催收</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total"
      :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <el-dialog v-model="settleVisible" title="收款核销" width="460px">
      <el-form :model="form" label-width="90px">
        <el-form-item label="应收单号">{{ current?.docNo }}</el-form-item>
        <el-form-item label="未结金额">¥ {{ $money(remaining) }}</el-form-item>
        <el-form-item label="本次收款" required>
          <el-input-number v-model="form.amount" :min="0.01" :precision="2" :max="remaining > 0 ? remaining : undefined" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="收款日期">
          <el-date-picker v-model="form.settleDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="方式">
          <el-select v-model="form.method" style="width: 100%">
            <el-option label="现金" value="CASH" />
            <el-option label="银行" value="BANK" />
            <el-option label="其他" value="OTHER" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="form.remark" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <div class="hint">核销日期决定凭证日期；落在已关账期间会被拒绝，请先反关账或改核销日期。</div>
      <template #footer>
        <el-button @click="settleVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveSettle">确认核销</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="historyVisible" :title="`核销记录 - ${current?.docNo}`" size="830px">
      <el-table :data="history" border size="small">
        <el-table-column prop="docNo" label="核销单号" width="130" />
        <el-table-column prop="settleDate" label="日期" width="105" />
        <el-table-column label="金额" width="100" align="right">
          <template #default="{ row }">¥ {{ $money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="方式" width="60">
          <template #default="{ row }">{{ METHOD[row.method] || row.method }}</template>
        </el-table-column>
        <el-table-column label="状态" width="85">
          <template #default="{ row }">
            <el-tag v-if="row.status === 'REVERSED'" type="info" size="small">已作废</el-tag>
            <el-tag v-else type="success" size="small">正常</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="凭证号" width="130">
          <template #default="{ row }">
            <span v-if="row.voucherDocNo">{{ row.voucherDocNo }}</span>
            <el-tag v-else type="danger" size="small">未记账</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="红冲凭证" width="130">
          <template #default="{ row }">
            <span v-if="row.reversalDocNo">{{ row.reversalDocNo }}</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="70">
          <template #default="{ row }">
            <el-button
              v-if="hasPerm('fin:settle') && row.status !== 'REVERSED'"
              link type="danger" @click="doReverse(row)">作废</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="hint">作废会生成一张红字冲销凭证（落在今天），并把该笔已核销金额退回本单；原凭证保持不动，不可撤销。</div>
    </el-drawer>

    <!-- M85 催收抽屉：承诺摘要条 + 新增表单 + 历史记录 -->
    <el-drawer v-model="collectVisible" :title="`催收记录 - ${current?.docNo}`" size="900px">
      <div class="collect-meta">
        <span>客户：{{ current?.customerId ? (customerMap[current.customerId] || current.customerId) : '—' }}</span>
        <span>未结：<b class="due">¥ {{ $money(remaining) }}</b></span>
        <span>到期日：{{ current?.dueDate || '—' }}</span>
      </div>

      <!-- 当前承诺摘要条：只看最新一条带承诺的记录 -->
      <div v-if="currentPromise" class="promise-bar" :class="'promise-' + (currentPromise.promiseStatus || '').toLowerCase()">
        <b>{{ promiseTag(currentPromise).text }}</b>
        <span>客户承诺 {{ currentPromise.promiseDate }} 付 ¥ {{ $money(currentPromise.promiseAmount || 0) }}</span>
        <span class="muted">（{{ currentPromise.collectDate }} 催收）</span>
      </div>

      <el-form :model="cForm" label-width="86px" class="collect-form">
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="催收日期" required>
              <el-date-picker v-model="cForm.collectDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="方式" required>
              <el-select v-model="cForm.method" style="width: 100%">
                <el-option v-for="m in METHODS" :key="m.value" :label="m.label" :value="m.value" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="对方联系人">
              <el-input v-model="cForm.contact" placeholder="客户方接电话的人" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="沟通内容">
          <el-input v-model="cForm.content" type="textarea" :rows="2" maxlength="500" show-word-limit
            placeholder="客户怎么说的、什么时候能付" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="承诺付款日">
              <el-date-picker v-model="cForm.promiseDate" type="date" value-format="YYYY-MM-DD" clearable style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="承诺金额">
              <el-input-number v-model="cForm.promiseAmount" :min="0.01" :precision="2" :controls="false"
                style="width: 100%" placeholder="留空表示没承诺" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="下次跟进">
              <el-date-picker v-model="cForm.nextFollowDate" type="date" value-format="YYYY-MM-DD" clearable style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <div class="hint form-hint">
          承诺的两个字段要么都填、要么都不填；金额不能超过<b>催收日期当天</b>的未结额（今天未结 ¥ {{ $money(remaining) }}）。
          日期可以填今天之前的——上周的电话今天补录，是正常操作。
        </div>
        <el-form-item>
          <el-button type="primary" :loading="cSaving" @click="saveCollection">保存催收记录</el-button>
        </el-form-item>
      </el-form>

      <el-table :data="collectLogs" border size="small" v-loading="cLoading">
        <el-table-column prop="collectDate" label="日期" width="110" />
        <el-table-column label="方式" width="60">
          <template #default="{ row }">{{ row.methodLabel || row.method }}</template>
        </el-table-column>
        <el-table-column prop="contact" label="联系人" width="78" show-overflow-tooltip />
        <el-table-column prop="content" label="沟通内容" min-width="130" show-overflow-tooltip />
        <el-table-column prop="promiseDate" label="承诺日" width="110">
          <template #default="{ row }">{{ row.promiseDate || '—' }}</template>
        </el-table-column>
        <el-table-column label="承诺额" width="86" align="right">
          <template #default="{ row }">
            <span v-if="row.promiseAmount">¥ {{ $money(row.promiseAmount) }}</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="承诺状态" width="84">
          <template #default="{ row }">
            <el-tag v-if="row.promiseStatus && row.promiseStatus !== 'NONE'"
              :type="promiseTag(row).type" size="small" effect="light">{{ promiseTag(row).short }}</el-tag>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column prop="collectorName" label="催收人" width="74" />
        <el-table-column label="操作" width="110">
          <template #default="{ row }">
            <el-button link @click="openEditLog(row)">改</el-button>
            <el-button v-if="!row.promiseAmount" link type="danger" @click="doDeleteLog(row)">删</el-button>
          </template>
        </el-table-column>
        <template #empty><span class="muted">还没有催收记录</span></template>
      </el-table>
      <div class="hint">
        承诺状态不落库，每次打开按核销流水现算：承诺日收到钱就是「已兑现」，那笔收款作废了会自己退回「已违约」。
        含承诺的记录不能删除（销售违约清单靠它工作），要说明变更请再记一条。
      </div>
    </el-drawer>

    <!-- 改描述性字段：日期/方式/承诺是事实，这里改不了 -->
    <el-dialog v-model="editVisible" title="修改催收记录" width="520px">
      <el-form :model="editForm" label-width="86px">
        <el-form-item label="对方联系人"><el-input v-model="editForm.contact" /></el-form-item>
        <el-form-item label="沟通内容">
          <el-input v-model="editForm.content" type="textarea" :rows="3" maxlength="500" show-word-limit />
        </el-form-item>
        <el-form-item label="下次跟进">
          <el-date-picker v-model="editForm.nextFollowDate" type="date" value-format="YYYY-MM-DD" clearable style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="editForm.remark" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <div class="hint">催收日期、方式与承诺内容不允许修改——它们是事实；客户改口就再记一条。</div>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="cSaving" @click="saveEditLog">保存</el-button>
      </template>
    </el-dialog>

    <!-- 待跟进清单：承诺违约 → 即将到期 → 逾期从未催收 -->
    <el-dialog v-model="followVisible" title="待跟进" width="940px">
      <div class="follow-summary">
        <el-tag type="danger" effect="plain">违约 {{ follow?.brokenCount || 0 }}</el-tag>
        <el-tag type="warning" effect="plain">7 天内到期 {{ follow?.dueSoonCount || 0 }}</el-tag>
        <el-tag type="info" effect="plain">从未催收 {{ follow?.neverCount || 0 }}</el-tag>
        <span v-if="follow?.truncated" class="muted">（列表已截断，共 {{ follow?.total }} 条）</span>
      </div>
      <el-table :data="follow?.rows || []" border size="small" v-loading="followLoading" max-height="460">
        <el-table-column label="类型" width="76">
          <template #default="{ row }">
            <el-tag :type="kindTag(row.kind).type" size="small" effect="dark">{{ kindTag(row.kind).text }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="docNo" label="应收单号" width="150" show-overflow-tooltip />
        <el-table-column prop="customerName" label="客户" width="130" show-overflow-tooltip />
        <el-table-column label="未结" width="96" align="right">
          <template #default="{ row }">¥ {{ $money(row.outstanding || 0) }}</template>
        </el-table-column>
        <el-table-column label="到期 / 逾期" width="104">
          <template #default="{ row }">
            <div>{{ row.dueDate || '—' }}</div>
            <div v-if="row.overdueDays > 0" class="overdue">逾期 {{ row.overdueDays }} 天</div>
          </template>
        </el-table-column>
        <el-table-column label="承诺" width="112">
          <template #default="{ row }">
            <template v-if="row.promiseDate">
              <div>{{ row.promiseDate }}</div>
              <div class="muted">¥ {{ $money(row.promiseAmount || 0) }}</div>
            </template>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="最近催收" width="106">
          <template #default="{ row }">
            <span v-if="row.lastCollectDate">{{ row.lastCollectDate }}</span>
            <span v-else class="muted">从未</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="76">
          <template #default="{ row }">
            <el-button link type="primary" @click="gotoCollect(row)">去催收</el-button>
          </template>
        </el-table-column>
        <template #empty><span class="muted">没有需要跟进的应收</span></template>
      </el-table>
      <div class="hint">
        按「承诺违约 → 7 天内到期 → 逾期从未催收」排序。未结额用今天的值（清单回答「现在还有多少钱没收」），
        与账龄表的时点口径刻意不同。
      </div>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { customerApi, type BaseData } from '@/api/base'
import { money } from '@/utils/format'
import {
  listReceivables, settleReceivable, listSettlements, backfillSettlements, reverseSettlement,
  listCollections, createCollection, updateCollection, deleteCollection, collectionFollowUp,
  type ArapRecord, type BackfillResult, type Settlement, type CollectionLog, type CollectionLogRequest,
  type CollectionFollowUpResult, type CollectionFollowUpRow
} from '@/api/finance'

const STATUS: Record<string, string> = { OPEN: '未核销', PARTIAL: '部分核销', SETTLED: '已结清' }
/** 结算方式：M79 起票据走 BILL（收票）、M80 起走 BILL_PAYABLE（我方开票），列表里都要能认出来 */
const METHOD: Record<string, string> = { CASH: '现金', BANK: '银行', OTHER: '其他', PREPAY: '预付', BILL: '票据', BILL_PAYABLE: '应付票据' }
const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<ArapRecord[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const keyword = ref('')
const status = ref('')
const loading = ref(false)
const customers = ref<BaseData[]>([])
const customerMap = computed(() => Object.fromEntries(customers.value.map(c => [c.id!, c.name as string])))

const settleVisible = ref(false)
const saving = ref(false)
const current = ref<ArapRecord | null>(null)
const form = ref<{ amount?: number; settleDate?: string; method: string; remark?: string }>({ method: 'BANK' })
const remaining = computed(() => current.value
  ? Number(current.value.amount || 0) - Number(current.value.settledAmount || 0) : 0)

const historyVisible = ref(false)
const history = ref<Settlement[]>([])
const backfilling = ref(false)

// ---------------- M85 催收 ----------------
/** 催收方式：与后端 CollectionMethod 一一对应（后端给中文名，这里只用于下拉） */
const METHODS = [
  { value: 'PHONE', label: '电话' },
  { value: 'VISIT', label: '上门' },
  { value: 'WECHAT', label: '微信' },
  { value: 'EMAIL', label: '邮件' },
  { value: 'LETTER', label: '函件' },
  { value: 'OTHER', label: '其他' }
]

const collectVisible = ref(false)
const collectLogs = ref<CollectionLog[]>([])
const cLoading = ref(false)
const cSaving = ref(false)
const cForm = ref<CollectionLogRequest>({ receivableId: '', collectDate: todayStr(), method: 'PHONE' })

const editVisible = ref(false)
const editing = ref<CollectionLog | null>(null)
const editForm = ref<{ contact?: string; content?: string; nextFollowDate?: string; remark?: string }>({})

const followVisible = ref(false)
const followLoading = ref(false)
const follow = ref<CollectionFollowUpResult | null>(null)
const followCount = ref(0)

/** 当前承诺 = 最新一条带承诺的记录（后端已按日期倒序返回，第一条即最新） */
const currentPromise = computed(() => collectLogs.value.find(l => !!l.promiseAmount) || null)

function todayStr() {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

/** 承诺状态 → 标签。文案带天数，因为「已兑现」和「还剩 2 天」完全是两种心情 */
function promiseTag(row: { promiseStatus?: string; promiseDays?: number | null }) {
  const d = Number(row.promiseDays ?? 0)
  if (row.promiseStatus === 'KEPT') return { type: 'success' as const, short: '已兑现', text: '已兑现' }
  if (row.promiseStatus === 'PENDING') {
    return d <= 0
      ? { type: 'danger' as const, short: '今天到期', text: '待兑现 · 今天到期' }
      : { type: (d <= 3 ? 'danger' : 'warning') as 'danger' | 'warning', short: `剩 ${d} 天`, text: `待兑现 · 剩 ${d} 天` }
  }
  if (row.promiseStatus === 'BROKEN') {
    return { type: 'danger' as const, short: d > 99 ? '已违约' : `超 ${d} 天`, text: `已违约 · 超 ${d} 天` }
  }
  return { type: 'info' as const, short: '—', text: '—' }
}

function kindTag(kind: string) {
  if (kind === 'BROKEN') return { type: 'danger' as const, text: '已违约' }
  if (kind === 'DUE_SOON') return { type: 'warning' as const, text: '即将到期' }
  return { type: 'info' as const, text: '从未催收' }
}

async function openCollection(row: ArapRecord) {
  current.value = row
  cForm.value = { receivableId: row.id!, collectDate: todayStr(), method: 'PHONE' }
  collectVisible.value = true
  await reloadCollections()
}

async function reloadCollections() {
  if (!current.value?.id) return
  cLoading.value = true
  try {
    collectLogs.value = await listCollections({ receivableId: current.value.id })
  } finally { cLoading.value = false }
}

async function saveCollection() {
  if (cSaving.value) return
  if (!cForm.value.collectDate) { ElMessage.warning('请填写催收日期'); return }
  if (!cForm.value.method) { ElMessage.warning('请选择催收方式'); return }
  const hasDate = !!cForm.value.promiseDate
  const hasAmount = cForm.value.promiseAmount != null
  if (hasDate !== hasAmount) { ElMessage.warning('承诺日期与承诺金额必须同时填写'); return }
  if (hasAmount && Number(cForm.value.promiseAmount) <= 0) { ElMessage.warning('承诺金额必须大于 0'); return }
  cSaving.value = true
  try {
    await createCollection({
      ...cForm.value,
      receivableId: current.value!.id!,
      promiseAmount: hasAmount ? Number(cForm.value.promiseAmount) : undefined,
      promiseDate: hasDate ? cForm.value.promiseDate : undefined
    })
    ElMessage.success('催收记录已保存')
    cForm.value = { receivableId: current.value!.id!, collectDate: todayStr(), method: 'PHONE' }
    await Promise.all([reloadCollections(), load(pageNum.value), loadFollowCount()])
  } catch {
    // 拦截器已经弹了后端提示（承诺超额、已结清等），这里只负责收住 rejection，
    // 否则控制台会多一条 Uncaught (in promise)，表单也不该被清空
  } finally { cSaving.value = false }
}

function openEditLog(row: CollectionLog) {
  editing.value = row
  editForm.value = {
    contact: row.contact, content: row.content,
    nextFollowDate: row.nextFollowDate, remark: row.remark
  }
  editVisible.value = true
}

async function saveEditLog() {
  if (!editing.value?.id) return
  cSaving.value = true
  try {
    await updateCollection(editing.value.id, editForm.value)
    ElMessage.success('已保存')
    editVisible.value = false
    await Promise.all([reloadCollections(), load(pageNum.value), loadFollowCount()])
  } catch {
    // 同上：提示已在拦截器里给过，弹窗保持打开好让用户改
  } finally { cSaving.value = false }
}

async function doDeleteLog(row: CollectionLog) {
  try {
    await ElMessageBox.confirm(`删除 ${row.collectDate} 的这条催收记录？`, '删除催收记录',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch { return }
  try {
    await deleteCollection(row.id!)
  } catch { return }   // 含承诺的记录会被后端挡下，提示已由拦截器给出
  ElMessage.success('已删除')
  await Promise.all([reloadCollections(), load(pageNum.value), loadFollowCount()])
}

/** 工具栏上的「待跟进 N」：只取 total 与三类计数，进页面拉一次 */
async function loadFollowCount() {
  try {
    follow.value = await collectionFollowUp({ limit: 1 })
    followCount.value = follow.value.total
  } catch { /* 拿不到就不显示数字，不该影响台账 */ }
}

async function openFollowUp() {
  followVisible.value = true
  followLoading.value = true
  try {
    follow.value = await collectionFollowUp({ limit: 200 })
    followCount.value = follow.value.total
  } finally { followLoading.value = false }
}

/** 从清单直接跳到该单的催收抽屉 */
async function gotoCollect(row: CollectionFollowUpRow) {
  followVisible.value = false
  // 清单行可能不在当前页（pagesize 只有 20），用清单自带金额兜底，避免抽屉抬头显示「未结 ¥0」
  const target = records.value.find(r => String(r.id) === String(row.receivableId))
    || ({
      id: row.receivableId,
      docNo: row.docNo,
      customerId: row.customerId,
      amount: row.amount,
      settledAmount: Number(row.amount || 0) - Number(row.outstanding || 0),
      dueDate: row.dueDate
    } as unknown as ArapRecord)
  await openCollection(target)
}

/** 历史补账：把「只核销没记账」的老数据补上，幂等可重复点 */
async function doBackfill() {
  backfilling.value = true
  try {
    const r = await backfillSettlements() as unknown as BackfillResult
    const lines = [
      `扫描核销单 ${r.total ?? 0} 条`,
      `本次补账 ${r.posted ?? 0} 条`,
      `已有凭证 ${r.existed ?? 0} 条`,
      `已关账跳过 ${r.skippedPeriodClosed ?? 0} 条`,
      `失败 ${r.failed ?? 0} 条`
    ]
    if (r.messages && r.messages.length) lines.push('', ...r.messages.slice(0, 10))
    ElMessageBox.alert(h('div', lines.map(t => h('div', t))), '历史核销补账结果',
      { type: r.failed ? 'warning' : 'success' })
    await load(pageNum.value)
  } finally { backfilling.value = false }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listReceivables({
      pageNum: pageNum.value, pageSize,
      keyword: keyword.value || undefined, status: status.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally { loading.value = false }
}

function openSettle(row: ArapRecord) {
  current.value = row
  form.value = { amount: Number((Number(row.amount || 0) - Number(row.settledAmount || 0)).toFixed(2)), method: 'BANK' }
  settleVisible.value = true
}

async function saveSettle() {
  if (saving.value) return
  if (!form.value.amount || form.value.amount <= 0) { ElMessage.warning('收款金额必须大于 0'); return }
  saving.value = true
  try {
    await settleReceivable(current.value!.id!, form.value as any)
    ElMessage.success('收款核销成功')
    settleVisible.value = false
    await load(pageNum.value)
  } finally { saving.value = false }
}

async function openHistory(row: ArapRecord) {
  current.value = row
  await reloadHistory()
  historyVisible.value = true
}

async function reloadHistory() {
  history.value = await listSettlements({
    settleType: 'RECEIVE', targetId: current.value!.id!
  }) as any as Settlement[]
}

/** 作废一笔核销：红冲凭证 + 回退已核销金额（不可撤销，二次确认） */
async function doReverse(row: Settlement) {
  try {
    await ElMessageBox.confirm(
      `作废核销单 ${row.docNo}（¥ ${money(row.amount)}）：系统会生成一张红字冲销凭证并把该笔已核销金额退回本单。此操作不可撤销。`,
      '作废核销', { type: 'warning', confirmButtonText: '确认作废', cancelButtonText: '取消' })
  } catch {
    return
  }
  await reverseSettlement(row.id!)
  ElMessage.success('已作废，红冲凭证已生成')
  await Promise.all([reloadHistory(), load(pageNum.value)])
}

onMounted(async () => {
  await Promise.all([
    load(),
    customerApi.list({ pageNum: 1, pageSize: 200 }).then((r: any) => { customers.value = r.records }),
    loadFollowCount()
  ])
})
</script>

<style scoped>
.due { color: #f56c6c; font-weight: 600; }
.hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.6; margin-top: 8px; }
.muted { color: var(--el-text-color-placeholder); }
/* 「未分派 / 未指定」这类占位文案统一用弱色，与真实值区分 */
.date-fallback { color: var(--el-text-color-placeholder); font-size: 12px; }

/* ---- M85 催收 ---- */
.follow-badge {
  display: inline-block; min-width: 18px; height: 18px; line-height: 18px;
  margin-left: 4px; padding: 0 5px; border-radius: 9px;
  background: var(--el-color-danger); color: #fff; font-size: 11px; text-align: center;
}
.collect-meta {
  display: flex; gap: 20px; flex-wrap: wrap;
  padding: 8px 10px; margin-bottom: 10px;
  background: var(--el-fill-color-lighter); border-radius: 4px; font-size: 13px;
}
.promise-bar {
  display: flex; align-items: center; gap: 10px; flex-wrap: wrap;
  padding: 8px 12px; margin-bottom: 12px;
  border-radius: 4px; font-size: 13px; border-left: 3px solid transparent;
}
/* 三态用「底色 + 左边框」表达轻重，不用纯色块压住文字 */
.promise-pending { background: var(--el-color-warning-light-9); border-left-color: var(--el-color-warning); }
.promise-broken { background: var(--el-color-danger-light-9); border-left-color: var(--el-color-danger); }
.promise-kept { background: var(--el-color-success-light-9); border-left-color: var(--el-color-success); }
.collect-form { margin-top: 4px; }
.form-hint { margin: -4px 0 10px 86px; }
.follow-summary { display: flex; align-items: center; gap: 10px; margin-bottom: 10px; font-size: 13px; }
.overdue { color: var(--el-color-danger); font-size: 12px; }
</style>
