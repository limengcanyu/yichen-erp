<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="accountCode" placeholder="全部账户" clearable style="width: 190px; margin-right: 12px"
        @change="load(1)">
        <el-option v-for="a in accounts" :key="a.code" :label="`${a.code} ${a.name}`" :value="a.code" />
      </el-select>
      <el-date-picker v-model="period" type="month" value-format="YYYY-MM" placeholder="全部期间"
        style="width: 150px; margin-right: 12px" @change="load(1)" />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 120px; margin-right: 12px"
        @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已确认" value="CONFIRMED" />
      </el-select>
      <el-input v-model="keyword" placeholder="搜索单号..." clearable style="width: 200px; margin-right: 12px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-button @click="load(1)">搜索</el-button>
      <el-button v-if="hasPerm('fin:bank-recon:create')" type="primary" @click="openCreate">新建对账单</el-button>
    </div>

    <div class="hint">
      一个账户一个月一张对账单，录入银行发来的流水后与「凭证里的 1002 银行存款分录」一对一勾对；
      确认后出余额调节表（四类未达账项）。本页面不生成任何凭证，差异修正走手工凭证。
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="对账单号" width="150" />
      <el-table-column label="账户" min-width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.accountCode }} {{ row.accountName }}</template>
      </el-table-column>
      <el-table-column prop="period" label="期间" width="92" />
      <el-table-column label="期初 / 期末" min-width="170">
        <template #default="{ row }">
          <div>{{ money(row.beginBalance || 0) }}</div>
          <div class="sub">{{ money(row.endBalance || 0) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="收入 / 支出" min-width="170">
        <template #default="{ row }">
          <div class="in">{{ money(row.inTotal || 0) }}</div>
          <div class="sub">{{ money(row.outTotal || 0) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="笔数" width="70" align="center">
        <template #default="{ row }">{{ row.lineCount || 0 }}</template>
      </el-table-column>
      <el-table-column label="余额校验" width="96" align="center">
        <template #default="{ row }">
          <el-tag v-if="row.balanceMismatch" type="warning" size="small">不平</el-tag>
          <span v-else class="ok">平</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="88">
        <template #default="{ row }">
          <el-tag :type="row.status === 'CONFIRMED' ? 'success' : 'info'">
            {{ row.status === 'CONFIRMED' ? '已确认' : '草稿' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="168" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button link type="primary" :disabled="row.status !== 'CONFIRMED'"
            @click="openRecon(row)">调节表</el-button>
          <el-button v-if="hasPerm('fin:bank-recon:create')" link type="danger"
            :disabled="row.status !== 'DRAFT'" @click="removeStatement(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>暂无数据</span>
      </template>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total" :page-size="pageSize"
      :current-page="pageNum" @current-change="load" />

    <!-- 新建对账单 -->
    <el-dialog v-model="createVisible" title="新建对账单" width="560px">
      <el-form :model="form" label-width="90px">
        <el-form-item label="对账账户" required>
          <el-select v-model="form.accountCode" style="width: 100%">
            <el-option v-for="a in accounts" :key="a.code" :label="`${a.code} ${a.name}`" :value="a.code" />
          </el-select>
        </el-form-item>
        <el-form-item label="期间" required>
          <el-date-picker v-model="form.period" type="month" value-format="YYYY-MM" style="width: 100%" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="期初余额" required>
              <el-input-number v-model="form.beginBalance" :controls="false" :precision="2" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="期末余额" required>
              <el-input-number v-model="form.endBalance" :controls="false" :precision="2" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <div class="hint">
        账户与期间建单后不可修改（录错就删单重建）；期初/期末照银行对账单抄，期末与「期初 + 收支合计」不等只提示不拦。
      </div>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveCreate">建单并录入流水</el-button>
      </template>
    </el-dialog>

    <!-- 对账单详情 -->
    <el-drawer v-model="detailVisible" :title="detail?.statement?.docNo || '对账单'" size="78%">
      <template v-if="detail">
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="账户">
            {{ detail.statement.accountCode }} {{ detail.statement.accountName }}
          </el-descriptions-item>
          <el-descriptions-item label="期间">{{ detail.statement.period }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="detail.statement.status === 'CONFIRMED' ? 'success' : 'info'">
              {{ detail.statement.status === 'CONFIRMED' ? '已确认' : '草稿' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="期初余额">{{ money(detail.statement.beginBalance || 0) }}</el-descriptions-item>
          <el-descriptions-item label="期末余额">{{ money(detail.statement.endBalance || 0) }}</el-descriptions-item>
          <el-descriptions-item label="笔数">{{ detail.statement.lineCount || 0 }}</el-descriptions-item>
          <el-descriptions-item label="收入合计">{{ money(detail.statement.inTotal || 0) }}</el-descriptions-item>
          <el-descriptions-item label="支出合计">{{ money(detail.statement.outTotal || 0) }}</el-descriptions-item>
          <el-descriptions-item label="余额校验">
            <el-tag v-if="detail.statement.balanceMismatch" type="warning" size="small">
              期初 + 收支 ≠ 期末
            </el-tag>
            <span v-else class="ok">平</span>
          </el-descriptions-item>
          <el-descriptions-item label="备注" :span="3">{{ detail.statement.remark || '—' }}</el-descriptions-item>
        </el-descriptions>

        <div v-if="detail.statement.status === 'CONFIRMED'" class="hint">
          已于 {{ detail.statement.confirmTime || '—' }} 确认；重开后可继续勾对（重开原因会留痕）。
          <span v-if="detail.statement.reopenReason">
            上次重开：{{ detail.statement.reopenReason }}（{{ detail.statement.reopenTime }}）
          </span>
        </div>

        <div class="actions">
          <template v-if="detail.statement.status === 'DRAFT'">
            <el-button v-if="hasPerm('fin:bank-recon:create')" type="primary" @click="openLine(null)">
              录入流水
            </el-button>
            <el-button v-if="hasPerm('fin:bank-recon:action')" :loading="matching" @click="doAutoMatch">
              自动匹配
            </el-button>
            <el-button v-if="hasPerm('fin:bank-recon:action')" type="success" @click="doConfirm">确认对账</el-button>
          </template>
          <el-button v-else-if="hasPerm('fin:bank-recon:action')" @click="doReopen">重开</el-button>
          <span class="window">匹配窗口（天）：</span>
          <el-input-number v-model="windowDays" :min="0" :max="30" size="small" style="width: 100px" />
          <el-button link type="primary" style="margin-left: 8px" @click="doReconciliation">
            查看余额调节表
          </el-button>
        </div>

        <el-table :data="detail.lines" border size="small" v-loading="lineLoading">
          <el-table-column prop="seq" label="#" width="56" align="center" />
          <el-table-column prop="tradeDate" label="交易日期" width="112" />
          <el-table-column label="摘要" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">
              <div>{{ row.summary || '—' }}</div>
              <div class="sub">{{ row.counterparty || '—' }}<span v-if="row.refNo"> · {{ row.refNo }}</span></div>
            </template>
          </el-table-column>
          <el-table-column label="收入" width="100" align="right">
            <template #default="{ row }"><span class="in">{{ plus(row.inAmount) }}</span></template>
          </el-table-column>
          <el-table-column label="支出" width="100" align="right">
            <template #default="{ row }"><span class="out">{{ plus(row.outAmount) }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="96">
            <template #default="{ row }">
              <el-tag :type="MATCH_TYPE[row.matchStatus] || 'info'" size="small">
                {{ MATCH[row.matchStatus] || row.matchStatus }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="凭证" width="140" show-overflow-tooltip>
            <template #default="{ row }">
              <span v-if="row.matchedVoucherNo">
                {{ row.matchedVoucherNo }}
                <el-tag v-if="row.matchedType === 'AUTO'" size="small" type="success">自动</el-tag>
                <el-tag v-else size="small">手工</el-tag>
              </span>
              <span v-else-if="row.ignoreReason" class="sub">忽略：{{ row.ignoreReason }}</span>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="132" fixed="right">
            <template #default="{ row }">
              <template v-if="detail.statement.status === 'DRAFT'">
                <el-button v-if="row.matchStatus === 'UNMATCHED' && hasPerm('fin:bank-recon:action')"
                  link type="primary" @click="openCandidates(row)">匹配</el-button>
                <el-dropdown v-if="hasPerm('fin:bank-recon:action')" trigger="click"
                  @command="(cmd: string) => lineCmd(row, cmd)">
                  <el-button link type="primary">更多</el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="row.matchStatus === 'MATCHED'" command="unmatch">
                        取消匹配
                      </el-dropdown-item>
                      <el-dropdown-item v-if="row.matchStatus === 'UNMATCHED'" command="ignore">
                        忽略这笔
                      </el-dropdown-item>
                      <el-dropdown-item v-if="row.matchStatus === 'IGNORED'" command="unignore">
                        取消忽略
                      </el-dropdown-item>
                      <el-dropdown-item v-if="row.matchStatus === 'UNMATCHED'" command="edit" divided>
                        编辑
                      </el-dropdown-item>
                      <el-dropdown-item v-if="row.matchStatus === 'UNMATCHED'" command="delete">
                        删除
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </template>
              <span v-else class="sub">已确认</span>
            </template>
          </el-table-column>
          <template #empty>
            <span>还没有流水，点「录入流水」或建单时带入</span>
          </template>
        </el-table>
      </template>
    </el-drawer>

    <!-- 流水行录入 / 编辑 -->
    <el-dialog v-model="lineVisible" :title="editingLineId ? '编辑流水' : '录入流水'" width="560px">
      <el-form :model="lineForm" label-width="90px">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="交易日期" required>
              <el-date-picker v-model="lineForm.tradeDate" type="date" value-format="YYYY-MM-DD"
                style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="余额">
              <el-input-number v-model="lineForm.balance" :controls="false" :precision="2" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="摘要">
          <el-input v-model="lineForm.summary" />
        </el-form-item>
        <el-form-item label="对方户名">
          <el-input v-model="lineForm.counterparty" />
        </el-form-item>
        <el-form-item label="参考号">
          <el-input v-model="lineForm.refNo" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="收入">
              <el-input-number v-model="lineForm.inAmount" :controls="false" :min="0" :precision="2"
                style="width: 100%" @change="clearOut" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="支出">
              <el-input-number v-model="lineForm.outAmount" :controls="false" :min="0" :precision="2"
                style="width: 100%" @change="clearIn" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <div class="hint">收入与支出只能填一个（银行流水方向唯一）；日期必须落在对账期间内。</div>
      <template #footer>
        <el-button @click="lineVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveLine">保存</el-button>
      </template>
    </el-dialog>

    <!-- 手工匹配候选 -->
    <el-dialog v-model="candidateVisible" title="选择对应的凭证分录" width="820px">
      <div class="hint">
        仅列出：窗口 {{ windowDays }} 天内、同方向、金额相等、还没被别的流水匹配的 {{ detail?.statement.accountCode }} 分录。
      </div>
      <el-table :data="candidates" border size="small" highlight-current-row
        @current-change="(row: any) => { pickedLineId = row?.lineId }">
        <el-table-column label="" width="48">
          <template #default="{ row }">
            <el-radio v-model="pickedLineId" :value="row.lineId"><span /></el-radio>
          </template>
        </el-table-column>
        <el-table-column prop="voucherNo" label="凭证号" width="150" />
        <el-table-column prop="voucherDate" label="凭证日期" width="112" />
        <el-table-column prop="summary" label="摘要" min-width="180" show-overflow-tooltip />
        <el-table-column prop="bizNo" label="业务单号" width="140" show-overflow-tooltip />
        <el-table-column label="借方" width="100" align="right">
          <template #default="{ row }">{{ row.debitAmount ? money(row.debitAmount) : '—' }}</template>
        </el-table-column>
        <el-table-column label="贷方" width="100" align="right">
          <template #default="{ row }">{{ row.creditAmount ? money(row.creditAmount) : '—' }}</template>
        </el-table-column>
        <template #empty>
          <span>窗口内没有金额相等、方向一致且未被占用的分录——先核对金额/日期，或把窗口放宽</span>
        </template>
      </el-table>
      <template #footer>
        <el-button @click="candidateVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!pickedLineId" :loading="saving" @click="doMatch">确认匹配</el-button>
      </template>
    </el-dialog>

    <!-- 余额调节表 -->
    <el-drawer v-model="reconVisible" :title="`余额调节表 ${recon?.statementNo || ''}`" size="72%">
      <template v-if="recon">
        <el-alert v-if="recon.balanceMismatch" type="warning" :closable="false" show-icon
          title="对账单自身不平" description="期末 ≠ 期初 + 收入 − 支出，说明流水没录全或期末抄错。" />
        <el-alert v-if="recon.balanced" type="success" :closable="false" show-icon style="margin-top: 8px"
          title="调节后银行余额 = 企业账面余额，本期对账相符" />
        <el-alert v-else type="error" :closable="false" show-icon style="margin-top: 8px"
          :title="`调节后仍有差异 ${money(recon.diff || 0)}`"
          description="差异只可能来自：① 流水没录全（对账单自身不平）；② 企业侧凭证漏记或记错金额；③ 期初余额与总账不一致。" />

        <el-descriptions :column="2" border size="small" style="margin-top: 12px">
          <el-descriptions-item label="对账区间">{{ recon.periodFrom }} ~ {{ recon.periodTo }}</el-descriptions-item>
          <el-descriptions-item label="账户">{{ recon.accountCode }} {{ recon.accountName }}</el-descriptions-item>
          <el-descriptions-item label="① 银行对账单期末余额">{{ money(recon.bankEnd || 0) }}</el-descriptions-item>
          <el-descriptions-item label="企业账面余额（1002 累计）">{{ money(recon.bookBalance || 0) }}</el-descriptions-item>
          <el-descriptions-item label="期初差（企业 − 银行）">{{ money(recon.openingDiff || 0) }}</el-descriptions-item>
          <el-descriptions-item label="调整后银行余额">{{ money(recon.adjustedBank || 0) }}</el-descriptions-item>
          <el-descriptions-item label="银行已收、企业未收">{{ money(recon.bankReceiptNotBook || 0) }}</el-descriptions-item>
          <el-descriptions-item label="银行已付、企业未付">{{ money(recon.bankPaymentNotBook || 0) }}</el-descriptions-item>
          <el-descriptions-item label="企业已收、银行未收">{{ money(recon.bookReceiptNotBank || 0) }}</el-descriptions-item>
          <el-descriptions-item label="企业已付、银行未付">{{ money(recon.bookPaymentNotBank || 0) }}</el-descriptions-item>
          <el-descriptions-item label="差异">
            <span :class="recon.balanced ? 'ok' : 'bad'">{{ money(recon.diff || 0) }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="结论">
            <el-tag :type="recon.balanced ? 'success' : 'danger'">
              {{ recon.balanced ? '相符' : '不符' }}
            </el-tag>
          </el-descriptions-item>
        </el-descriptions>

        <div class="section-title">银行侧未达（对账单里未匹配的流水）</div>
        <el-table :data="recon.bankUnmatched || []" border size="small">
          <el-table-column prop="tradeDate" label="交易日期" width="112" />
          <el-table-column prop="summary" label="摘要" min-width="180" show-overflow-tooltip />
          <el-table-column prop="counterparty" label="对方" min-width="130" show-overflow-tooltip />
          <el-table-column label="收入" width="110" align="right">
            <template #default="{ row }">{{ row.inAmount ? money(row.inAmount) : '—' }}</template>
          </el-table-column>
          <el-table-column label="支出" width="110" align="right">
            <template #default="{ row }">{{ row.outAmount ? money(row.outAmount) : '—' }}</template>
          </el-table-column>
          <template #empty><span>无</span></template>
        </el-table>

        <div class="section-title">企业侧未达（账上有、对账单里没有的分录）</div>
        <el-table :data="recon.bookUnmatched || []" border size="small">
          <el-table-column prop="voucherNo" label="凭证号" width="150" />
          <el-table-column prop="voucherDate" label="凭证日期" width="112" />
          <el-table-column prop="summary" label="摘要" min-width="180" show-overflow-tooltip />
          <el-table-column prop="bizNo" label="业务单号" width="150" show-overflow-tooltip />
          <el-table-column label="借方" width="110" align="right">
            <template #default="{ row }">{{ row.debitAmount ? money(row.debitAmount) : '—' }}</template>
          </el-table-column>
          <el-table-column label="贷方" width="110" align="right">
            <template #default="{ row }">{{ row.creditAmount ? money(row.creditAmount) : '—' }}</template>
          </el-table-column>
          <template #empty><span>无</span></template>
        </el-table>
      </template>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/store/user'
import { money } from '@/utils/format'
import TableSkeleton from '@/components/TableSkeleton.vue'
import {
  listBankStatements, getBankStatement, listBankAccounts, getBankReconciliation,
  createBankStatement, deleteBankStatement, addBankLine, updateBankLine, deleteBankLine,
  autoMatchBankLines, listBankCandidates, matchBankLine, unmatchBankLine, ignoreBankLine,
  unignoreBankLine, confirmBankStatement, reopenBankStatement,
  type BankStatement, type BankStatementDetail, type BankStatementLine, type BankStatementLineRequest,
  type BankStatementSaveRequest, type BankVoucherLine, type BankReconciliationView
} from '@/api/finance'

const MATCH: Record<string, string> = { UNMATCHED: '未匹配', MATCHED: '已匹配', IGNORED: '已忽略' }
const MATCH_TYPE: Record<string, string> = { UNMATCHED: 'info', MATCHED: 'success', IGNORED: 'warning' }

const userStore = useUserStore()
function hasPerm(code?: string) { return userStore.hasPermission(code!) }

const records = ref<BankStatement[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const accountCode = ref('')
const period = ref('')
const status = ref('')
const keyword = ref('')
const loading = ref(false)
const saving = ref(false)
const matching = ref(false)
const lineLoading = ref(false)

const accounts = ref<any[]>([])
const detail = ref<BankStatementDetail | null>(null)
const detailVisible = ref(false)
const windowDays = ref(3)

const createVisible = ref(false)
const form = ref<BankStatementSaveRequest>({})

const lineVisible = ref(false)
const editingLineId = ref<string | null>(null)
const lineForm = ref<BankStatementLineRequest>({})

const candidateVisible = ref(false)
const candidateLine = ref<BankStatementLine | null>(null)
const candidates = ref<BankVoucherLine[]>([])
const pickedLineId = ref<string | null>(null)

const reconVisible = ref(false)
const recon = ref<BankReconciliationView | null>(null)

function thisMonth(): string {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`
}

function plus(v?: number) { return v ? `+${money(v)}` : '—' }

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await listBankStatements({
      pageNum: pageNum.value, pageSize,
      accountCode: accountCode.value || undefined,
      period: period.value || undefined,
      status: status.value || undefined,
      keyword: keyword.value || undefined
    }) as any
    records.value = data.records
    total.value = Number(data.total)
  } finally { loading.value = false }
}

function openCreate() {
  form.value = {
    accountCode: accounts.value[0]?.code,
    period: thisMonth(),
    beginBalance: 0,
    endBalance: 0,
    remark: ''
  }
  createVisible.value = true
}

async function saveCreate() {
  if (saving.value) return
  const f = form.value
  if (!f.accountCode) { ElMessage.warning('请选择对账账户'); return }
  if (!f.period) { ElMessage.warning('请选择期间'); return }
  if (f.beginBalance == null || f.endBalance == null) { ElMessage.warning('期初与期末余额必填'); return }
  saving.value = true
  try {
    const created = await createBankStatement(f)
    ElMessage.success('对账单已建好，接着录入银行流水')
    createVisible.value = false
    await load(1)
    detail.value = created
    detailVisible.value = true
  } finally { saving.value = false }
}

async function openDetail(row: BankStatement) {
  detail.value = await getBankStatement(row.id!) as any
  detailVisible.value = true
}

async function reloadDetail() {
  if (!detail.value?.statement?.id) return
  lineLoading.value = true
  try {
    detail.value = await getBankStatement(detail.value.statement.id) as any
  } finally { lineLoading.value = false }
}

async function removeStatement(row: BankStatement) {
  await ElMessageBox.confirm(
    `删除对账单 ${row.docNo}（仅草稿可删，流水一并删除）？已确认的对账单请先重开。`,
    '删除确认', { type: 'warning' })
  await deleteBankStatement(row.id!)
  ElMessage.success('已删除')
  await load(pageNum.value)
}

function openLine(line: BankStatementLine | null) {
  editingLineId.value = line?.id ?? null
  lineForm.value = line
    ? {
        tradeDate: line.tradeDate, summary: line.summary, counterparty: line.counterparty,
        refNo: line.refNo, inAmount: line.inAmount, outAmount: line.outAmount, balance: line.balance
      }
    : { tradeDate: detail.value?.statement.period ? `${detail.value.statement.period}-01` : undefined }
  lineVisible.value = true
}

function clearOut() { if (lineForm.value.inAmount) lineForm.value.outAmount = 0 }
function clearIn() { if (lineForm.value.outAmount) lineForm.value.inAmount = 0 }

async function saveLine() {
  if (saving.value) return
  const f = lineForm.value
  if (!f.tradeDate) { ElMessage.warning('请选择交易日期'); return }
  const inAmt = Number(f.inAmount || 0)
  const outAmt = Number(f.outAmount || 0)
  if (inAmt <= 0 && outAmt <= 0) { ElMessage.warning('收入与支出必须填一个'); return }
  if (inAmt > 0 && outAmt > 0) { ElMessage.warning('收入与支出只能填一个'); return }
  saving.value = true
  try {
    const id = detail.value!.statement.id!
    detail.value = (editingLineId.value
      ? await updateBankLine(id, editingLineId.value, f)
      : await addBankLine(id, f)) as any
    ElMessage.success('已保存')
    lineVisible.value = false
  } finally { saving.value = false }
}

async function doAutoMatch() {
  if (matching.value) return
  matching.value = true
  try {
    const r = await autoMatchBankLines(detail.value!.statement.id!, windowDays.value) as any
    const parts = [`匹配 ${r.matched ?? 0} 条`]
    if (r.unmatched) parts.push(`未匹配 ${r.unmatched} 条`)
    if (r.ambiguous) parts.push(`同额多条待人工 ${r.ambiguous} 条`)
    if (r.conflict) parts.push(`被占用冲突 ${r.conflict} 条`)
    ElMessage.success(parts.join('，'))
    await reloadDetail()
    await load(pageNum.value)
  } finally { matching.value = false }
}

async function openCandidates(line: BankStatementLine) {
  candidateLine.value = line
  pickedLineId.value = null
  candidates.value = await listBankCandidates(detail.value!.statement.id!, line.id!, windowDays.value) as any
  candidateVisible.value = true
}

async function doMatch() {
  if (!pickedLineId.value) return
  saving.value = true
  try {
    await matchBankLine(detail.value!.statement.id!, candidateLine.value!.id!, pickedLineId.value)
    ElMessage.success('已匹配')
    candidateVisible.value = false
    await reloadDetail()
  } finally { saving.value = false }
}

async function lineCmd(line: BankStatementLine, cmd: string) {
  const id = detail.value!.statement.id!
  if (cmd === 'unmatch') {
    await unmatchBankLine(id, line.id!)
    ElMessage.success('已取消匹配')
    await reloadDetail()
    return
  }
  if (cmd === 'ignore') {
    const { value } = await ElMessageBox.prompt('忽略后这笔流水不参与匹配、不进调节表，仅对「企业永远不会记账」的流水使用。', '忽略这笔流水', {
      inputPlaceholder: '忽略原因（必填）',
      inputValidator: (v: string) => (v && v.trim() ? true : '请填写原因')
    })
    await ignoreBankLine(id, line.id!, value)
    ElMessage.success('已忽略')
    await reloadDetail()
    return
  }
  if (cmd === 'unignore') {
    await unignoreBankLine(id, line.id!)
    ElMessage.success('已取消忽略')
    await reloadDetail()
    return
  }
  if (cmd === 'edit') { openLine(line); return }
  if (cmd === 'delete') {
    await ElMessageBox.confirm(`删除第 ${line.seq} 行流水？`, '删除确认', { type: 'warning' })
    detail.value = await deleteBankLine(id, line.id!) as any
    ElMessage.success('已删除')
  }
}

async function doConfirm() {
  await ElMessageBox.confirm(
    '确认后流水不能再改、不能再匹配；只影响本模块，不会生成任何凭证。需要再改就重开（要填原因）。',
    '确认对账', { type: 'warning' })
  await confirmBankStatement(detail.value!.statement.id!)
  ElMessage.success('已确认')
  await reloadDetail()
  await load(pageNum.value)
}

async function doReopen() {
  const { value } = await ElMessageBox.prompt('重开后会回到草稿，可继续勾对；请说明原因（留痕）。',
    '重开对账单', {
      inputPlaceholder: '重开原因（必填）',
      inputValidator: (v: string) => (v && v.trim() ? true : '请填写原因')
    })
  await reopenBankStatement(detail.value!.statement.id!, value)
  ElMessage.success('已重开')
  await reloadDetail()
  await load(pageNum.value)
}

async function openRecon(row: BankStatement) {
  recon.value = await getBankReconciliation({ statementId: row.id! })
  reconVisible.value = true
}

async function doReconciliation() {
  recon.value = await getBankReconciliation({ statementId: detail.value!.statement.id! })
  reconVisible.value = true
}

onMounted(async () => {
  await Promise.all([
    load(),
    listBankAccounts().then((r: any) => { accounts.value = r || [] })
  ])
})
</script>

<style scoped>
.toolbar { margin-bottom: 12px; }
.hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.6; margin: 8px 0 12px; }
.actions { display: flex; align-items: center; gap: 8px; margin: 12px 0; }
.window { font-size: 12px; color: var(--el-text-color-secondary); }
.pager { margin-top: 12px; justify-content: flex-end; }
.sub { font-size: 12px; color: var(--el-text-color-secondary); }
.in { color: var(--el-color-success); }
.out { color: var(--el-color-danger); }
.ok { color: var(--el-color-success); font-weight: 600; }
.bad { color: var(--el-color-danger); font-weight: 600; }
.section-title { font-weight: 600; margin: 16px 0 8px; }
</style>
