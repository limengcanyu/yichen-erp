<template>
  <el-card class="sum-card">
    <template #header>
      <div class="card-head">
        <span class="card-title">固定资产台账</span>
        <span class="card-sub">在用资产的账面全貌，原值 − 累计折旧 = 净值</span>
        <el-button link :loading="summaryLoading" @click="loadSummary">刷新</el-button>
      </div>
    </template>

    <div v-loading="summaryLoading" class="metrics">
      <div class="metric">
        <div class="m-label">在用资产</div>
        <div class="m-value">{{ summary?.assetCount || 0 }} <span class="m-unit">台</span></div>
      </div>
      <div class="metric">
        <div class="m-label">原值合计</div>
        <div class="m-value">¥ {{ $money(summary?.totalOriginalValue || 0) }}</div>
      </div>
      <div class="metric">
        <div class="m-label">累计折旧</div>
        <div class="m-value warn">¥ {{ $money(summary?.totalAccumulated || 0) }}</div>
      </div>
      <div class="metric">
        <div class="m-label">账面净值</div>
        <div class="m-value good">¥ {{ $money(summary?.totalNetBookValue || 0) }}</div>
      </div>
    </div>

    <div v-if="summary && summary.byCategory && summary.byCategory.length" class="cat-grid">
      <div v-for="c in summary.byCategory" :key="c.key" class="cat-item">
        <div class="cat-head">
          <span class="cat-name">{{ CATEGORY[c.key || ''] || c.key }}</span>
          <span class="cat-count">{{ c.count }} 台</span>
        </div>
        <div class="cat-line">
          <span class="cat-label">原值</span>
          <span>¥ {{ $money(c.originalValue || 0) }}</span>
        </div>
        <div class="cat-line">
          <span class="cat-label">净值</span>
          <span class="good">¥ {{ $money(c.netBookValue || 0) }}</span>
        </div>
      </div>
    </div>
  </el-card>

  <el-card class="list-card">
    <div class="toolbar">
      <el-input
        v-model="query.keyword" placeholder="编号 / 名称 / 规格" clearable
        style="width: 200px" @keyup.enter="search" @clear="search"
      />
      <el-select v-model="query.assetCategory" placeholder="全部类别" clearable style="width: 130px" @change="search">
        <el-option v-for="(label, key) in CATEGORY" :key="key" :label="label" :value="key" />
      </el-select>
      <el-select v-model="query.status" placeholder="全部状态" clearable style="width: 120px" @change="search">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="在用" value="IN_USE" />
        <el-option label="已处置" value="DISPOSED" />
      </el-select>
      <el-button type="primary" plain @click="search">查询</el-button>
      <el-button @click="reset">重置</el-button>
      <div class="spacer" />
      <el-button v-if="hasPerm('fin:asset:write')" type="primary" @click="openCreate">新建卡片</el-button>
      <el-button v-if="hasPerm('fin:asset:depreciate')" @click="openDepreciation">月度折旧</el-button>
    </div>

    <el-table :data="rows" v-loading="loading" border>
      <el-table-column prop="docNo" label="资产编号" width="150" />
      <el-table-column prop="assetName" label="资产名称" min-width="140">
        <template #default="{ row }">
          <div class="name">{{ row.assetName }}</div>
          <div v-if="row.spec" class="sub">{{ row.spec }}</div>
        </template>
      </el-table-column>
      <el-table-column label="类别" width="92">
        <template #default="{ row }">{{ CATEGORY[row.assetCategory] || row.assetCategory || '-' }}</template>
      </el-table-column>
      <el-table-column prop="deptName" label="使用部门" width="110">
        <template #default="{ row }">{{ row.deptName || '-' }}</template>
      </el-table-column>
      <el-table-column label="启用日" width="104">
        <template #default="{ row }">{{ row.inServiceDate || '-' }}</template>
      </el-table-column>
      <el-table-column label="原值" width="120" align="right">
        <template #default="{ row }">¥ {{ $money(row.originalValue || 0) }}</template>
      </el-table-column>
      <el-table-column label="累计折旧" width="120" align="right">
        <template #default="{ row }">
          <span :class="{ warn: Number(row.accumulatedDepreciation) > 0 }">
            ¥ {{ $money(row.accumulatedDepreciation || 0) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="净值" width="120" align="right">
        <template #default="{ row }">
          <span v-if="row.status === 'DRAFT'" class="muted">启用后生成</span>
          <span v-else class="good">¥ {{ $money(row.netBookValue || 0) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="折旧进度" width="140">
        <template #default="{ row }">
          <template v-if="row.status === 'IN_USE'">
            <el-progress
              :percentage="progress(row)" :stroke-width="6"
              :status="Number(row.remainingMonths) === 0 ? 'success' : undefined"
            />
            <div class="sub">{{ row.depreciatedMonths || 0 }} / {{ row.usefulLifeMonths || 0 }} 个月</div>
          </template>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="88">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small" effect="plain">{{ statusText(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">明细</el-button>
          <template v-if="row.status === 'DRAFT' && hasPerm('fin:asset:write')">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="success" @click="onActivate(row)">启用</el-button>
            <el-button link type="danger" @click="onDelete(row)">删除</el-button>
          </template>
          <el-button
            v-if="row.status === 'IN_USE' && hasPerm('fin:asset:dispose')"
            link type="danger" @click="onDispose(row)"
          >报废</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <span v-if="!loading">暂无资产卡片</span>
      </template>
    </el-table>

    <div class="pager">
      <el-pagination
        v-model:current-page="query.pageNum" v-model:page-size="query.pageSize"
        :total="total" :page-sizes="[10, 20, 50]" layout="total, sizes, prev, pager, next"
        @current-change="load" @size-change="load"
      />
    </div>
  </el-card>

  <!-- 新建 / 编辑 -->
  <el-dialog v-model="formVisible" :title="form.id ? '编辑资产卡片' : '新建资产卡片'" width="640px">
    <el-form :model="form" label-width="96px">
      <el-row :gutter="12">
        <el-col :span="12">
          <el-form-item label="资产名称" required>
            <el-input v-model="form.assetName" placeholder="如：数控车床" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="资产类别" required>
            <el-select v-model="form.assetCategory" style="width: 100%">
              <el-option v-for="(label, key) in CATEGORY" :key="key" :label="label" :value="key" />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="规格型号">
            <el-input v-model="form.spec" placeholder="如：CK6136" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="使用部门">
            <el-input v-model="form.deptName" placeholder="如：机加工车间" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="存放地点">
            <el-input v-model="form.location" placeholder="如：一号厂房" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="取得方式">
            <el-select v-model="form.acquireType" style="width: 100%">
              <el-option label="外购" value="PURCHASE" />
              <el-option label="自建" value="SELF_BUILT" />
              <el-option label="投资投入" value="INVEST" />
              <el-option label="接受捐赠" value="DONATE" />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="取得日期" required>
            <el-date-picker v-model="form.acquireDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="供应商">
            <el-input v-model="form.supplierName" placeholder="选填" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="原值" required>
            <el-input-number v-model="form.originalValue" :min="0" :precision="2" :step="1000" style="width: 100%" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="残值率">
            <el-input-number
              v-model="form.residualRate" :min="0" :max="1" :precision="4" :step="0.01" style="width: 100%"
            />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="使用月数" required>
            <el-input-number v-model="form.usefulLifeMonths" :min="1" :max="600" :precision="0" :step="12" style="width: 100%" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="外部单号">
            <el-input v-model="form.externalNo" placeholder="选填，对接外部系统用" />
          </el-form-item>
        </el-col>
        <el-col :span="24">
          <el-form-item label="备注">
            <el-input v-model="form.remark" type="textarea" :rows="2" />
          </el-form-item>
        </el-col>
      </el-row>
      <div class="form-tip">
        月折旧额 = 原值 ×（1 − 残值率）÷ 使用月数，在点「启用」时定格并落购入凭证（借 1601 固定资产 / 贷 1002 银行存款）。
        卡片创建后仍是草稿，不产生任何凭证。
      </div>
    </el-form>
    <template #footer>
      <el-button @click="formVisible = false">取消</el-button>
      <el-button type="primary" :loading="saving" @click="onSave">保存</el-button>
    </template>
  </el-dialog>

  <!-- 明细抽屉 -->
  <el-drawer v-model="detailVisible" title="资产明细" size="620px">
    <template v-if="detail?.asset">
      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="资产编号">{{ detail.asset.docNo }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ statusText(detail.asset.status) }}</el-descriptions-item>
        <el-descriptions-item label="资产名称">{{ detail.asset.assetName }}</el-descriptions-item>
        <el-descriptions-item label="类别">{{ CATEGORY[detail.asset.assetCategory || ''] || '-' }}</el-descriptions-item>
        <el-descriptions-item label="原值">¥ {{ $money(detail.asset.originalValue || 0) }}</el-descriptions-item>
        <el-descriptions-item label="残值">
          ¥ {{ $money(detail.asset.residualValue || 0) }}
          （{{ rate(detail.asset.residualRate) }}）
        </el-descriptions-item>
        <el-descriptions-item label="月折旧额">¥ {{ $money(detail.asset.monthlyDepreciation || 0) }}</el-descriptions-item>
        <el-descriptions-item label="使用月数">{{ detail.asset.usefulLifeMonths }} 个月</el-descriptions-item>
        <el-descriptions-item label="累计折旧">¥ {{ $money(detail.asset.accumulatedDepreciation || 0) }}</el-descriptions-item>
        <el-descriptions-item label="账面净值">¥ {{ $money(detail.asset.netBookValue || 0) }}</el-descriptions-item>
        <el-descriptions-item label="购入凭证">{{ detail.asset.voucherNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="启用日期">{{ detail.asset.inServiceDate || '-' }}</el-descriptions-item>
        <el-descriptions-item v-if="detail.asset.status === 'DISPOSED'" label="处置日">
          {{ detail.asset.disposalDate || '-' }}
        </el-descriptions-item>
        <el-descriptions-item v-if="detail.asset.status === 'DISPOSED'" label="处置凭证">
          {{ detail.asset.disposalVoucherNo || '-' }}
        </el-descriptions-item>
      </el-descriptions>

      <div class="drawer-title">折旧记录（{{ detail.depreciations?.length || 0 }} 期）</div>
      <el-table :data="detail.depreciations || []" border size="small" max-height="360">
        <el-table-column prop="period" label="期间" width="90" />
        <el-table-column label="折旧额" width="110" align="right">
          <template #default="{ row }">¥ {{ $money(row.depreciationAmount || 0) }}</template>
        </el-table-column>
        <el-table-column label="累计折旧" width="110" align="right">
          <template #default="{ row }">¥ {{ $money(row.accumulatedAfter || 0) }}</template>
        </el-table-column>
        <el-table-column label="净值" width="110" align="right">
          <template #default="{ row }">¥ {{ $money(row.netBookValueAfter || 0) }}</template>
        </el-table-column>
        <el-table-column prop="voucherNo" label="凭证号" min-width="130" />
        <template #empty><span class="muted">尚未计提折旧</span></template>
      </el-table>
    </template>
  </el-drawer>

  <!-- 月度折旧 -->
  <el-dialog v-model="depVisible" title="月度折旧" width="880px">
    <div class="dep-bar">
      <span class="dep-label">计提期间</span>
      <el-date-picker v-model="depPeriod" type="month" value-format="YYYY-MM" :clearable="false" style="width: 140px" />
      <el-button type="primary" :loading="depRunning" @click="onRunDepreciation">计提本期折旧</el-button>
      <el-button type="danger" plain :loading="depRolling" @click="onRollbackDepreciation">反计提本期</el-button>
      <span class="dep-hint">只能逐月顺序计提；反计提只能反最近一期</span>
    </div>

    <div v-if="depRows.length" class="dep-sum">
      {{ depPeriod }} 已计提 <b>{{ depRows.length }}</b> 台，合计 <b>¥ {{ $money(depTotal) }}</b>
    </div>

    <el-table :data="depRows" v-loading="depLoading" border size="small" max-height="380">
      <el-table-column prop="period" label="期间" width="84" />
      <el-table-column prop="assetDocNo" label="资产编号" width="146" />
      <el-table-column prop="assetName" label="资产名称" min-width="110" />
      <el-table-column label="折旧额" width="100" align="right">
        <template #default="{ row }">¥ {{ $money(row.depreciationAmount || 0) }}</template>
      </el-table-column>
      <el-table-column label="累计折旧" width="104" align="right">
        <template #default="{ row }">¥ {{ $money(row.accumulatedAfter || 0) }}</template>
      </el-table-column>
      <el-table-column label="净值" width="104" align="right">
        <template #default="{ row }">¥ {{ $money(row.netBookValueAfter || 0) }}</template>
      </el-table-column>
      <el-table-column prop="voucherNo" label="凭证号" width="152" />
      <template #empty><span class="muted">{{ depPeriod }} 尚未计提</span></template>
    </el-table>

    <div class="dep-tip">
      一次计提生成一张汇总凭证（借 6602 管理费用 / 贷 1602 累计折旧），凭证 biz_id 取 {{ depPeriod.replace('-', '') }}。
      本期已提过的资产会跳过，不会重复计提。
    </div>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listAssets, createAsset, updateAsset, deleteAsset, activateAsset, disposeAsset,
  assetDetail, assetSummary, runDepreciation, rollbackDepreciation, listAssetDepreciation,
  type FinAsset, type FinAssetDepreciation, type AssetSummaryView,
} from '@/api/finance'
import { useUserStore } from '@/store/user'

const userStore = useUserStore()
function hasPerm(code?: string) {
  return userStore.hasPermission(code!)
}

const CATEGORY: Record<string, string> = {
  HOUSE: '房屋建筑',
  MACHINE: '机器设备',
  VEHICLE: '运输工具',
  ELECTRONIC: '电子设备',
  FURNITURE: '家具器具',
  OTHER: '其他',
}

const rows = ref<FinAsset[]>([])
const total = ref(0)
const loading = ref(false)
const query = ref({ pageNum: 1, pageSize: 20, keyword: '', assetCategory: '', status: '' })

const summary = ref<AssetSummaryView>()
const summaryLoading = ref(false)

function lastMonth() {
  const now = new Date()
  const d = new Date(now.getFullYear(), now.getMonth() - 1, 1)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`
}

async function load() {
  loading.value = true
  try {
    const page = await listAssets({
      pageNum: query.value.pageNum,
      pageSize: query.value.pageSize,
      keyword: query.value.keyword || undefined,
      assetCategory: query.value.assetCategory || undefined,
      status: query.value.status || undefined,
    }) as unknown as { records: FinAsset[]; total: number }
    rows.value = page.records || []
    total.value = page.total || 0
  } finally {
    loading.value = false
  }
}

async function loadSummary() {
  summaryLoading.value = true
  try {
    summary.value = await assetSummary() as unknown as AssetSummaryView
  } finally {
    summaryLoading.value = false
  }
}

function search() {
  query.value.pageNum = 1
  load()
}

function reset() {
  query.value = { pageNum: 1, pageSize: 20, keyword: '', assetCategory: '', status: '' }
  load()
}

function progress(row: FinAsset) {
  const life = Number(row.usefulLifeMonths || 0)
  if (!life) return 0
  return Math.min(Math.round((Number(row.depreciatedMonths || 0) / life) * 100), 100)
}

function statusText(s?: string) {
  return s === 'IN_USE' ? '在用' : s === 'DISPOSED' ? '已处置' : '草稿'
}

function statusType(s?: string) {
  return s === 'IN_USE' ? 'success' : s === 'DISPOSED' ? 'info' : 'warning'
}

function rate(r?: number) {
  return `${((Number(r || 0)) * 100).toFixed(2)}%`
}

// ------------------------------ 新建 / 编辑

const formVisible = ref(false)
const saving = ref(false)
const form = ref<FinAsset>(emptyForm())

function emptyForm(): FinAsset {
  return {
    assetName: '', assetCategory: 'MACHINE', spec: '', deptName: '', location: '',
    acquireType: 'PURCHASE', acquireDate: new Date().toISOString().slice(0, 10),
    originalValue: 0, residualRate: 0.05, usefulLifeMonths: 60,
    supplierName: '', externalNo: '', remark: '',
  }
}

function openCreate() {
  form.value = emptyForm()
  formVisible.value = true
}

function openEdit(row: FinAsset) {
  form.value = { ...row }
  formVisible.value = true
}

async function onSave() {
  const f = form.value
  if (!f.assetName?.trim()) return ElMessage.warning('请填写资产名称')
  if (!Number(f.originalValue)) return ElMessage.warning('请填写原值')
  if (!Number(f.usefulLifeMonths)) return ElMessage.warning('请填写使用月数')
  saving.value = true
  try {
    if (f.id) await updateAsset(f.id, f)
    else await createAsset(f)
    ElMessage.success(f.id ? '资产卡片已更新' : '资产卡片已创建（草稿）')
    formVisible.value = false
    await Promise.all([load(), loadSummary()])
  } finally {
    saving.value = false
  }
}

async function onActivate(row: FinAsset) {
  const month = Number(row.usefulLifeMonths || 0)
  const residual = Number(row.originalValue || 0) * Number(row.residualRate || 0)
  const monthly = month ? (Number(row.originalValue || 0) - residual) / month : 0
  const ok = await ElMessageBox.confirm(
    `启用 ${row.docNo}「${row.assetName}」：残值 ¥ ${residual.toFixed(2)}、月折旧额 ¥ ${monthly.toFixed(2)}（${month} 期），`
    + `并生成购入凭证 借 1601 固定资产 ¥ ${Number(row.originalValue || 0).toFixed(2)} / 贷 1002 银行存款。`
    + `启用后原值、年限、残值率不能再改，需修正只能报废后重新登记。`,
    '确认启用资产', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  await activateAsset(row.id!, new Date().toISOString().slice(0, 10))
  ElMessage.success(`${row.docNo} 已启用并入账`)
  await Promise.all([load(), loadSummary()])
}

async function onDelete(row: FinAsset) {
  const ok = await ElMessageBox.confirm(
    `删除草稿卡片 ${row.docNo}「${row.assetName}」？草稿没有凭证，删除不留痕迹。`,
    '确认删除', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  await deleteAsset(row.id!)
  ElMessage.success('已删除')
  await Promise.all([load(), loadSummary()])
}

async function onDispose(row: FinAsset) {
  const res = await ElMessageBox.prompt(
    `报废 ${row.docNo}「${row.assetName}」：按当前账面净值 ¥ ${Number(row.netBookValue || 0).toFixed(2)} 转营业外支出，`
    + `生成处置凭证（借 1602 累计折旧 + 借 6711 营业外支出 / 贷 1601 固定资产）。请输入报废日期（yyyy-MM-dd）：`,
    '确认报废', {
      inputValue: new Date().toISOString().slice(0, 10),
      inputValidator: (v: string) => (/^\d{4}-\d{2}-\d{2}$/.test(v || '') ? true : '请填 yyyy-MM-dd'),
    }
  ).catch(() => null)
  const date = (res as { value?: string } | null)?.value
  if (!date) return
  const done = await disposeAsset(row.id!, date) as unknown as FinAsset
  ElMessage.success(`已报废${done.pendingDepreciationMonths ? `（尚有 ${done.pendingDepreciationMonths} 个期间未计提，未自动补提）` : ''}`)
  await Promise.all([load(), loadSummary()])
}

// ------------------------------ 明细

const detailVisible = ref(false)
const detail = ref<{ asset?: FinAsset; depreciations?: FinAssetDepreciation[] }>()

async function openDetail(row: FinAsset) {
  detail.value = await assetDetail(row.id!) as unknown as { asset: FinAsset; depreciations: FinAssetDepreciation[] }
  detailVisible.value = true
}

// ------------------------------ 月度折旧

const depVisible = ref(false)
const depPeriod = ref(lastMonth())
const depRows = ref<FinAssetDepreciation[]>([])
const depLoading = ref(false)
const depRunning = ref(false)
const depRolling = ref(false)
const depTotal = computed(() => depRows.value.reduce((s, r) => s + Number(r.depreciationAmount || 0), 0))

async function loadDepreciation() {
  if (!depPeriod.value) return
  depLoading.value = true
  try {
    depRows.value = await listAssetDepreciation(depPeriod.value) as unknown as FinAssetDepreciation[]
  } finally {
    depLoading.value = false
  }
}

function openDepreciation() {
  depVisible.value = true
  loadDepreciation()
}

async function onRunDepreciation() {
  if (!depPeriod.value) return
  const ok = await ElMessageBox.confirm(
    `对 ${depPeriod.value} 计提折旧：所有在用资产按定格月额计提，生成一张汇总凭证（借 6602 / 贷 1602）。`
    + `必须按期间顺序计提，缺期会被拦下并列出缺哪几个月。`,
    '确认计提折旧', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  depRunning.value = true
  try {
    const res = await runDepreciation(depPeriod.value) as unknown as {
      assetCount?: number; totalAmount?: number; voucherNo?: string
    }
    if (!res.assetCount) {
      ElMessage.info(`${depPeriod.value} 没有可计提的资产（已提过或已提满）`)
    } else {
      ElMessage.success(`已计提 ${res.assetCount} 台，合计 ¥ ${Number(res.totalAmount || 0).toFixed(2)}，凭证 ${res.voucherNo || ''}`)
    }
    await Promise.all([loadDepreciation(), load(), loadSummary()])
  } finally {
    depRunning.value = false
  }
}

async function onRollbackDepreciation() {
  if (!depPeriod.value) return
  const ok = await ElMessageBox.confirm(
    `反计提 ${depPeriod.value}：该期折旧行与凭证都会逻辑删除（库里留痕），卡片累计折旧回退。只能反最近一个已计提期间。`,
    '确认反计提', { type: 'warning' }
  ).then(() => true).catch(() => false)
  if (!ok) return
  depRolling.value = true
  try {
    const res = await rollbackDepreciation(depPeriod.value) as unknown as { assetCount?: number; totalAmount?: number }
    ElMessage.success(`已反计提 ${res.assetCount || 0} 台，合计 ¥ ${Number(res.totalAmount || 0).toFixed(2)}`)
    await Promise.all([loadDepreciation(), load(), loadSummary()])
  } finally {
    depRolling.value = false
  }
}

onMounted(() => {
  load()
  loadSummary()
})
</script>

<style scoped>
.sum-card { margin-bottom: 12px; }
.card-head { display: flex; align-items: baseline; gap: 10px; }
.card-title { font-weight: 600; font-size: 15px; }
.card-sub { color: #909399; font-size: 12px; }
.card-head .el-button { margin-left: auto; }
.metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 12px; }
.metric { border: 1px solid var(--el-border-color-light); border-radius: 8px; padding: 10px 14px; }
.m-label { font-size: 12px; color: #909399; margin-bottom: 4px; }
.m-value { font-size: 18px; font-weight: 600; }
.m-unit { font-size: 12px; font-weight: 400; color: #909399; }
.m-value.warn { color: var(--el-color-warning); }
.m-value.good { color: var(--el-color-success); }
.cat-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(200px, 1fr)); gap: 10px; margin-top: 12px; }
.cat-item { border: 1px dashed var(--el-border-color-light); border-radius: 8px; padding: 8px 12px; }
.cat-head { display: flex; align-items: center; margin-bottom: 4px; }
.cat-name { font-weight: 600; font-size: 13px; }
.cat-count { margin-left: auto; font-size: 12px; color: #909399; }
.cat-line { display: flex; justify-content: space-between; font-size: 12px; line-height: 1.8; }
.cat-label { color: #909399; }
.list-card { margin-top: 0; }
.toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; flex-wrap: wrap; }
.spacer { flex: 1; }
.name { font-weight: 500; }
.sub { font-size: 12px; color: #909399; }
.warn { color: var(--el-color-warning); font-weight: 500; }
.good { color: var(--el-color-success); font-weight: 500; }
.muted { color: #c0c4cc; }
.pager { display: flex; justify-content: flex-end; margin-top: 12px; }
.form-tip { font-size: 12px; color: #909399; line-height: 1.7; background: var(--el-fill-color-lighter); border-radius: 6px; padding: 8px 10px; }
.drawer-title { font-weight: 600; font-size: 14px; margin: 16px 0 8px; }
.dep-bar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; flex-wrap: wrap; }
.dep-label { font-size: 13px; color: #606266; }
.dep-hint { margin-left: auto; font-size: 12px; color: #909399; }
.dep-tip { margin-top: 10px; font-size: 12px; color: #909399; line-height: 1.7; }
.dep-sum { font-size: 13px; color: #606266; margin-bottom: 8px; }
.dep-sum b { color: var(--el-color-primary); font-weight: 600; }
</style>
