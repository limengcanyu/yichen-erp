/// <reference types="vite/client" />

declare module '*.vue' {
  import type { DefineComponent } from 'vue'
  const component: DefineComponent<{}, {}, any>
  export default component
}

// 模板里直接使用的统一数字格式器（main.ts 全局挂载）
declare module 'vue' {
  interface ComponentCustomProperties {
    $money: (value: unknown) => string
    $qty: (value: unknown) => string
    $price: (value: unknown) => string
  }
}

export {}
