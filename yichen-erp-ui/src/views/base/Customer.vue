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
  // M47：额度用超时怎么处理（BLOCK 拒绝 / WARN 仅提醒）
  { prop: 'creditCheck', label: '超限处理', width: 110, formatter: (v: any) => (v === 'WARN' ? '仅提醒' : '直接拒绝') },
  // M47：最长逾期满 N 天直接拒绝下单与出库；0 = 不启用
  { prop: 'creditOverdueDays', label: '逾期阈值', width: 110, formatter: (v: any) => (Number(v) > 0 ? `${v} 天` : '不启用') },
  { prop: 'creditDays', label: '账期(天)', width: 100, formatter: (v: any) => (v === 0 ? '现结' : v) },
  { prop: 'address', label: '地址', minWidth: 160 }
]

const formFields = [
  { prop: 'code', label: '客户编码', required: true, placeholder: '如 CUST-001' },
  { prop: 'name', label: '客户名称', required: true },
  { prop: 'contact', label: '联系人' },
  { prop: 'phone', label: '电话' },
  { prop: 'email', label: '邮箱' },
  { prop: 'creditLimit', label: '信用额度', type: 'number', placeholder: '0 = 不控额度' },
  {
    prop: 'creditCheck',
    label: '超限处理',
    type: 'select',
    placeholder: '额度用超时怎么处理',
    options: [
      { label: '直接拒绝', value: 'BLOCK' },
      { label: '仅提醒', value: 'WARN' }
    ]
  },
  { prop: 'creditOverdueDays', label: '逾期阈值', type: 'number', precision: 0, placeholder: '0=不启用，N=逾期满 N 天拒绝下单' },
  { prop: 'creditDays', label: '账期(天)', type: 'number', precision: 0, placeholder: '0=现结，默认 30' },
  { prop: 'address', label: '地址' },
  { prop: 'remark', label: '备注' }
]

const emptyForm = {
  code: '', name: '', contact: '', phone: '', email: '',
  creditLimit: 0, creditCheck: 'BLOCK', creditOverdueDays: 0, creditDays: 30,
  address: '', remark: ''
}
</script>
