<template>
  <el-card>
    <div class="toolbar">
      <div class="summary">
        <span class="num">{{ tasks.length }}</span>
        <span class="muted">条待我审批</span>
      </div>
      <el-button :loading="loading" style="margin-left: auto" @click="refresh">
        刷新
      </el-button>
    </div>

    <el-table :data="tasks" v-loading="loading" border>
      <el-table-column label="单据号" min-width="160">
        <template #default="{ row }">
          <el-button link type="primary" @click="gotoBiz(row)">{{ row.docNo }}</el-button>
        </template>
      </el-table-column>
      <el-table-column prop="bizTypeName" label="单据类型" width="140" />
      <el-table-column prop="ruleName" label="命中的规则" min-width="180" show-overflow-tooltip />
      <el-table-column label="当前步骤" min-width="180">
        <template #default="{ row }">
          第 {{ row.currentStep }} / {{ row.totalSteps }} 步 · {{ row.stepName }}
        </template>
      </el-table-column>
      <el-table-column label="金额" width="130" align="right">
        <template #default="{ row }">
          <span v-if="row.amount !== null && row.amount !== undefined">¥ {{ $money(row.amount) }}</span>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="submitterName" label="提交人" width="110" />
      <el-table-column label="提交时间" width="160">
        <template #default="{ row }">{{ fmtTime(row.submitTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="170" fixed="right">
        <template #default="{ row }">
          <el-button
            link type="success"
            :loading="isBusy('todo:' + row.taskId)"
            @click="doApprove(row)"
          >通过</el-button>
          <el-button
            link type="warning"
            :loading="isBusy('todo:' + row.taskId)"
            @click="doReject(row)"
          >驳回</el-button>
          <el-button link type="primary" @click="gotoBiz(row)">查看单据</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <TableSkeleton v-if="loading" />
        <span v-else>没有待办：你提交的单据不会出现在这里，自己不能审自己的单</span>
      </template>
    </el-table>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { BIZ_ROUTES, approveBiz, myTodo, rejectBiz, type TodoTask } from '@/api/workflow'
import { isBusy, runLocked } from '@/utils/actionLock'

const router = useRouter()
const tasks = ref<TodoTask[]>([])
const loading = ref(false)

async function refresh() {
  loading.value = true
  try {
    tasks.value = await myTodo(100)
  } finally {
    loading.value = false
  }
}

function gotoBiz(row: TodoTask) {
  const path = BIZ_ROUTES[row.bizType]
  if (!path) return
  router.push({ path, query: { keyword: row.docNo } })
}

function fmtTime(v?: string) {
  return v ? String(v).replace('T', ' ').slice(0, 16) : '-'
}

async function approveRaw(row: TodoTask) {
  const { value } = await ElMessageBox.prompt(
    `通过「${row.docNo}」的第 ${row.currentStep}/${row.totalSteps} 步审批？`,
    '通过审批',
    { inputPlaceholder: '审批意见（选填）', confirmButtonText: '通过', cancelButtonText: '取消', inputType: 'textarea' }
  ).catch(() => ({ value: undefined })) as any
  if (value === undefined) return
  await approveBiz(row.bizType, row.bizId, value || undefined)
  ElMessage.success('已通过')
  await refresh()
}

async function rejectRaw(row: TodoTask) {
  const { value } = await ElMessageBox.prompt(
    `驳回「${row.docNo}」：单据会回到提交人手里，可修改后重新提交`,
    '驳回',
    {
      inputPlaceholder: '驳回意见（必填，会记录在单据审批记录里）',
      inputType: 'textarea',
      inputValidator: (v: string) => (v && v.trim().length > 0 ? true : '驳回必须填写意见'),
      confirmButtonText: '确认驳回',
      cancelButtonText: '取消'
    }
  ).catch(() => ({ value: undefined })) as any
  if (!value) return
  await rejectBiz(row.bizType, row.bizId, value.trim())
  ElMessage.success('已驳回')
  await refresh()
}

const doApprove = (row: TodoTask) => runLocked('todo:' + row.taskId, () => approveRaw(row))
const doReject = (row: TodoTask) => runLocked('todo:' + row.taskId, () => rejectRaw(row))

onMounted(refresh)

defineExpose({ refresh })
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 12px; margin-bottom: 14px; }
.summary { display: flex; align-items: baseline; gap: 6px; }
.summary .num { font-size: 22px; font-weight: 600; color: var(--el-color-primary); }
</style>
