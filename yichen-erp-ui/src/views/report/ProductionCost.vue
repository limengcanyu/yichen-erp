<template>
  <el-card>
    <div class="toolbar">
      <span class="field-label">期间</span>
      <el-date-picker v-model="period" type="month" value-format="YYYY-MM"
        placeholder="当月" style="width: 130px; margin-right: 12px" @change="load" />
      <el-button type="primary" @click="load">查询</el-button>
      <el-button @click="reset">回到本月</el-button>
      <span class="hint">纯查询报表：不改账、不结转，随时可刷新</span>
    </div>

    <el-alert v-if="view?.partial" type="warning" show-icon :closable="false" style="margin-bottom: 12px"
      title="这个期间还没结束，数字会继续变化"
      :description="`期间 ${view?.period} 截至 ${view?.to}，之后的领料与完工入库还会进来；关掉账再看才是月结数。`" />

    <el-alert type="info" show-icon :closable="false" style="margin-bottom: 12px"
      title="在制两个口径：总账（权威）与流水（材料 − 完工 + 归集 − 完工重估）"
      description="总账口径 = 5001 生产成本 + 5002 生产成本差异 + 5101 制造费用 的余额，已排除历史期末结转凭证；两者不一致就是账实不符，原因见下方「三科目对账」的归因列。分配额在这两个科目里一借一贷互抵，所以流水口径不加分配。" />

    <TableSkeleton v-if="loading && !view" :rows="6" />

    <template v-else-if="view">
      <el-row :gutter="12" class="metrics">
        <el-col :span="4">
          <el-card shadow="never"><div class="label">期末在制（总账）</div>
            <div class="value" :class="Number(view.wipGl) < 0 ? 'danger' : ''">¥ {{ money(view.wipGl) }}</div>
            <div class="sub">5001 + 5002 + 5101</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">期末在制（流水）</div>
            <div class="value">¥ {{ money(view.wipFlow) }}</div>
            <div class="sub">材料 − 完工 + 归集 − 重估</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">账实差额</div>
            <div class="value" :class="diffClass(view.wipDiff)">¥ {{ money(view.wipDiff) }}</div>
            <div class="sub">总账 − 流水</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">本期材料投入</div>
            <div class="value">¥ {{ money(view.periodFlow.materialAmount) }}</div>
            <div class="sub">{{ view.periodFlow.materialCount }} 笔领料</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">本期完工转出</div>
            <div class="value">¥ {{ money(view.periodFlow.receiptAmount) }}</div>
            <div class="sub">{{ view.periodFlow.receiptCount }} 笔完工</div></el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="never"><div class="label">异常项</div>
            <div class="value" :class="view.hasWarn ? 'danger' : 'ok'">{{ view.anomalies.length }}</div>
            <div class="sub">其中 WARN {{ warnCount }}</div></el-card>
        </el-col>
      </el-row>

      <h3 class="section">成本流动（本期 vs 累计）</h3>
      <el-table :data="flowRows" border size="small" class="report-table">
        <el-table-column prop="label" label="项目" width="150" />
        <el-table-column label="本期" width="140" align="right">
          <template #default="{ row }">{{ row.period }}</template>
        </el-table-column>
        <el-table-column label="累计（截至期末）" width="150" align="right">
          <template #default="{ row }">{{ row.ytd }}</template>
        </el-table-column>
        <el-table-column prop="desc" label="口径" min-width="320" show-overflow-tooltip />
      </el-table>

      <h3 class="section">
        三科目对账
        <span v-if="canFix" class="section-actions">
          <el-button v-if="fixedAmount" size="small" :loading="fixing" @click="doRollback">撤销订正</el-button>
          <el-button v-else type="primary" size="small" :loading="fixing" @click="doFix">口径订正</el-button>
        </span>
      </h3>
      <el-alert v-if="splitHint" type="warning" show-icon :closable="false" style="margin-bottom: 12px"
        title="5001 出现贷方余额：完工凭证一直按全额贷 5001，而领料只把材料借记 5001"
        :description="splitHint" />
      <el-table :data="view.accounts" border size="small" class="report-table">
        <el-table-column label="科目" width="160">
          <template #default="{ row }">
            <b>{{ row.subjectCode }}</b> {{ row.subjectName }}
          </template>
        </el-table-column>
        <el-table-column label="应记" width="128" align="right">
          <template #default="{ row }">{{ money(row.shouldAmount) }}</template>
        </el-table-column>
        <el-table-column label="实记（总账）" width="128" align="right">
          <template #default="{ row }">{{ money(row.actualAmount) }}</template>
        </el-table-column>
        <el-table-column label="已订正" width="104" align="right">
          <template #default="{ row }">
            <span v-if="Number(row.adjustAmount)">{{ money(row.adjustAmount) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="已结转" width="104" align="right">
          <template #default="{ row }">
            <span v-if="Number(row.closedAmount)">{{ money(row.closedAmount) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="差额" width="120" align="right">
          <template #default="{ row }">
            <span :class="diffClass(row.diff)">{{ money(row.diff) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="凭证 借 / 贷" width="168" align="right">
          <template #default="{ row }">
            {{ money(row.voucherDebit) }} / {{ money(row.voucherCredit) }}
          </template>
        </el-table-column>
        <el-table-column label="归因" min-width="360">
          <template #default="{ row }">
            <span v-if="row.cause" class="warn">{{ row.cause }}</span>
            <span v-else class="ok">对得上</span>
          </template>
        </el-table-column>
      </el-table>

      <h3 class="section">
        在制差异归因
        <span v-if="breakdown" class="section-actions">
          <el-tag :type="residualOk ? 'success' : 'danger'" size="small" effect="plain">
            {{ residualOk ? '三块已配平' : '未配平' }}
          </el-tag>
        </span>
      </h3>
      <el-alert v-if="breakdown && !residualOk" type="error" show-icon :closable="false"
        style="margin-bottom: 12px"
        title="分层没配平：三块加起来对不上账实差额"
        :description="`已解释 ${money(breakdown.explained)}，账实差额 ${money(view.wipDiff)}，`
          + `未解释 ${money(breakdown.residual)}。这是分层少算了一类成因（不是账错了），请把本期凭证与流水发给开发。`" />
      <el-table v-if="breakdown" :data="breakdownRows" border size="small" class="report-table">
        <el-table-column prop="label" label="成因" width="190" />
        <el-table-column label="金额" width="128" align="right">
          <template #default="{ row }">
            <span :class="diffClass(row.amount)">{{ money(row.amount) }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="count" label="笔数" width="104" align="right" />
        <el-table-column prop="desc" label="怎么来的" min-width="380" show-overflow-tooltip />
      </el-table>
      <div v-if="breakdown" class="residual-line">
        <span>三块合计 <b>{{ money(breakdown.explained) }}</b></span>
        <span>账实差额 <b :class="diffClass(view.wipDiff)">{{ money(view.wipDiff) }}</b></span>
        <span>未解释 <b :class="residualOk ? 'ok' : 'danger'">{{ money(breakdown.residual) }}</b></span>
      </div>
      <el-collapse v-if="reval && (unpairedFlowRows.length || unpairedVoucherRows.length)" style="margin: 8px 0 4px">
        <el-collapse-item :title="unpairedFlowTitle" name="flow">
          <el-table :data="unpairedFlowRows" border size="small" class="report-table">
            <el-table-column prop="bizNo" label="重估单号 / 工单" min-width="200" show-overflow-tooltip />
            <el-table-column label="金额" width="128" align="right">
              <template #default="{ row }">{{ money(row.amount) }}</template>
            </el-table-column>
            <el-table-column prop="bizDate" label="日期" width="110" />
            <el-table-column label="标记" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.bulk" type="info" size="small" effect="plain">灌库批次</el-tag>
                <span v-else class="warn">待核实</span>
              </template>
            </el-table-column>
          </el-table>
        </el-collapse-item>
        <el-collapse-item :title="unpairedVoucherTitle" name="voucher">
          <el-table :data="unpairedVoucherRows" border size="small" class="report-table">
            <el-table-column prop="bizNo" label="凭证业务单号" min-width="200" show-overflow-tooltip />
            <el-table-column label="5002 净额" width="128" align="right">
              <template #default="{ row }">{{ money(row.amount) }}</template>
            </el-table-column>
            <el-table-column prop="bizDate" label="日期" width="110" />
            <el-table-column label="标记" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.bulk" type="info" size="small" effect="plain">灌库批次</el-tag>
                <span v-else class="warn">待核实</span>
              </template>
            </el-table-column>
          </el-table>
        </el-collapse-item>
      </el-collapse>

      <h3 class="section">
        5002 差异结转
        <span v-if="canClose" class="section-actions">
          <el-button size="small" :loading="closing" :disabled="!Number(account5002?.actualAmount)"
            @click="doPreview">结转预演</el-button>
          <el-button v-if="closeState?.alreadyClosed" size="small" type="warning" :loading="closing"
            @click="doRollbackClose">反做结转</el-button>
          <el-button v-else type="primary" size="small" :loading="closing"
            :disabled="!Number(account5002?.actualAmount) || !canClickClose" @click="doClose">确认结转</el-button>
        </span>
      </h3>
      <!-- M127 余额分解 / M128 按可修性分级：账错必须修，口径差结转时一并摊掉 -->
      <div v-if="varianceBreakdown" class="vb-panel">
        <div class="vb-head">
          <span>账面余额 <b>{{ money(varianceBreakdown.balance) }}</b></span>
          <span>理想余额 <b>{{ money(varianceBreakdown.idealBalance) }}</b></span>
          <span :class="['vb-flag', varianceBreakdown.clean ? 'ok' : 'bad']">
            需先修账 <b>{{ money(varianceBreakdown.blockingAmount) }}</b>
          </span>
          <span v-if="varianceBreakdown.clean" class="vb-note">没有账错，可直接结转</span>
          <span v-else class="vb-note bad">余额含需先修的账错，直接结转会被后端拒绝</span>
        </div>
        <el-table v-if="hasBreakdownRows" :data="varianceRows" border size="small" class="report-table">
          <el-table-column prop="label" label="成因" width="150" />
          <el-table-column label="金额" width="112" align="right">
            <template #default="{ row }">
              <span :class="row.sign === 'MINUS' ? 'vb-minus' : 'vb-plus'">{{ money(row.amount) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="处置" width="136">
            <template #default="{ row }">
              <el-tag :type="row.severity === 'FIXABLE' ? 'danger' : 'info'" size="small">
                {{ row.severity === 'FIXABLE' ? '需先修账' : '结转时一并摊' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="hint" label="说明" min-width="320" show-overflow-tooltip />
        </el-table>
        <p v-if="hasAbsorbed" class="vb-note">
          另有 {{ money(varianceBreakdown.absorbedAmount) }} 属工费两种估算不可比（订正按全量估、分项只能核实一部分），
          没有工单明细可切、修不了；结转会把 5002 余额整体摊平，这笔会一并摊掉——这正是结转该做的事，不需要处理。
        </p>
        <p v-if="!varianceBreakdown.clean && !unexplainedOk" class="vb-note bad">
          另有 {{ money(varianceBreakdown.unexplainedAmount) }} 无法归因：本期 5002 上出现了本口径未覆盖的凭证类型，请查该科目的全部分录。
        </p>
        <div v-if="!varianceBreakdown.clean" class="vb-force">
          <el-checkbox v-model="forceAck">
            我知道还有 {{ money(varianceBreakdown.blockingAmount) }} 的账错没修，仍要带着它结转（会写进结转单留痕）
          </el-checkbox>
          <el-input v-if="forceAck" v-model="forceReason" size="small" style="max-width: 420px"
            placeholder="强制理由（建议写清为什么必须先结）" />
        </div>

        <!-- M129：重估两侧对照。闸门说「重估凭证与流水不一致」时，这里指出具体是哪几张单、缺哪一边 -->
        <div v-if="reconcileState" class="rv-panel">
          <div class="rv-head">
            <span class="rv-title">重估两侧对照</span>
            <span>单应记 <b>{{ money(reconcileState.expectedAmount) }}</b></span>
            <span>流水已落 <b>{{ money(reconcileState.flowAmount) }}</b></span>
            <span>凭证 5002 <b>{{ money(reconcileState.voucherAmount) }}</b></span>
            <span v-if="reconcileState.repairable" class="rv-flag bad">
              可补 {{ reconcileTotalGap }}
            </span>
            <span v-else-if="reconcileState.identityHolds" class="rv-flag ok">两侧已平</span>
            <span v-else class="rv-flag bad">两侧不平，需人工核账</span>
          </div>
          <p class="rv-note">{{ reconcileState.message }}</p>
          <el-table v-if="reconcileState.rows.length" :data="reconcileState.rows" border size="small"
            class="report-table" max-height="260">
            <el-table-column prop="docNo" label="重估单号" width="152" show-overflow-tooltip />
            <el-table-column prop="workOrderNo" label="工单" width="140" show-overflow-tooltip />
            <el-table-column label="在库差额" width="104" align="right">
              <template #default="{ row }">{{ money(row.inStockAmount) }}</template>
            </el-table-column>
            <el-table-column label="已实现" width="100" align="right">
              <template #default="{ row }">{{ money(row.realizedAmount) }}</template>
            </el-table-column>
            <el-table-column label="应记合计" width="104" align="right">
              <template #default="{ row }">{{ money(row.expectedAmount) }}</template>
            </el-table-column>
            <el-table-column label="凭证净额" width="104" align="right">
              <template #default="{ row }">
                {{ row.voucherNetCr === null || row.voucherNetCr === undefined ? '无凭证' : money(row.voucherNetCr) }}
              </template>
            </el-table-column>
            <el-table-column label="缺口" min-width="220">
              <template #default="{ row }">
                <el-tag v-for="t in row.gapTypes" :key="t" size="small" style="margin-right: 4px"
                  :type="gapTagType(t)">{{ gapLabel(t) }}</el-tag>
              </template>
            </el-table-column>
          </el-table>
          <div v-if="reconcileState.repairable" class="rv-actions">
            <el-button size="small" :loading="repairing" @click="doRepairFlows">
              补已实现流水（{{ reconcileState.missingRealizedFlows.docCount }} 张）
            </el-button>
            <el-button size="small" type="primary" :loading="repairing" @click="doRepairVouchers">
              补/订正凭证（{{ reconcileState.missingVouchers.docCount + reconcileState.wrongCounterSubject.docCount }} 张）
            </el-button>
          </div>
        </div>
      </div>
      <el-alert v-if="closeState?.alreadyClosed" show-icon :closable="false"
        style="margin-bottom: 12px"
        :type="closeState.forced ? 'warning' : 'success'"
        :title="`本期已结转：${closeState.docNo}（凭证 ${closeState.voucherDate}）`"
        :description="`冲减存货 ${money(closeState.stockAmount)}、进销售成本 ${money(closeState.realizedAmount)}，共 ${closeState.lines?.length || 0} 个完工批次。5002 已摊平，反做会把各批目标成本恢复原值。`" />
      <el-alert v-else-if="Number(account5002?.actualAmount)" type="warning" show-icon :closable="false"
        style="margin-bottom: 12px"
        title="5002 还有余额：完工按暂估价入库、差异一直挂在存货里"
        description="「结转」不是把余额一笔转进销售成本，而是按各批当前成本比例摊回完工入库流水：在库批次改 1405（存货跟着变），已销批次自动进 6401（销售成本）。可先点「结转预演」看清每批调多少。" />
      <el-alert v-if="closeState?.alreadyClosed && closeState.forced" type="warning" show-icon :closable="false"
        style="margin-bottom: 12px"
        :title="`这张结转单是强制结转的：${closeState.forceReason || '未填写原因'}`"
        description="强制结转意味着当时的 5002 余额含非真实差异，那笔钱已经按批次比例摊进存货与销售成本。反做会把各批目标成本恢复原值，但已摊进成本的部分需另行按凭证调整。" />
      <el-table v-if="previewLines.length" :data="previewLines" border size="small" class="report-table">
        <el-table-column prop="lineNo" label="#" width="56" align="center" />
        <el-table-column prop="workOrderNo" label="工单" width="150" show-overflow-tooltip />
        <el-table-column prop="materialName" label="物料" min-width="180" show-overflow-tooltip />
        <el-table-column label="数量" width="90" align="right">
          <template #default="{ row }">{{ Number(row.quantity) }}</template>
        </el-table-column>
        <el-table-column label="原目标成本" width="110" align="right">
          <template #default="{ row }">{{ money(row.oldTargetAmount) }}</template>
        </el-table-column>
        <el-table-column label="新目标成本" width="110" align="right">
          <template #default="{ row }">{{ money(row.newTargetAmount) }}</template>
        </el-table-column>
        <el-table-column label="冲减存货" width="110" align="right">
          <template #default="{ row }">{{ money(row.stockAmount) }}</template>
        </el-table-column>
        <el-table-column label="进销售成本" width="110" align="right">
          <template #default="{ row }">{{ money(row.realizedAmount) }}</template>
        </el-table-column>
        <el-table-column prop="adjustDocNo" label="重估单号" width="150" show-overflow-tooltip />
      </el-table>

      <h3 class="section">异常项</h3>
      <el-table :data="view.anomalies" border size="small" class="report-table">
        <el-table-column label="级别" width="92">
          <template #default="{ row }">
            <el-tag :type="row.level === 'WARN' ? 'danger' : 'info'" size="small">{{ row.level }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="code" label="代码" width="190" />
        <el-table-column prop="message" label="说明" min-width="480" />
        <el-table-column label="金额" width="130" align="right">
          <template #default="{ row }">{{ Number(row.amount) ? money(row.amount) : '-' }}</template>
        </el-table-column>
      </el-table>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { money } from '@/utils/format'
import { productionCostSummary } from '@/api/report'
import {
  closeProductionVariance, fixProductionReceiptSplit, getProductionVarianceClose,
  getRevaluationReconcile, previewProductionVarianceClose, repairRevaluationFlows,
  repairRevaluationVouchers, rollbackProductionReceiptSplit, rollbackProductionVariance
} from '@/api/finance'
import { useUserStore } from '@/store/user'
import type {
  CostVarianceCloseLineView, CostVarianceCloseView, RevaluationReconcileView
} from '@/api/finance'

const period = ref<string>(thisMonth())
const loading = ref(false)
const fixing = ref(false)
const closing = ref(false)
const view = ref<any>(null)
const userStore = useUserStore()

/** 与后端同权限码：订正属期末调整，不新增权限（坑 48/49 三处都要改） */
const canFix = computed(() => userStore.permissionCodes.includes('fin:period:closing'))
/** 结转后端守卫是 fin:period（与关账同一权限），前端必须同码，否则有权限的人看不到按钮 */
const canClose = computed(() => userStore.permissionCodes.includes('fin:period'))
const account5001 = computed(() => (view.value?.accounts || []).find((a: any) => a.subjectCode === '5001'))
const fixedAmount = computed(() => Number(account5001.value?.adjustAmount || 0))
const account5002 = computed(() => (view.value?.accounts || []).find((a: any) => a.subjectCode === '5002'))
const closeState = ref<CostVarianceCloseView | null>(null)
/** M129：重估两侧对照（凭证与流水是不是同一件事，逐单看得见） */
const reconcileState = ref<RevaluationReconcileView | null>(null)
const repairing = ref(false)
/** 三类缺口合起来的「可补金额」：漏流水 + 缺凭证 − 对方科目差（后者是负数，减就是加） */
const reconcileTotalGap = computed(() => {
  const r = reconcileState.value
  if (!r) return ''
  const total = Number(r.missingRealizedFlows?.amount || 0)
    - Number(r.missingVouchers?.amount || 0)
    + Number(r.wrongCounterSubject?.amount || 0)
  return money(total)
})
/** M127：5002 余额分解（与「在制差异归因」的 breakdown 是两件事，别混用同一个变量名） */
const varianceBreakdown = computed(() => closeState.value?.balanceBreakdown || null)
const varianceRows = computed(() => varianceBreakdown.value?.items || [])
const unexplainedOk = computed(() => Math.abs(Number(varianceBreakdown.value?.unexplainedAmount || 0)) < 0.005)
/** M128：口径差（ABSORBED）不拦结转，但要在页面上说清「它会跟着被摊掉」 */
const hasAbsorbed = computed(() => Math.abs(Number(varianceBreakdown.value?.absorbedAmount || 0)) >= 0.005)
/** 有非零项才出成因表：空账时两项都是 0，不该占三行版面 */
const hasBreakdownRows = computed(() =>
  (varianceRows.value as any[]).some((r) => Math.abs(Number(r.amount || 0)) >= 0.005))
/** 余额有需要先修的账错时「确认结转」灰掉，勾选强制才解锁 */
const forceAck = ref(false)
const forceReason = ref('')
const canClickClose = computed(() => !!varianceBreakdown.value?.clean || forceAck.value)
const previewLines = computed(() =>
  (closeState.value?.lines || []) as CostVarianceCloseLineView[])
const splitHint = computed(() => {
  const acc = account5001.value
  // actualAmount 是「借 − 贷」，贷方余额为负数
  if (!acc || Number(acc.actualAmount) >= 0) return ''
  return `本期 5001 实记 ${money(acc.actualAmount)}（贷方余额），应记 ${money(acc.shouldAmount)}。`
    + '若确认这是历史完工的暂估工费而不是材料在制，可点「口径订正」把它重分类到 5002；'
    + '订正不改存货合计，可随时撤销。'
})

function thisMonth() {
  const now = new Date()
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`
}

const warnCount = computed(() =>
  (view.value?.anomalies || []).filter((a: any) => a.level === 'WARN').length)

/** M126：账实差额的三块归因（后端保证 explained 恒等于 wipDiff，residual 为 0） */
const breakdown = computed(() => view.value?.wipDiffBreakdown || null)
const reval = computed(() => view.value?.revaluationBreakdown || null)
const residualOk = computed(() => Math.abs(Number(breakdown.value?.residual || 0)) < 0.005)
const breakdownRows = computed(() => {
  const b = breakdown.value
  const r = reval.value
  if (!b) return []
  return [
    {
      label: '重估凭证比流水多记',
      amount: b.revaluationVoucherGap,
      count: r ? `凭证 ${r.unpairedVoucherCount} · 流水 ${r.unpairedFlowCount}` : '-',
      desc: `重估凭证（COST_ADJUST）贷 5002 的净额 ${money(r?.voucherAmount)}，而流水只有 ${money(r?.flowAmount)}；`
        + '差额来自历史灌库与逐笔时间差，按既定结论不清洗，下方可看双向未配对明细'
    },
    {
      label: '重估对方科目记到 5001',
      amount: b.subjectLegacyAmount,
      count: '-',
      desc: 'M86 之前重估的对方科目写死 5001（如 CA20261218-006）：本应进 5002 的分类，被记到了生产成本'
    },
    {
      label: '完工拆行镜像',
      amount: b.receiptSplitMirror,
      count: `${view.value?.ytdFlow?.receiptUnsplitCount || 0} 笔未拆`,
      desc: `完工流水的工费段 ${money(view.value?.ytdFlow?.receiptFeeAmount)} − 凭证已拆出到 5002 的 `
        + `${money(Number(view.value?.ytdFlow?.receiptFeeAmount || 0) - Number(b.receiptSplitMirror))}：`
        + 'M125 重估是事后回填分项，记账当时凭证已按全额贷 5001，两行「应记」已按凭证还原，此列只作解释'
    }
  ]
})
const unpairedFlowRows = computed(() => reval.value?.unpairedFlow || [])
const unpairedVoucherRows = computed(() => reval.value?.unpairedVoucher || [])

/** 折叠标题：两侧的灌库笔数不能相加（相加会被读成「流水有 56 笔」），各自只报自己那侧 */
const unpairedFlowTitle = computed(() => {
  const r = reval.value
  if (!r) return ''
  const bulk = Number(r.bulkFlowCount || 0)
  const shown = Number(r.unpairedFlowCount || 0) >= 50 ? '；明细按金额降序只展示前 50 笔' : ''
  return `重估流水有、凭证没有：${r.unpairedFlowCount} 笔 / ${money(r.unpairedFlowAmount)}`
    + `（共 ${r.flowCount} 笔 ${money(r.flowAmount)}）`
    + (bulk ? `，其中 ${bulk} 笔集中在同一分钟内发生，属历史灌库批次（按既定结论不清洗）` : '')
    + shown
})
const unpairedVoucherTitle = computed(() => {
  const r = reval.value
  if (!r) return ''
  const bulk = Number(r.bulkVoucherCount || 0)
  const shown = Number(r.unpairedVoucherCount || 0) >= 50 ? '；明细按金额降序只展示前 50 张' : ''
  return `重估凭证有、流水没有：${r.unpairedVoucherCount} 张 / ${money(r.unpairedVoucherAmount)}`
    + `（共 ${r.voucherCount} 张 ${money(r.voucherAmount)}）`
    + (bulk ? `，其中 ${bulk} 张集中在同一分钟内发生，属历史灌库批次（按既定结论不清洗）` : '')
    + shown
})
const flowRows = computed(() => {
  const v = view.value
  if (!v) return []
  const p = v.periodFlow || {}
  const y = v.ytdFlow || {}
  const both = (key: string, desc: string, label: string) => ({
    label,
    period: money(p[key]),
    ytd: money(y[key]),
    desc
  })
  return [
    both('materialAmount', 'MES 领料出库（MES_OUT / MES_ISSUE）成本，已扣退料', '材料投入'),
    both('materialReturnAmount', '退料回仓（MES_IN 且带原领料单号）：从材料投入里扣掉，单列便于核对', '其中：退料'),
    both('receiptAmount', '完工入库（MES_IN / MES_WORK_ORDER，不含退料）金额', '完工转出'),
    both('collectedAmount', '制造费用归集单（POSTED）明细合计：借 5101 / 贷 费用科目', '工费归集'),
    both('allocatedAmount', '制造费用分配批次（APPLIED）：借 5002 / 贷 5101', '费用分配'),
    both('revaluationAmount',
      '完工成本重估（挂完工入库流水的 COST_ADJ / COST_REALIZED）：在库部分借 1405、已发完部分借 6401，'
        + '两类都贷 5002（M89 起「已实现」单列 COST_REALIZED，不动存货）', '完工重估'),
    {
      label: '无分项完工笔数',
      period: `${p.receiptUnsplitCount || 0} / ${p.receiptCount || 0}`,
      ytd: `${y.receiptUnsplitCount || 0} / ${y.receiptCount || 0}`,
      desc: '料 / 工 / 费三列全为空的完工入库笔数：MES 没推分项，这些工单无法按构成核对'
    }
  ]
})

function diffClass(v: any) {
  const n = Number(v || 0)
  if (!n) return 'ok'
  return Math.abs(n) < 0.01 ? 'ok' : 'warn'
}

async function load() {
  loading.value = true
  try {
    view.value = await productionCostSummary(period.value || undefined)
    await loadCloseState()
  } finally {
    loading.value = false
  }
}

/** 结转状态单独取：这个接口要 fin:period，没权限的人只看报表不该整页报错 */
async function loadCloseState() {
  if (!period.value) { closeState.value = null; return }
  try {
    closeState.value = await getProductionVarianceClose(period.value)
  } catch {
    closeState.value = null
  }
}

function reset() {
  period.value = thisMonth()
  load()
}

// ---------------- 口径订正（M86）

async function doFix() {
  const acc = account5001.value
  const balance = Number(acc?.actualAmount || 0)
  if (balance >= 0) {
    ElMessage.warning('5001 生产成本当前不是贷方余额，无需订正')
    return
  }
  const p = view.value?.periodFlow || {}
  const splitRatio = Number(p.receiptAmount)
    ? (Number(p.receiptSplitAmount || 0) / Number(p.receiptAmount))
    : 0
  try {
    await ElMessageBox.confirm(
      `把 ${period.value} 期间 5001 的贷方余额 ${money(Math.abs(balance))} 重分类到 5002（生产成本差异）。`
      + `本期领料 ${money(p.materialAmount)}、本期完工 ${money(p.receiptAmount)}，`
      + `其中带材料分项的只占 ${(splitRatio * 100).toFixed(1)}%。`
      + '若本期还有未完工的领料，那部分真实在制也会被当成差异一起搬走——请先确认没有在制工单。'
      + '订正不改存货合计，一期一张，可随时撤销；之后再发生完工需重新订正（按余额倒推）。',
      `确认订正 ${period.value}`,
      { type: 'warning', confirmButtonText: '确认订正', cancelButtonText: '取消' })
  } catch {
    return
  }
  fixing.value = true
  try {
    const res = await fixProductionReceiptSplit(period.value)
    ElMessage.success(`已订正 ${money(res.fixAmount)}，凭证 ${res.voucherNo || ''}`)
    await load()
  } finally {
    fixing.value = false
  }
}

async function doRollback() {
  try {
    await ElMessageBox.confirm(
      `撤销 ${period.value} 期间的订正凭证（逻辑删除，5001 / 5002 恢复订正前余额）。`,
      `确认撤销订正 ${period.value}`,
      { type: 'warning', confirmButtonText: '撤销订正', cancelButtonText: '取消' })
  } catch {
    return
  }
  fixing.value = true
  try {
    await rollbackProductionReceiptSplit(period.value)
    ElMessage.success('订正已撤销')
    await load()
  } finally {
    fixing.value = false
  }
}

// ---------------- 5002 差异结转（M87）

async function doPreview() {
  closing.value = true
  try {
    // 闸门说「重估不一致」时，必须能立刻看到是哪几张单：预演与对照一起拉，别让用户再点一次
    reconcileState.value = await getRevaluationReconcile(period.value)
    closeState.value = await previewProductionVarianceClose(period.value)
    forceAck.value = false
    forceReason.value = ''
    const v = closeState.value
    ElMessage.success(`预演：${v.lines?.length || 0} 个批次，冲减存货 ${money(v.stockAmount)}、进销售成本 ${money(v.realizedAmount)}`)
  } catch {
    // 提示已由 request.ts 统一弹；这里兜住 rejection，避免控制台出现未捕获错误
  } finally {
    closing.value = false
  }
}

async function doClose() {
  const v = closeState.value
  const forced = !!varianceBreakdown.value && !varianceBreakdown.value.clean
  if (forced && !forceAck.value) {
    ElMessage.warning('5002 余额含需要先修的账错，需先勾选「仍要带着它结转」')
    return
  }
  try {
    await ElMessageBox.confirm(
      `把 ${period.value} 期间 5002 的余额 ${money(account5002.value?.actualAmount)} 按各批当前成本比例摊回完工入库流水。`
      + `预计 ${v?.lines?.length || 0} 个批次：冲减存货 ${money(v?.stockAmount)}、进销售成本 ${money(v?.realizedAmount)}。`
      + '在库批次改存货（资负表存货跟着变）、已销批次进销售成本，5002 因此归零；每一批都会生成一张成本重估单，可整体反做。'
      + '注意：批次归属按当前库存判断，调拨过的批次会被当作已出库，那部分差异会直接进销售成本。'
      + (forced
        ? `\n\n【强制结转】5002 余额里还有 ${money(varianceBreakdown.value?.blockingAmount)} 的账错没修`
          + `（理想余额应为 ${money(varianceBreakdown.value?.idealBalance)}），这笔钱会被一并摊进存货与销售成本，`
          + '结转单会记下强制标记与理由。建议先按成因表修账再结。'
        : ''),
      `确认结转 ${period.value}`,
      { type: 'warning', confirmButtonText: '确认结转', cancelButtonText: '取消' })
  } catch {
    return
  }
  closing.value = true
  try {
    const res = await closeProductionVariance(
      period.value, forced, forced ? (forceReason.value || undefined) : undefined)
    ElMessage.success(`已结转 ${res.lines?.length || 0} 个批次，单据 ${res.docNo || ''}`)
    await load()
  } catch {
    // 结转失败（如批次成本已被压到 0、分摊额与凭证净额不一致）由统一提示弹给用户，页面保持原状
  } finally {
    closing.value = false
  }
}

/** 缺口类型 → 中文标签（后端 code 变化必须同步，README「三副本」同源） */
function gapLabel(code: string) {
  if (code === 'MISSING_REALIZED_FLOW') return '漏记已实现流水'
  if (code === 'MISSING_VOUCHER') return '缺凭证'
  if (code === 'WRONG_COUNTER_SUBJECT') return '对方科目记错'
  return code
}

function gapTagType(code: string) {
  return code === 'MISSING_REALIZED_FLOW' ? 'warning' : 'danger'
}

/** 动作一：补已实现流水（幂等；重复点只会全是「跳过已存在」） */
async function doRepairFlows() {
  const s = reconcileState.value
  if (!s) return
  try {
    await ElMessageBox.confirm(
      `给 ${s.missingRealizedFlows.docCount} 张「部分出库」单补记 COST_REALIZED 流水，合计 ${money(s.missingRealizedFlows.amount)}。`
      + '只写流水、不动凭证、不改台账金额；流水日期取单据日期（不是今天），幂等可重复执行。',
      '补已实现流水', { type: 'warning' })
  } catch {
    return
  }
  repairing.value = true
  try {
    const r = await repairRevaluationFlows(period.value)
    ElMessage.success(r.message)
    await refreshReconcile(period.value)
    await load()
  } catch {
    // 提示已由 request.ts 统一弹
  } finally {
    repairing.value = false
  }
}

/** 动作二：补缺凭证 + 补「对方科目订正」凭证（原凭证保留不动） */
async function doRepairVouchers() {
  const s = reconcileState.value
  if (!s) return
  try {
    await ElMessageBox.confirm(
      `缺凭证 ${s.missingVouchers.docCount} 张（${money(s.missingVouchers.amount)}）会按单应记补一张重估凭证；`
      + `对方科目记错 ${s.wrongCounterSubject.docCount} 张（${money(s.wrongCounterSubject.amount)}）会另补一张「借 5002 / 贷 5001」的订正凭证，`
      + '原凭证保留不动（审计要留痕），订正凭证以 -FIX 后缀区分。',
      '补/订正凭证', { type: 'warning' })
  } catch {
    return
  }
  repairing.value = true
  try {
    const r = await repairRevaluationVouchers(period.value)
    ElMessage.success(r.message)
    await refreshReconcile(period.value)
    await load()
  } catch {
    // 提示已由 request.ts 统一弹
  } finally {
    repairing.value = false
  }
}

/** 单独刷对照：补账后明细清单要跟着变，不能只刷主报表 */
async function refreshReconcile(p: string) {
  try {
    reconcileState.value = await getRevaluationReconcile(p)
  } catch {
    reconcileState.value = null
  }
}

async function doRollbackClose() {
  try {
    await ElMessageBox.confirm(
      `反做 ${period.value} 期间的差异结转（${closeState.value?.docNo}）：逐批把目标成本恢复结转前的值，`
      + '并冲掉对应的成本重估凭证，5002 余额复原。已在此之后又重估过的批次会被拒绝。',
      `确认反做结转 ${period.value}`,
      { type: 'warning', confirmButtonText: '反做结转', cancelButtonText: '取消' })
  } catch {
    return
  }
  closing.value = true
  try {
    await rollbackProductionVariance(period.value)
    ElMessage.success('结转已反做')
    await load()
  } catch {
    // 同上：反做失败（期间已关账、批次被后续重估过）由统一提示说明原因
  } finally {
    closing.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  margin-bottom: 12px;
}
.field-label {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  margin-right: 6px;
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-left: 8px;
}
.metrics {
  margin-bottom: 8px;
}
.metrics .label {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.metrics .value {
  font-size: 20px;
  font-weight: 600;
  margin-top: 2px;
}
.metrics .sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-top: 2px;
}
.metrics .ok,
.ok {
  color: var(--el-color-success);
}
.danger {
  color: var(--el-color-danger);
}
.metrics .danger {
  color: var(--el-color-danger);
}
.warn {
  color: var(--el-color-warning);
}
.section {
  font-size: 14px;
  margin: 16px 0 8px;
  display: flex;
  align-items: center;
  gap: 12px;
}
.section-actions {
  display: inline-flex;
  gap: 8px;
}
.muted {
  color: var(--el-text-color-placeholder);
}
.report-table {
  margin-bottom: 8px;
}
.residual-line {
  display: flex;
  gap: 24px;
  flex-wrap: wrap;
  padding: 8px 12px;
  margin-bottom: 8px;
  font-size: 13px;
  background: var(--el-fill-color-light);
  border-radius: var(--el-border-radius-base);
}
.vb-panel {
  padding: 10px 12px;
  margin-bottom: 12px;
  border: 1px solid var(--el-border-color-light);
  border-radius: var(--el-border-radius-base);
}
.vb-head {
  display: flex;
  gap: 20px;
  flex-wrap: wrap;
  align-items: center;
  font-size: 13px;
}
.vb-flag b {
  font-variant-numeric: tabular-nums;
}
.vb-flag.ok b {
  color: var(--el-color-success);
}
.vb-flag.bad b {
  color: var(--el-color-danger);
}
.vb-note {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.vb-note.bad {
  color: var(--el-color-danger);
}
.vb-plus {
  color: var(--el-color-success);
}
.vb-minus {
  color: var(--el-color-danger);
}
.vb-force {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  align-items: center;
  margin-top: 8px;
}
/* M129 重估两侧对照：与「余额分解」同族但单独成块——一个说余额怎么来的，一个说凭证与流水逐单对不对 */
.rv-panel {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--el-border-color-light);
}
.rv-head {
  display: flex;
  gap: 18px;
  flex-wrap: wrap;
  align-items: center;
  font-size: 13px;
}
.rv-title {
  font-weight: 600;
}
.rv-flag b,
.rv-head b {
  font-variant-numeric: tabular-nums;
}
.rv-flag.ok b {
  color: var(--el-color-success);
}
.rv-flag.bad b {
  color: var(--el-color-danger);
}
.rv-note {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin: 6px 0 8px;
}
.rv-actions {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 8px;
}
</style>
