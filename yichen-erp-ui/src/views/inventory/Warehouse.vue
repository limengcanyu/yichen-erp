<template>
  <BaseList
    :api="warehouseApi"
    :columns="[
      { prop: 'code', label: '仓库编码', width: 140 },
      { prop: 'name', label: '仓库名称', minWidth: 140 },
      { prop: 'address', label: '地址', minWidth: 160 },
      { prop: 'manager', label: '负责人', width: 110 },
      { prop: 'phone', label: '电话', width: 130 }
    ]"
    :form-fields="[
      { prop: 'code', label: '仓库编码', required: true, placeholder: '如 WH01' },
      { prop: 'name', label: '仓库名称', required: true },
      { prop: 'address', label: '地址' },
      { prop: 'manager', label: '负责人' },
      { prop: 'phone', label: '电话' }
    ]"
    :empty-form="{ code: '', name: '', address: '', manager: '', phone: '' }"
  />
</template>

<script setup lang="ts">
import BaseList from '@/views/base/BaseList.vue'
import { warehouseApi } from '@/api/inventory'
</script>
