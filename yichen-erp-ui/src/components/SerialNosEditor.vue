<template>
  <div class="sn-editor">
    <el-button link :type="count ? 'primary' : 'info'" @click="open">
      {{ count ? `${count} 个号` : '填号' }}
    </el-button>
    <el-dialog v-model="visible" title="序列号" width="520px" append-to-body destroy-on-close>
      <p class="tip">
        每行一个，也可用逗号/分号分隔后整段粘贴（从 Excel 复制一列直接贴进来）。
        <template v-if="quantity">本行数量 {{ quantity }} → 需要 {{ quantity }} 个号。</template>
      </p>
      <el-input v-model="text" type="textarea" :rows="10" placeholder="SN-2026-0001&#10;SN-2026-0002" />
      <p class="counter" :class="{ bad: quantity && draftCount !== quantity, ok: quantity && draftCount === quantity }">
        当前 {{ draftCount }} 个
        <template v-if="quantity && draftCount !== quantity">，与数量 {{ quantity }} 不一致（保存会被后端拒绝）</template>
        <template v-else-if="quantity">，与数量一致</template>
      </p>
      <template #footer>
        <el-button @click="visible = false">取消</el-button>
        <el-button type="primary" @click="confirm">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'

/**
 * 单据行的「序列号」编辑器（M65）。
 *
 * <p>为什么是一个按钮 + 弹窗而不是表格里的输入框：一行可能 100 台整机（序列号 1200+ 字符），
 * 单元格输入框既撑不开也贴不进多行；弹窗里 textarea 才装得下批量粘贴。列里只显示「N 个号」。
 *
 * <p>不判断物料是否按序列号管理：非序列号物料填了也会被后端忽略（不落库、不影响库存），
 * 判断要拉物料主数据，而退货类页面的行来自原单据，多一次请求只为隐藏一个按钮不值得。
 */
const props = defineProps<{
  modelValue?: string | null
  /** 本行数量：给了就做「个数 = 数量」的实时提示（不阻断，最终以后端校验为准） */
  quantity?: number
}>()

const emit = defineEmits<{ (e: 'update:modelValue', value: string): void }>()

const visible = ref(false)
const text = ref('')

const count = computed(() => parse(props.modelValue).length)
/** 弹窗内的实时个数：必须跟着 textarea 变，盯着已确认的 modelValue 会让计数器永远显示 0（M65 回归抓到） */
const draftCount = computed(() => (visible.value ? parse(text.value).length : count.value))

function parse(raw?: string | null): string[] {
  if (!raw) return []
  return raw.split(/[\s,;，；、]+/).map(s => s.trim()).filter(Boolean)
}

function open() {
  text.value = parse(props.modelValue).join('\n')
  visible.value = true
}

function confirm() {
  emit('update:modelValue', parse(text.value).join(','))
  visible.value = false
}

defineExpose({ parse })
</script>

<style scoped>
.sn-editor {
  display: inline-block;
}
.tip {
  margin: 0 0 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}
.counter {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.counter.bad {
  color: var(--el-color-danger);
}
.counter.ok {
  color: var(--el-color-success);
}
</style>
