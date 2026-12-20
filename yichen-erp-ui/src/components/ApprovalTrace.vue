<template>
  <div v-if="state && (state.records?.length || state.status)" class="approval-trace">
    <div class="approval-trace__head">
      <span class="title">审批记录</span>
      <el-tag :type="statusTag" size="small" effect="light">{{ statusText }}</el-tag>
      <span v-if="state.ruleName" class="muted rule">{{ state.ruleName }}</span>
      <span v-if="state.totalSteps" class="muted steps">
        第 {{ state.currentStep || state.totalSteps }} / {{ state.totalSteps }} 步
      </span>
      <span v-if="state.submitterName" class="muted">提交人 {{ state.submitterName }}</span>
    </div>

    <el-timeline class="approval-trace__body">
      <el-timeline-item
        v-for="(rec, i) in state.records || []"
        :key="i"
        :type="dotType(rec.action)"
        :hollow="rec.action === 'PENDING'"
        :timestamp="rec.time ? String(rec.time).replace('T', ' ').slice(0, 16) : ''"
      >
        <div class="row">
          <span class="step">第 {{ rec.stepNo }} 步 · {{ rec.stepName }}</span>
          <el-tag :type="actionTag(rec.action)" size="small" effect="plain">{{ actionText(rec.action) }}</el-tag>
          <span v-if="rec.operatorName" class="muted">{{ rec.operatorName }}</span>
        </div>
        <div v-if="rec.comment" class="comment">{{ rec.comment }}</div>
      </el-timeline-item>
    </el-timeline>

    <div v-if="state.rejectReason && state.status === 'REJECTED'" class="reject-reason">
      驳回原因：{{ state.rejectReason }}
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { approvalState, type ApprovalState } from '@/api/workflow'

const props = defineProps<{ bizType: string; bizId?: number | string | null }>()

const state = ref<ApprovalState | null>(null)

const STATUS: Record<string, { text: string; tag: string }> = {
  RUNNING: { text: '审批中', tag: 'warning' },
  APPROVED: { text: '已通过', tag: 'success' },
  REJECTED: { text: '已驳回', tag: 'danger' },
  CANCELLED: { text: '已中断', tag: 'info' }
}

const statusTag = computed(() => (state.value?.status ? STATUS[state.value.status]?.tag || 'info' : 'info'))
const statusText = computed(() => (state.value?.status ? STATUS[state.value.status]?.text || state.value.status : '—'))

const ACTION: Record<string, { text: string; tag: string; dot: string }> = {
  APPROVED: { text: '通过', tag: 'success', dot: 'success' },
  REJECTED: { text: '驳回', tag: 'danger', dot: 'danger' },
  CANCELLED: { text: '中断', tag: 'info', dot: 'info' },
  PENDING: { text: '待审批', tag: 'warning', dot: 'primary' }
}
const actionText = (a?: string) => (a ? ACTION[a]?.text || a : '')
const actionTag = (a?: string) => (a ? (ACTION[a]?.tag as any) || 'info' : 'info')
const dotType = (a?: string) => (a ? (ACTION[a]?.dot as any) || 'info' : 'info')

async function reload() {
  if (!props.bizId) {
    state.value = null
    return
  }
  try {
    state.value = await approvalState(props.bizType, props.bizId)
  } catch {
    state.value = null // 详情不因审批记录拉取失败而打不开
  }
}

watch(() => [props.bizType, props.bizId], reload, { immediate: true })

defineExpose({ reload })
</script>

<style scoped>
.approval-trace { margin-top: 20px; }
.approval-trace__head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
.approval-trace__head .title { font-size: 14px; font-weight: 600; }
.approval-trace__head .rule { font-size: 12px; }
.approval-trace__head .steps { font-size: 12px; }
.approval-trace__body { padding-left: 4px; }
.approval-trace__body .row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.approval-trace__body .step { font-size: 13px; font-weight: 500; }
.comment { margin-top: 4px; font-size: 12px; color: var(--el-text-color-regular); white-space: pre-wrap; }
.reject-reason {
  margin-top: 8px; padding: 8px 12px; border-radius: var(--el-border-radius-base);
  background: var(--el-color-danger-light-9); color: var(--el-color-danger); font-size: 12px;
}
</style>
