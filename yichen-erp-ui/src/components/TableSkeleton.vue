<template>
  <div class="tbl-skel" role="status" aria-label="正在加载">
    <div v-for="r in rows" :key="r" class="tbl-skel-row">
      <span
        v-for="c in cols"
        :key="c"
        class="tbl-skel-bar"
        :style="{ width: barWidth(r, c) }"
      />
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 表格首屏骨架屏。
 * 挂在 el-table 的 #empty 插槽里：无数据 + loading 时占位，
 * 有数据时该插槽不渲染，不会和 v-loading 遮罩打架。
 * 行高跟随 --d-td-py，所以紧凑/宽松密度下骨架与真实行同高，切换时不跳动。
 */
withDefaults(defineProps<{ rows?: number; cols?: number }>(), {
  rows: 7,
  cols: 6
})

const WIDTHS = ['62%', '86%', '48%', '72%', '58%', '92%', '66%', '78%']

/** 真实表格里每格文字长度不等，用确定性的伪随机让骨架不至于整齐得像色块 */
function barWidth(row: number, col: number) {
  return WIDTHS[(row * 3 + col * 5) % WIDTHS.length]
}
</script>

<style scoped>
.tbl-skel {
  padding: 4px 0 6px;
  width: 100%;
}
.tbl-skel-row {
  display: flex;
  align-items: center;
  gap: 12px;
  /* 与真实行同高：td 上下 padding ×2 + 行内容 31px（实测标准 49 / 紧凑 41），
     否则数据回来时表格会往下跳一截 */
  height: calc(var(--d-td-py) * 2 + 31px);
  padding: 0 var(--d-cell-px);
}
.tbl-skel-bar {
  display: block;
  height: 9px;
  border-radius: var(--radius-sm);
  background: linear-gradient(
    90deg,
    var(--bg-muted) 25%,
    color-mix(in srgb, var(--ink-400) 38%, var(--bg-muted)) 37%,
    var(--bg-muted) 63%
  );
  background-size: 400% 100%;
  animation: tbl-skel-shimmer 1.4s ease-in-out infinite;
}
.tbl-skel-row:nth-child(even) .tbl-skel-bar { animation-delay: .18s; }

@keyframes tbl-skel-shimmer {
  0% { background-position: 100% 50%; }
  100% { background-position: 0 50%; }
}

@media (prefers-reduced-motion: reduce) {
  .tbl-skel-bar { animation: none; }
}
</style>
