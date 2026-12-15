<template>
  <BaseList :api="customerApi" :columns="columns" :form-fields="formFields" :empty-form="emptyForm" name="客户" />
</template>

<script setup lang="ts">
import BaseList from './BaseList.vue'
import { customerApi } from '@/api/base'

const columns = [
  { prop: 'code', label: '客户编码', width: 140 },
  { prop: 'name', label: '客户名称', minWidth: 160 },
  { prop: 'contact', label: '联系人', width: 110 },
  { prop: 'phone', label: '电话', width: 140 },
  { prop: 'email', label: '邮箱', minWidth: 140 },
  { prop: 'creditLimit', label: '信用额度', width: 120, price: true },
  { prop: 'address', label: '地址', minWidth: 160 }
]

const formFields = [
  { prop: 'code', label: '客户编码', required: true, placeholder: '如 CUST-001' },
  { prop: 'name', label: '客户名称', required: true },
  { prop: 'contact', label: '联系人' },
  { prop: 'phone', label: '电话' },
  { prop: 'email', label: '邮箱' },
  { prop: 'creditLimit', label: '信用额度', type: 'number' },
  { prop: 'address', label: '地址' },
  { prop: 'remark', label: '备注' }
]

const emptyForm = { code: '', name: '', contact: '', phone: '', email: '', creditLimit: 0, address: '', remark: '' }
</script>
