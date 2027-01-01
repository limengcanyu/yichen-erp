<template>
  <el-card>
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <!-- 结存估值 -->
      <el-tab-pane label="结存估值" name="valuation">
        <div class="toolbar">
          <span class="field-label">截止日期</span>
          <el-date-picker v-model="valuationAsOf" type="date" value-format="YYYY-MM-DD"
            style="width: 150px; margin-right: 12px" @change="loadValuation" />
          <span class="field-label">仓库</span>
          <el-select v-model="valuationWarehouseId" clearable placeholder="全部仓库"
            style="width: 170px; margin-right: 12px" @change="loadValuation">
            <el-option v-for="w in warehouses" :key="w.id" :label="w.name!" :value="w.id!" />
          </el-select>
          <el-button @click="loadValuation">刷新</el-button>
          <el-button @click="openScope">记账范围自检</el-button>
          <span class="hint">点某一行进入该物料的成本明细账</span>
        </div>

        <el-row :gutter="16" class="metrics">
          <el-col :span="4">
            <el-card shadow="never"><div class="label">物料数 / 明细行</div>
              <div class="value">{{ valuation.materialCount || 0 }} / {{ valuation.lineCount || 0 }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">结存数量</div>
              <div class="value">{{ qty(valuation.totalQty) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">结存金额</div>
              <div class="value ok">¥ {{ money(valuation.totalAmount) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">已记账 / 不记账</div>
              <div class="value">¥ {{ money(valuation.bookedAmount) }}</div>
              <div class="sub">不记账净额 ¥ {{ money(valuation.neutralAmount) }} ·
                应记未记 ¥ {{ money(valuation.unbookedAmount) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">1405 库存商品余额</div>
              <div class="value">¥ {{ money(valuation.glAmount) }}</div>
              <div class="sub">其中期初 ¥ {{ money(valuation.openingGlAmount) }}</div></el-card>
          </el-col>
          <el-col :span="4">
            <el-card shadow="never"><div class="label">真正对账差异</div>
              <div class="value" :class="valuation.balanced ? 'ok' : 'danger'">
                {{ valuation.balanced ? '平' : money(valuation.bookedVariance) }}</div>
              <div class="sub">{{ valuation.balanced ? '已记账业务与总账一致' : '看下方说明' }}</div></el-card>
          </el-col>
        </el-row>

        <el-alert v-if="valuation.balanced === false" type="warning" show-icon :closable="false"
          style="margin-bottom: 12px"
          :title="`账面不平：真正差异 ¥ ${money(valuation.bookedVariance)}。口径为 1405 余额 − 期初 1405 − 已记账业务金额`"
          description="常见成因：期初库存没录、有人用凭证直接调 1405、成本重估的流水金额与凭证金额不一致、四舍五入。差异本身不代表数据坏了，但要能解释。" />

        <el-alert v-if="Number(valuation.neutralAmount) !== 0" type="info" show-icon :closable="false"
          style="margin-bottom: 12px" :title="neutralHintTitle" :description="neutralHintDesc" />

        <el-alert v-if="Number(valuation.unbookedAmount) !== 0" type="warning" show-icon :closable="false"
          style="margin-bottom: 12px" :title="unbookedHintTitle" :description="unbookedHintDesc" />

        <el-table :data="valuation.rows" v-loading="valuationLoading" border show-summary
          :summary-method="valuationSummary" class="report-table" @row-click="openLedgerOf" row-class-name="clickable">
          <el-table-column prop="materialCode" label="物料编码" width="118" fixed show-overflow-tooltip />
          <el-table-column prop="materialName" label="物料名称" min-width="150" fixed show-overflow-tooltip />
          <el-table-column prop="spec" label="规格" width="88" show-overflow-tooltip />
          <el-table-column prop="warehouseName" label="仓库" width="104" show-overflow-tooltip />
          <el-table-column prop="batchNo" label="批次" width="112" show-overflow-tooltip />
          <el-table-column label="非限制" width="88" align="right">
            <template #default="{ row }">{{ qty(row.qty) }}</template>
          </el-table-column>
          <el-table-column label="质检" width="78" align="right">
            <template #default="{ row }">{{ qty(row.qcQty) }}</template>
          </el-table-column>
          <el-table-column label="冻结" width="78" align="right">
            <template #default="{ row }">{{ qty(row.blockedQty) }}</template>
          </el-table-column>
          <el-table-column label="合计" width="88" align="right">
            <template #default="{ row }"><b>{{ qty(row.totalQty) }}</b></template>
          </el-table-column>
          <el-table-column label="成本单价" width="104" align="right">
            <template #default="{ row }">{{ dash(row.unitCost, price) }}</template>
          </el-table-column>
          <el-table-column label="结存金额" width="118" align="right">
            <template #default="{ row }">¥ {{ money(row.amount) }}</template>
          </el-table-column>
          <template #empty>
            <TableSkeleton v-if="valuationLoading" />
            <span v-else>截至该日期没有结存（已发完的批次不计入）</span>
          </template>
        </el-table>
        <div class="note">
          数量与金额由库存流水回放得出，<b>不读实时台账</b>，所以可以查任意历史日期。
          合计与「1405 库存商品」科目余额对账：<b>差异 = 1405 余额 − 期初 1405 − 流水回放金额</b>。
          期初 1405 来自期初余额凭证（不是库存变动），漏了它任何录过期初的账套都会显示不平。
        </div>
      </el-tab-pane>

      <!-- 成本明细账 -->
      <el-tab-pane label="成本明细账" name="ledger">
        <div class="toolbar">
          <span class="field-label">物料</span>
          <el-select v-model="ledgerMaterialId" filterable placeholder="选择物料"
            style="width: 240px; margin-right: 12px" @change="loadLedger">
            <el-option v-for="m in materials" :key="m.id" :label="`${m.code} ${m.name}`" :value="m.id!" />
          </el-select>
          <span class="field-label">仓库</span>
          <el-select v-model="ledgerWarehouseId" clearable placeholder="全部仓库"
            style="width: 150px; margin-right: 12px" @change="loadLedger">
            <el-option v-for="w in warehouses" :key="w.id" :label="w.name!" :value="w.id!" />
          </el-select>
          <span class="field-label">批次</span>
          <el-input v-model="ledgerBatchNo" clearable placeholder="全部批次"
            style="width: 130px; margin-right: 12px" @change="loadLedger" />
          <span class="field-label">区间</span>
          <el-date-picker v-model="ledgerRange" type="daterange" value-format="YYYY-MM-DD"
            start-placeholder="开始" end-placeholder="结束" style="width: 250px; margin-right: 12px"
            @change="loadLedger" />
          <el-button @click="loadLedger">查询</el-button>
        </div>

        <template v-if="ledger.materialId">
          <div class="ledger-title">
            {{ ledger.materialCode }} {{ ledger.materialName }}
            <span class="unit">单位：{{ ledger.unit || '-' }}</span>
            <span class="scope">
              {{ ledger.from }} ~ {{ ledger.to }}
              <template v-if="ledger.warehouseName"> · {{ ledger.warehouseName }}</template>
              <template v-if="ledger.batchNo"> · 批次 {{ ledger.batchNo }}</template>
              <template v-else> · 全部批次合并</template>
            </span>
          </div>

          <el-row :gutter="16" class="metrics">
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期初数量</div>
                <div class="value small">{{ qty(ledger.openingQty) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期初金额</div>
                <div class="value small">¥ {{ money(ledger.openingAmount) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期末数量</div>
                <div class="value small">{{ qty(ledger.closingQty) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">期末金额</div>
                <div class="value small ok">¥ {{ money(ledger.closingAmount) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">台账结存</div>
                <div class="value small">¥ {{ money(ledger.stockAmount) }}</div></el-card>
            </el-col>
            <el-col :span="4">
              <el-card shadow="never"><div class="label">账页 vs 台账</div>
                <div class="value small" :class="ledgerDiffZero ? 'ok' : 'danger'">
                  {{ ledgerDiffZero ? '一致' : money(ledger.amountDiff) }}</div></el-card>
            </el-col>
          </el-row>

          <el-alert v-if="!ledgerDiffZero" type="warning" show-icon :closable="false"
            style="margin-bottom: 12px"
            :title="`账页期末与台账不一致：数量差 ${qty(ledger.qtyDiff)}，金额差 ¥ ${money(ledger.amountDiff)}`"
            description="按同一物料同一仓库（同批次）比对，出现差异说明流水与台账不同步，需要核对。" />

          <el-table :data="ledger.lines" v-loading="ledgerLoading" border class="report-table" max-height="560">
            <el-table-column label="日期" width="160">
              <template #default="{ row }">{{ (row.transTime || '').replace('T', ' ').slice(0, 16) }}</template>
            </el-table-column>
            <el-table-column prop="docNo" label="单号" width="150" />
            <el-table-column label="类型" width="100">
              <template #default="{ row }">
                <span :class="dirClass(row.direction)">{{ row.transTypeName || row.transType }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="bizNo" label="业务单号" width="150" />
            <el-table-column label="入库" width="95" align="right">
              <template #default="{ row }">{{ row.direction === 'IN' ? qty(row.absQty) : '' }}</template>
            </el-table-column>
            <el-table-column label="出库" width="95" align="right">
              <template #default="{ row }">{{ row.direction === 'OUT' ? qty(row.absQty) : '' }}</template>
            </el-table-column>
            <el-table-column label="单价" width="105" align="right">
              <template #default="{ row }">{{ dash(row.unitCost, price) }}</template>
            </el-table-column>
            <el-table-column label="金额" width="120" align="right">
              <template #default="{ row }">
                <span :class="row.direction === 'ADJUST' ? 'warn' : ''">{{ money(row.costAmount) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="结存数量" width="105" align="right">
              <template #default="{ row }">{{ qty(row.balanceQty) }}</template>
            </el-table-column>
            <el-table-column label="结存金额" width="120" align="right">
              <template #default="{ row }"><b>{{ money(row.balanceAmount) }}</b></template>
            </el-table-column>
            <el-table-column label="结存单价" width="105" align="right">
              <template #default="{ row }">{{ dash(row.balanceUnitCost, price) }}</template>
            </el-table-column>
            <el-table-column label="状态" width="95">
              <template #default="{ row }">{{ statusText(row.stockStatus) }}</template>
            </el-table-column>
            <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
            <template #empty>
              <TableSkeleton v-if="ledgerLoading" />
              <span v-else>该区间没有流水（期初已包含区间之前的所有变动）</span>
            </template>
          </el-table>
          <div class="note">
            共 {{ ledger.lineCount || 0 }} 笔。金额方向按数量符号判定：入库为正、出库为负；
            <b>成本重估行不动物量，只调金额</b>（类型标橙、单价为空），所以那一行之后「结存单价」会跳变。
            结存数量与金额从期初开始逐笔累加，不取台账上的余额列。
          </div>
        </template>
        <el-empty v-else description="先选择一个物料" />
      </el-tab-pane>

      <!-- 台账核对（M88）：只纠正 inv_stock，不出凭证 -->
      <el-tab-pane label="台账核对" name="reconcile">
        <div class="toolbar">
          <el-button type="primary" :loading="reconcileLoading" @click="doPreview">开始核对</el-button>
          <el-button :disabled="reconcile.status !== 'PREVIEW'" :loading="reconcileLoading"
            @click="doApply">纠正选中行</el-button>
          <el-button :disabled="reconcile.status !== 'APPLIED'" :loading="reconcileLoading"
            @click="doRollback">反做</el-button>
          <span class="spacer" />
          <span class="hint" v-if="reconcile.docNo">
            {{ reconcile.docNo }} · {{ statusName(reconcile.status) }}
            <template v-if="reconcile.asOf"> · 核对于 {{ reconcile.asOf }}</template>
          </span>
        </div>

        <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px"
          title="本页只纠正库存台账（inv_stock）的数量与单价，不出凭证、不动流水、不动总账。差异根因在流水或记账侧时，请走库存修正 / M56 自检补账。" />

        <el-row :gutter="12" class="metrics">
          <el-col :span="6">
            <el-card shadow="never">
              <div class="label">台账金额</div>
              <div class="value small">{{ money(reconcile.totalStockAmount) }}</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never">
              <div class="label">流水回放金额</div>
              <div class="value small">{{ money(reconcile.totalReplayAmount) }}</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never">
              <div class="label">总账 1405/1403</div>
              <div class="value small">{{ money(reconcile.totalGlAmount) }}</div>
              <div class="sub" v-if="reconcile.glAvailable === false">财务未启用，按 0 计</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never">
              <div class="label">台账 − 回放（实时）</div>
              <div class="value small" :class="isZero(reconcile.afterDiffStockReplay) ? 'ok' : 'danger'">
                {{ money(reconcile.afterDiffStockReplay) }}
              </div>
              <div class="sub">
                落盘时 {{ money(reconcile.diffStockReplay) }} ·
                剩余 {{ reconcile.afterLineCount ?? 0 }} 行
              </div>
            </el-card>
          </el-col>
        </el-row>

        <div class="note" v-if="reconcile.remark">{{ reconcile.remark }}</div>
        <div class="note">
          「回放 − 总账」{{ money(reconcile.diffReplayGl) }} 本页不修：那是「有流水没记账」，
          走 M56 自检 / 补账；本页修完只保证「台账 = 回放」。
        </div>

        <el-table :data="reconcile.lines" v-loading="reconcileLoading" class="report-table" border
          size="small" max-height="520" @selection-change="onReconcileSelect">
          <el-table-column type="selection" width="44" :selectable="(row: any) => !!row.fixable" />
          <el-table-column prop="lineNo" label="#" width="52" />
          <el-table-column label="物料" min-width="170" show-overflow-tooltip>
            <template #default="{ row }">{{ row.materialCode }} {{ row.materialName }}</template>
          </el-table-column>
          <el-table-column prop="warehouseName" label="仓库" width="100" show-overflow-tooltip />
          <el-table-column prop="batchNo" label="批次" width="100" show-overflow-tooltip />
          <el-table-column label="台账 可发/质检/冻结" width="150" align="right">
            <template #default="{ row }">
              {{ qty(row.stockQty) }} / {{ qty(row.stockQcQty) }} / {{ qty(row.stockBlockedQty) }}
            </template>
          </el-table-column>
          <el-table-column label="回放 可发/质检/冻结" width="150" align="right">
            <template #default="{ row }">
              {{ qty(row.replayQty) }} / {{ qty(row.replayQcQty) }} / {{ qty(row.replayBlockedQty) }}
            </template>
          </el-table-column>
          <el-table-column label="台账金额" width="110" align="right">
            <template #default="{ row }">{{ money(row.stockAmount) }}</template>
          </el-table-column>
          <el-table-column label="回放金额" width="110" align="right">
            <template #default="{ row }">{{ money(row.replayAmount) }}</template>
          </el-table-column>
          <el-table-column label="类型" width="100">
            <template #default="{ row }">
              <el-tag :type="typeTag(row.diffType)" size="small">{{ typeName(row.diffType) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="改后 数量/单价" width="140" align="right">
            <template #default="{ row }">
              <span v-if="row.fixable">{{ qty(row.newQty) }} / {{ price(row.newPrice) }}</span>
              <span v-else class="warn">需人工</span>
            </template>
          </el-table-column>
          <el-table-column prop="remark" label="说明" min-width="240" show-overflow-tooltip />
        </el-table>
        <div class="note">
          只报告不修的三类：状态错位（要补状态转移流水）、台账独有（要走 M42 手工库存修正）、
          流水独有（补行要凭空定数量与单价）。
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- 记账范围自检（M56 类型级 / M57 单据级）：这是机制，不是报表 -->
    <el-drawer v-model="scopeVisible" title="记账范围自检" size="72%" @open="loadScope">
      <el-tabs v-model="scopeTab" @tab-change="onScopeTab">
      <el-tab-pane label="按类型" name="type">
      <div class="toolbar">
        <span class="field-label">区间</span>
        <el-date-picker v-model="scopeRange" type="daterange" value-format="YYYY-MM-DD"
          start-placeholder="开始" end-placeholder="结束" style="width: 260px; margin-right: 12px" />
        <el-button @click="loadScope">刷新</el-button>
        <span class="hint">沿用「结存估值」页签当前选中的仓库过滤</span>
      </div>

      <el-row :gutter="16" class="metrics">
        <el-col :span="6">
          <el-card shadow="never"><div class="label">已记账 / 不记账</div>
            <div class="value small">¥ {{ money(scope.bookedAmount) }} / ¥ {{ money(scope.neutralAmount) }}</div></el-card>
        </el-col>
        <el-col :span="6">
          <el-card shadow="never"><div class="label">只进损益（不动存货）</div>
            <div class="value small">¥ {{ money(scope.finOnlyAmount) }}</div>
            <div class="sub">有凭证、1405 无分录，不计入漏账</div></el-card>
        </el-col>
        <el-col :span="6">
          <el-card shadow="never"><div class="label">应记未记</div>
            <div class="value small" :class="Number(scope.unbookedAmount) === 0 ? 'ok' : 'danger'">
              ¥ {{ money(scope.unbookedAmount) }}</div></el-card>
        </el-col>
        <el-col :span="6">
          <el-card shadow="never"><div class="label">中性净额（全仓应恒为 0）</div>
            <div class="value small">
              {{ scope.neutralNetCheck === null || scope.neutralNetCheck === undefined
                ? '按仓库过滤时不判定' : `¥ ${money(scope.neutralNetCheck)}` }}</div></el-card>
        </el-col>
      </el-row>

      <el-alert v-if="(scope.unknownTypes || []).length" type="warning" show-icon :closable="false"
        style="margin-bottom: 12px"
        :title="`有 ${(scope.unknownTypes || []).length} 个类型没登记记账口径：${(scope.unknownTypes || []).join('、')}`"
        description="未登记类型一律按「应记未记」处理（宁可见红，不可静默隐藏）。请到 TransTypeScope 补上口径与中文名，否则这类流水会一直被算成漏账。" />

      <el-table :data="scope.rows" v-loading="scopeLoading" border class="report-table" max-height="520">
        <el-table-column prop="transType" label="类型码" width="150" />
        <el-table-column label="名称" width="130">
          <template #default="{ row }">
            <span :class="row.transTypeName ? '' : 'warn'">{{ row.transTypeName || '未登记' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="口径" width="110">
          <template #default="{ row }">
            <el-tag :type="scopeTagType(row.scope)" size="small" effect="plain">{{ scopeText(row.scope) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="笔数" width="80" align="right">
          <template #default="{ row }">{{ row.lineCount || 0 }}</template>
        </el-table-column>
        <el-table-column label="数量" width="110" align="right">
          <template #default="{ row }">{{ qty(row.qty) }}</template>
        </el-table-column>
        <el-table-column label="带符号金额" min-width="130" align="right">
          <template #default="{ row }">¥ {{ money(row.amount) }}</template>
        </el-table-column>
        <template #empty>
          <TableSkeleton v-if="scopeLoading" />
          <span v-else>该区间没有库存流水</span>
        </template>
      </el-table>
      <div class="note">{{ scope.note || '' }}</div>
      </el-tab-pane>

      <!-- M57 单据级：把「不平」落到具体单据；M131 起对「缺凭证 / 凭证已作废」提供重记账 -->
      <el-tab-pane label="按单据" name="doc">
        <div class="toolbar">
          <span class="field-label">截止日</span>
          <el-date-picker v-model="gapAsOf" type="date" value-format="YYYY-MM-DD"
            style="width: 150px; margin-right: 12px" />
          <span class="field-label">业务族</span>
          <el-select v-model="gapFamily" clearable placeholder="全部" style="width: 150px; margin-right: 12px"
            @change="loadGap">
            <el-option v-for="f in gapFamilies" :key="f.value" :label="f.label" :value="f.value" />
          </el-select>
          <el-button @click="loadGap">刷新</el-button>
          <el-button type="primary" plain :disabled="!gapRepairableCount || rebookLoading" :loading="rebookLoading"
            @click="rebookAll">
            一键重记账（{{ gapRepairableCount }} 张）
          </el-button>
          <span class="hint">缺凭证 / 凭证已作废可一键重记账；金额不一致、无库存流水要人去核</span>
        </div>

        <el-alert v-if="rebookResult" :title="rebookResult.message" :type="rebookResult.failed ? 'warning' : 'success'"
          :closable="true" show-icon style="margin-bottom: 12px" @close="rebookResult = null">
          <div v-for="item in rebookResult.items || []" :key="(item.docNo || '') + (item.result || '')" class="hint">
            {{ item.docNo }} · {{ rebookResultName(item.result) }}
            <span v-if="item.carriedFrom" class="carried-tag">
              跨期：原 {{ item.carriedFrom }} 已关账 → 记入 {{ item.carriedTo }}
            </span>
            <span v-if="item.voucherDocNo"> · 新凭证 {{ item.voucherDocNo }}</span>
            <span v-if="item.reason"> · {{ item.reason }}</span>
          </div>
        </el-alert>

        <el-row :gutter="16" class="metrics">
          <el-col :span="7">
            <el-card shadow="never"><div class="label">单据级缺口（总账 − 库存）</div>
              <div class="value small" :class="gapDiffZero ? 'ok' : 'danger'">¥ {{ money(gap.gapAmount) }}</div></el-card>
          </el-col>
          <el-col :span="8">
            <el-card shadow="never"><div class="label">与估值页差异是否一致</div>
              <div class="value small">
                <template v-if="gap.bookedVariance === null || gap.bookedVariance === undefined">
                  按族过滤时不比对
                </template>
                <template v-else>
                  <span :class="gap.reconciled ? 'ok' : 'danger'">
                    {{ gap.reconciled ? '一致' : '不一致' }}（估值 ¥ {{ money(gap.bookedVariance) }}）
                  </span>
                </template>
              </div></el-card>
          </el-col>
          <el-col :span="9">
            <el-card shadow="never"><div class="label">参与对账 / 一致 / 有差异</div>
              <div class="value small">
                {{ gap.docCount || 0 }} 张单 · 一致 {{ gap.matchedCount || 0 }} · 差异 {{ gap.mismatchedCount || 0 }}
              </div></el-card>
          </el-col>
        </el-row>

        <el-table :data="gap.buckets" border class="report-table" style="margin-bottom: 12px">
          <el-table-column label="分类" width="140">
            <template #default="{ row }">
              <el-tag :type="gapTagType(row.status)" size="small" effect="plain">{{ row.statusName }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="单据数" width="90" align="right">
            <template #default="{ row }">{{ row.docCount || 0 }}</template>
          </el-table-column>
          <el-table-column label="库存金额" width="150" align="right">
            <template #default="{ row }">¥ {{ money(row.invAmount) }}</template>
          </el-table-column>
          <el-table-column label="凭证金额" width="150" align="right">
            <template #default="{ row }">¥ {{ money(row.glAmount) }}</template>
          </el-table-column>
          <el-table-column label="差（总账 − 库存）" min-width="160" align="right">
            <template #default="{ row }">
              <span :class="Math.abs(Number(row.diff || 0)) < 0.01 ? 'ok' : 'danger'">{{ diffText(row.diff) }}</span>
            </template>
          </el-table-column>
        </el-table>

        <el-table :data="gap.rows" v-loading="gapLoading" border class="report-table" max-height="400">
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <el-tag :type="gapTagType(row.status)" size="small" effect="plain">{{ row.statusName }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="familyName" label="业务族" width="120" />
          <el-table-column label="单据号" min-width="170">
            <template #default="{ row }">
              <span v-if="row.bizNo" class="mono">{{ row.bizNo }}</span>
              <span v-else class="hint">（按族汇总）</span>
            </template>
          </el-table-column>
          <el-table-column label="库存" width="130" align="right">
            <template #default="{ row }">¥ {{ money(row.invAmount) }}</template>
          </el-table-column>
          <el-table-column label="凭证" width="130" align="right">
            <template #default="{ row }">¥ {{ money(row.glAmount) }}</template>
          </el-table-column>
          <el-table-column label="差" width="130" align="right">
            <template #default="{ row }">
              <span :class="Math.abs(Number(row.diff || 0)) < 0.01 ? 'ok' : 'danger'">{{ diffText(row.diff) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="凭证号 / 状态" min-width="170">
            <template #default="{ row }">
              <span class="mono">{{ row.voucherNos || '-' }}</span>
              <span v-if="row.voucherStatus" class="hint"> · {{ row.voucherStatus }}</span>
            </template>
          </el-table-column>
          <el-table-column label="重记账" width="118" fixed="right">
            <template #default="{ row }">
              <span v-if="row.rebookedVoucherNo" class="hint mono">{{ row.rebookedVoucherNo }}</span>
              <el-button v-else-if="row.repairable" link type="primary" :loading="rebookLoading"
                @click="rebookOne(row)">重记账</el-button>
              <span v-else class="hint">-</span>
            </template>
          </el-table-column>
          <template #empty>
            <TableSkeleton v-if="gapLoading" />
            <span v-else>截至该日期没有缺口单据</span>
          </template>
        </el-table>
        <div v-if="gap.truncated" class="hint">明细已截断，分档汇总仍是全量。</div>
        <div class="note">{{ gap.note || '' }}</div>
      </el-tab-pane>
      </el-tabs>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { materialApi, type BaseData } from '@/api/base'
import { warehouseApi } from '@/api/inventory'
import { money, price, qty } from '@/utils/format'
import {
  costLedgerReport, transScopeReport, valuationReport, voucherGapReport, stockGapRebook,
  applyLedgerReconcile, latestLedgerReconcile, previewLedgerReconcile, rollbackLedgerReconcile,
  type CostLedgerResponse, type TransScopeResponse, type ValuationResponse, type VoucherGapResponse,
  type VoucherGapRow, type StockGapRebookResult,
  type LedgerReconcileLine, type LedgerReconcileView
} from '@/api/report'

const activeTab = ref('valuation')
const valuationLoading = ref(false)
const ledgerLoading = ref(false)

const materials = ref<BaseData[]>([])
const warehouses = ref<any[]>([])

const valuationAsOf = ref(fmt(new Date()))
const valuationWarehouseId = ref<string>()
const valuation = ref<ValuationResponse>({})

const ledgerMaterialId = ref<string>()
const ledgerWarehouseId = ref<string>()
const ledgerBatchNo = ref('')
const ledgerRange = ref<string[]>(defaultRange(90))
const ledger = ref<CostLedgerResponse>({})

const scopeVisible = ref(false)
const scopeTab = ref('type')
const scopeLoading = ref(false)
const scopeRange = ref<string[]>(defaultRange(30))
const scope = ref<TransScopeResponse>({})

// M57 单据级缺口
const gapLoading = ref(false)
const gapAsOf = ref(fmt(new Date()))
const gapFamily = ref<string>()
const gap = ref<VoucherGapResponse>({})
const gapFamilies = [
  { value: 'PURCHASE_RECEIVE', label: '采购入库' },
  { value: 'PURCHASE_RETURN', label: '采购退货' },
  { value: 'SALES_DELIVERY', label: '销售出库' },
  { value: 'SALES_RETURN', label: '销售退货' },
  { value: 'PRODUCTION', label: '生产领料 / 完工' },
  { value: 'INV_CHECK', label: '库存盘点' },
  { value: 'MANUAL_ADJUST', label: '库存修正' },
  { value: 'COST_ADJUST', label: '成本重估' }
]
const gapDiffZero = computed(() => Math.abs(Number(gap.value.gapAmount ?? 0)) < 0.01)
// M131 重记账
const rebookLoading = ref(false)
const rebookResult = ref<StockGapRebookResult | null>(null)
const gapRepairableCount = computed(() => (gap.value.rows || [])
  .filter(r => r.repairable && !r.rebookedVoucherNo).length)

// M88 库存台账核对
const reconcileLoading = ref(false)
const reconcile = ref<LedgerReconcileView>({ lines: [] })
const reconcilePicked = ref<LedgerReconcileLine[]>([])

const RECONCILE_TYPES: Record<string, { name: string; tag: string }> = {
  QTY_ONLY: { name: '数量差', tag: 'warning' },
  AMOUNT_ONLY: { name: '金额差', tag: 'warning' },
  STATUS_MISMATCH: { name: '状态错位', tag: 'danger' },
  ORPHAN_STOCK: { name: '台账独有', tag: 'info' },
  MISSING_STOCK: { name: '流水独有', tag: 'info' }
}

function typeName(t?: string) {
  return (t && RECONCILE_TYPES[t]?.name) || t || ''
}

function typeTag(t?: string) {
  return ((t && RECONCILE_TYPES[t]?.tag) || 'info') as any
}

function statusName(s?: string) {
  if (s === 'PREVIEW') return '待纠正'
  if (s === 'APPLIED') return '已纠正'
  if (s === 'REVERSED') return '已反做'
  return s || ''
}

function isZero(v?: number) {
  return Math.abs(Number(v ?? 0)) < 0.01
}

function onReconcileSelect(rows: LedgerReconcileLine[]) {
  reconcilePicked.value = rows
}

async function loadReconcileLatest() {
  reconcileLoading.value = true
  try {
    reconcile.value = (await latestLedgerReconcile()) as any
  } catch (e: any) {
    ElMessage.error(e?.message || '加载最近核对单失败')
  } finally {
    reconcileLoading.value = false
  }
}

async function doPreview() {
  reconcileLoading.value = true
  try {
    reconcile.value = (await previewLedgerReconcile()) as any
    const n = Number(reconcile.value.lineCount ?? 0)
    if (n === 0) ElMessage.success('三本账已一致，无需纠正')
    else ElMessage.warning(`发现 ${n} 行差异，其中可修 ${reconcile.value.fixableCount ?? 0} 行`)
  } catch (e: any) {
    ElMessage.error(e?.message || '核对失败')
  } finally {
    reconcileLoading.value = false
  }
}

async function doApply() {
  const id = reconcile.value.id
  if (!id) return
  const ids = reconcilePicked.value.map(r => r.id).filter((v): v is string => !!v)
  const tip = ids.length
    ? `将纠正选中的 ${ids.length} 行台账（只改数量与单价，不出凭证）。`
    : `将纠正本单全部可修行（${reconcile.value.fixableCount ?? 0} 行，只改数量与单价，不出凭证）。`
  try {
    await ElMessageBox.confirm(tip, '执行纠正', { type: 'warning' })
  } catch {
    return
  }
  reconcileLoading.value = true
  try {
    reconcile.value = (await applyLedgerReconcile(id, ids.length ? ids : undefined)) as any
    reconcilePicked.value = []
    ElMessage.success('已纠正，台账已按流水回放归位')
  } catch (e: any) {
    ElMessage.error(e?.message || '纠正失败')
  } finally {
    reconcileLoading.value = false
  }
}

async function doRollback() {
  const id = reconcile.value.id
  if (!id) return
  try {
    await ElMessageBox.confirm('将把本单纠正过的台账改回纠正前的值，确认反做？', '反做', { type: 'warning' })
  } catch {
    return
  }
  reconcileLoading.value = true
  try {
    reconcile.value = (await rollbackLedgerReconcile(id)) as any
    reconcilePicked.value = []
    ElMessage.success('已反做')
  } catch (e: any) {
    ElMessage.error(e?.message || '反做失败')
  } finally {
    reconcileLoading.value = false
  }
}

const ledgerDiffZero = computed(() => {
  // 阈值取 1 分钱：结存金额是 4 位小数，成本单价也是 4 位，多批次「入库取整 + 出库累加」会留下厘级尾差；
  // 用 0.0001 会把 0.004 这种尾差判成「账实不符」，而界面上 money() 只显示两位 → 弹「金额差 ¥0.00」的警告。
  const d = Number(ledger.value.amountDiff ?? 0)
  return Math.abs(d) < 0.01
})

function fmt(d: Date) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
function defaultRange(days: number) {
  const end = new Date()
  const start = new Date(end.getTime() - days * 86400000)
  return [fmt(start), fmt(end)]
}
/** 单价为空（成本重估行 / 结存为 0）时不显示 0，用短横线 */
function dash(v: unknown, fn: (x: unknown) => string) {
  return v === null || v === undefined ? '-' : fn(v)
}
function dirClass(direction?: string) {
  return direction === 'IN' ? 'dir-in' : direction === 'OUT' ? 'dir-out' : 'warn'
}
function statusText(s?: string) {
  return s === 'QC' ? '质检' : s === 'BLOCKED' ? '冻结' : s ? '非限制' : '-'
}

async function loadValuation() {
  valuationLoading.value = true
  try {
    valuation.value = await valuationReport({
      asOf: valuationAsOf.value || undefined,
      warehouseId: valuationWarehouseId.value
    }) as any as ValuationResponse
  } finally { valuationLoading.value = false }
}

/** 不记账（中性）桶的提示文案：调拨与状态转移成对 ±、净额恒 0，不算漏账 */
const neutralHintTitle = computed(
  () => '其中 ¥ ' + money(valuation.value.neutralAmount) + ' 属于不记账的调拨 / 库存状态转移'
)
const neutralHintDesc = computed(() =>
  '同一物料成对 ±、合计恒 0（搬仓库、换质量状态都不改变存货总额，SAP 的 311/312、321/322 同样不产生 FI 凭证），'
  + '所以单列成桶、不算漏账。按仓库过滤时只会看到一对腿里的一条，因此这里可能不为 0；全仓口径下才恒为 0。')

/** 应记未记：正常应为 0，不为 0 基本等于「有新类型忘了登记记账口径」 */
const unbookedHintTitle = computed(
  () => '有 ¥ ' + money(valuation.value.unbookedAmount) + ' 的库存变动应记未记'
)
const unbookedHintDesc = computed(() =>
  '这部分不参与上面的对账判定，全口径差异（含这部分）为 ¥ ' + money(valuation.value.variance) + '。'
  + '正常情况下这里应该是 0：采购入库、销售出库、成本重估、生产领料 / 完工入库、盘点盈亏与手工修正都已记账。'
  + '不为 0 通常意味着出现了没登记记账口径的新类型，点「记账范围自检」可以看到是哪个。')

function scopeText(s?: string) {
  if (s === 'BOOKED') return '已记账'
  if (s === 'NEUTRAL') return '不记账'
  // M89 第四桶：有凭证但不动存货，单独显示——并到「应记未记」会让页面天天喊有 N 元没记账
  if (s === 'FIN_ONLY') return '只进损益'
  return '应记未记'
}
function scopeTagType(s?: string) {
  if (s === 'BOOKED') return 'success'
  if (s === 'NEUTRAL') return 'info'
  if (s === 'FIN_ONLY') return 'primary'
  return 'warning'
}
function openScope() {
  scopeVisible.value = true
}

/** M57：单据级缺口对账 */
async function loadGap() {
  gapLoading.value = true
  try {
    gap.value = await voucherGapReport({
      asOf: gapAsOf.value || undefined,
      family: gapFamily.value || undefined
    }) as any as VoucherGapResponse
  } finally { gapLoading.value = false }
}

/** 重记账结果码转中文（与后端 CREATED/SKIPPED/SKIPPED_ZERO/FAILED 对齐） */
function rebookResultName(result?: string) {
  if (result === 'CREATED') return '已重记账'
  if (result === 'SKIPPED') return '跳过'
  if (result === 'SKIPPED_ZERO') return '跳过（0 金额）'
  if (result === 'FAILED') return '失败'
  return result || ''
}

/** 重记账成功后缺口与估值都要重拉：补了凭证，两个报表的差异必须同步收敛 */
async function afterRebook(result: StockGapRebookResult) {
  rebookResult.value = result
  if (result.repaired) {
    ElMessage.success(result.message || '重记账完成')
  }
  await loadGap()
  await loadValuation()
}

async function rebookOne(row: VoucherGapRow) {
  rebookLoading.value = true
  try {
    const result = await stockGapRebook({ asOf: gapAsOf.value || undefined, docNos: row.bizNo ? [row.bizNo] : [] })
    await afterRebook(result as any as StockGapRebookResult)
  } finally { rebookLoading.value = false }
}

async function rebookAll() {
  const docs = (gap.value.rows || []).filter(r => r.repairable && !r.rebookedVoucherNo)
  if (!docs.length) {
    ElMessage.info('当前没有可重记账的缺口单据')
    return
  }
  await ElMessageBox.confirm(
    `将对 ${docs.length} 张单重记账：凭证已作废的照抄原凭证重出，缺凭证的按业务族模板重出。` +
    `原作废凭证保留作废记录、库存不动。原期间已关账的单会自动记入当期，并在凭证备注里写明原期间与原单号。` +
    `是否继续？`, '批量重记账', { type: 'warning' })
  rebookLoading.value = true
  try {
    const result = await stockGapRebook({
      asOf: gapAsOf.value || undefined,
      docNos: docs.map(r => r.bizNo || '').filter(Boolean)
    })
    await afterRebook(result as any as StockGapRebookResult)
  } finally { rebookLoading.value = false }
}

function gapTagType(s?: string) {
  if (s === 'MISSING') return 'warning'
  if (s === 'VOIDED') return 'danger'
  if (s === 'AMOUNT_DIFF') return 'warning'
  if (s === 'ORPHAN') return 'primary'
  if (s === 'UNKEYED') return 'info'
  return 'success'
}

/** 差额不把负号糊在金额上：说清「总账比库存少 / 多」（与 M55 的 diffText 同一口径） */
function diffText(v?: number | null) {
  const n = Number(v ?? 0)
  if (Math.abs(n) < 0.01) return '一致'
  return n < 0 ? '总账少 ¥ ' + money(Math.abs(n)) : '总账多 ¥ ' + money(n)
}

/** 切到「按单据」页签时才拉缺口：打开抽屉默认只查类型级，别让两个接口一起打 */
function onScopeTab(name: string | number) {
  if (name === 'doc') loadGap()
}

async function loadScope() {
  if (scopeTab.value === 'doc') {
    return loadGap()
  }
  scopeLoading.value = true
  try {
    scope.value = await transScopeReport({
      from: scopeRange.value?.[0] || undefined,
      to: scopeRange.value?.[1] || undefined,
      // 沿用估值页签的仓库过滤：此时中性净额不给数字（调拨一对腿被拆开）
      warehouseId: valuationWarehouseId.value
    }) as any as TransScopeResponse
  } finally { scopeLoading.value = false }
}

function valuationSummary({ columns, data }: any) {
  return columns.map((col: any, i: number) => {
    const label = col.label || ''
    if (i === 0) return '合计'
    if (label === '非限制') return qty(data.reduce((s: number, r: any) => s + Number(r.qty || 0), 0))
    if (label === '质检') return qty(data.reduce((s: number, r: any) => s + Number(r.qcQty || 0), 0))
    if (label === '冻结') return qty(data.reduce((s: number, r: any) => s + Number(r.blockedQty || 0), 0))
    if (label === '合计') return qty(data.reduce((s: number, r: any) => s + Number(r.totalQty || 0), 0))
    if (label === '结存金额') return money(data.reduce((s: number, r: any) => s + Number(r.amount || 0), 0))
    return ''
  })
}

async function loadLedger() {
  if (!ledgerMaterialId.value) {
    ledger.value = {}
    return
  }
  ledgerLoading.value = true
  try {
    ledger.value = await costLedgerReport({
      materialId: ledgerMaterialId.value,
      warehouseId: ledgerWarehouseId.value,
      batchNo: ledgerBatchNo.value || undefined,
      from: ledgerRange.value?.[0] || undefined,
      to: ledgerRange.value?.[1] || undefined
    }) as any as CostLedgerResponse
  } finally { ledgerLoading.value = false }
}

function openLedgerOf(row: any) {
  ledgerMaterialId.value = row.materialId
  ledgerWarehouseId.value = row.warehouseId
  ledgerBatchNo.value = row.batchNo && row.batchNo !== 'DEFAULT' ? row.batchNo : ''
  activeTab.value = 'ledger'
  loadLedger()
}

function onTabChange(name: string | number) {
  if (name === 'valuation' && !valuation.value.rows) loadValuation()
  if (name === 'ledger' && ledgerMaterialId.value && !ledger.value.materialId) loadLedger()
  if (name === 'reconcile' && !reconcile.value.asOf) loadReconcileLatest()
}

onMounted(async () => {
  loadValuation()
  try {
    const r: any = await materialApi.list({ pageNum: 1, pageSize: 500 })
    materials.value = r.records || []
  } catch { /* 物料列表失败不阻塞报表本体 */ }
  try {
    const r: any = await warehouseApi.list({ pageNum: 1, pageSize: 100 })
    warehouses.value = r.records || []
  } catch { ElMessage.warning('仓库列表加载失败，仓库筛选不可用') }
})
</script>

<style scoped>
.toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; margin-bottom: 16px; }
.spacer { flex: 1; }
.field-label { color: #606266; font-size: 13px; margin-right: 8px; }
.metrics { margin-bottom: 16px; }
.metrics .el-card { text-align: center; }
.label { color: #909399; font-size: 13px; }
.value { margin-top: 6px; font-size: 22px; font-weight: 600; }
.value.small { font-size: 18px; }
.value.ok { color: #67c23a; }
.value.danger { color: #f56c6c; }
.metrics .sub { margin-top: 4px; font-size: 11px; color: var(--text-secondary, #909399); }
.report-table { width: 100%; }
:deep(.clickable) { cursor: pointer; }
.ledger-title { font-weight: 600; color: #303133; margin-bottom: 12px; }
.ledger-title .unit, .ledger-title .scope { margin-left: 12px; font-weight: 400; font-size: 12px; color: #909399; }
.dir-in { color: #67c23a; }
.dir-out { color: #f56c6c; }
.warn { color: #e6a23c; font-weight: 600; }
.danger { color: #f56c6c; }
.note { margin-top: 12px; color: #909399; font-size: 12px; line-height: 1.7; }
.hint { margin-left: auto; color: #909399; font-size: 12px; }
.carried-tag { color: #e6a23c; }
</style>
