<template>
  <div class="login-page">
    <!-- 左侧品牌墙 -->
    <div class="brand-wall">
      <div class="brand-wall-glow"></div>
      <div class="brand-wall-grid"></div>
      <div class="brand-wall-inner">
        <div class="wall-logo">
          <div class="wall-logo-mark"><el-icon :size="24"><Connection /></el-icon></div>
          <span>易宸 ERP</span>
        </div>
        <div class="wall-copy">
          <h2 class="wall-headline">让企业运营<br />尽在掌握</h2>
          <p class="wall-desc">一体化管理采购、销售、库存与财务，<br />用真实数据驱动每一个决策。</p>
          <div class="wall-features">
            <div class="feature"><span class="f-dot"></span>业财一体 · 自动记账</div>
            <div class="feature"><span class="f-dot"></span>实时库存 · 全程追溯</div>
            <div class="feature"><span class="f-dot"></span>开放平台 · 灵活对接</div>
          </div>
        </div>
        <div class="wall-footer">© 2026 易宸 ERP · 开源企业管理系统</div>
      </div>
    </div>

    <!-- 右侧登录表单 -->
    <div class="login-side">
      <div class="login-card">
        <div class="mobile-brand">
          <div class="mb-mark"><el-icon :size="18"><Connection /></el-icon></div>
          <div class="mb-text">
            <div class="mb-name">易宸 ERP</div>
            <div class="mb-sub">ENTERPRISE SUITE</div>
          </div>
        </div>
        <div class="login-head">
          <div class="login-title">欢迎回来</div>
          <div class="login-sub">登录您的账户，继续管理工作</div>
        </div>
        <el-form :model="form" @keyup.enter="handleLogin" class="login-form">
          <el-form-item>
            <div class="field-label">用户名</div>
            <el-input v-model="form.username" placeholder="请输入用户名" size="large" prefix-icon="User" />
          </el-form-item>
          <el-form-item>
            <div class="field-label">密码</div>
            <el-input v-model="form.password" type="password" placeholder="请输入密码" size="large" prefix-icon="Lock" show-password />
          </el-form-item>
          <el-button type="primary" size="large" class="submit" :loading="loading" @click="handleLogin">
            <el-icon v-if="!loading" style="margin-right:6px"><Right /></el-icon>
            登 录
          </el-button>
        </el-form>
        <div class="login-tip">
          <el-icon :size="13"><InfoFilled /></el-icon>
          演示账号 <code>admin</code> / <code>admin123</code>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Connection, User, Lock, Right, InfoFilled } from '@element-plus/icons-vue'
import { login } from '@/api/auth'
import { useUserStore } from '@/store/user'

const router = useRouter()
const userStore = useUserStore()
const loading = ref(false)
const form = reactive({ username: 'admin', password: 'admin123' })

async function handleLogin() {
  if (loading.value) return
  if (!form.username || !form.password) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    const data = await login(form)
    userStore.setLogin(data)
    router.push('/dashboard')
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page { height: 100vh; display: flex; background: var(--bg-surface); }

/* ---- 左侧品牌墙 ---- */
.brand-wall {
  position: relative;
  width: 46%;
  max-width: 640px;
  background: linear-gradient(155deg, var(--brand-800) 0%, var(--brand-950) 100%);
  overflow: hidden;
  display: flex;
}
.brand-wall-glow {
  position: absolute;
  width: 520px; height: 520px;
  top: -160px; right: -180px;
  background: radial-gradient(circle, var(--brand-600) 0%, transparent 68%);
  opacity: .35;
}
.brand-wall-grid {
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(rgba(255,255,255,.035) 1px, transparent 1px),
    linear-gradient(90deg, rgba(255,255,255,.035) 1px, transparent 1px);
  background-size: 48px 48px;
  mask-image: linear-gradient(to bottom right, #000, transparent 75%);
  -webkit-mask-image: linear-gradient(to bottom right, #000, transparent 75%);
}
.brand-wall-inner {
  position: relative;
  width: 100%;
  padding: 48px 56px;
  display: flex;
  flex-direction: column;
}
.wall-logo { display: flex; align-items: center; gap: 12px; color: #fff; font-size: 19px; font-weight: 600; letter-spacing: 1px; }
.wall-logo-mark {
  width: 40px; height: 40px;
  border-radius: 11px;
  background: rgba(255,255,255,.12);
  border: 1px solid rgba(255,255,255,.18);
  display: flex; align-items: center; justify-content: center;
}
.wall-copy { margin-top: auto; margin-bottom: auto; padding: 40px 0; }
.wall-headline { color: #fff; font-size: 42px; font-weight: 600; line-height: 1.3; letter-spacing: 1px; }
.wall-desc { color: rgba(214,232,221,.7); font-size: 15px; line-height: 1.9; margin-top: 20px; }
.wall-features { margin-top: 36px; display: flex; flex-direction: column; gap: 14px; }
.feature { display: flex; align-items: center; gap: 10px; color: rgba(224,238,229,.9); font-size: 14px; }
.f-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--brand-300); box-shadow: 0 0 8px var(--brand-400); }
.wall-footer { color: rgba(185,205,194,.4); font-size: 12px; }

/* ---- 右侧表单 ---- */
.login-side { flex: 1; display: flex; align-items: center; justify-content: center; padding: 40px; }
.login-card { width: 100%; max-width: 380px; }
.login-head { margin-bottom: 32px; }
.login-title { font-size: 28px; font-weight: 600; color: var(--ink-900); }
.login-sub { font-size: 14px; color: var(--text-secondary); margin-top: 8px; }
.login-form .field-label { font-size: 13px; font-weight: 500; color: var(--ink-700); margin-bottom: 8px; }
.login-form :deep(.el-form-item) { margin-bottom: 22px; }
.login-form :deep(.el-input__wrapper) {
  padding: 4px 14px;
  border-radius: var(--radius-md);
  box-shadow: 0 0 0 1px var(--border-color) inset;
  transition: box-shadow var(--dur) var(--ease);
}
.login-form :deep(.el-input__wrapper.is-focus) {
  box-shadow: 0 0 0 1px var(--brand-500) inset, 0 0 0 3px var(--brand-50) inset;
}
.login-form :deep(.el-input__inner) { height: 42px; }
.submit { width: 100%; height: 46px; font-size: 15px; font-weight: 500; letter-spacing: 2px; border-radius: var(--radius-md); }
.login-tip {
  margin-top: 24px;
  display: flex; align-items: center; justify-content: center; gap: 6px;
  font-size: 12px; color: var(--text-secondary);
}
.login-tip code { font-family: var(--font-mono); background: var(--bg-muted); padding: 2px 6px; border-radius: 4px; color: var(--brand-600); }

/* 窄屏品牌行：品牌墙隐藏后，用一行小标识把品牌感接住 */
.mobile-brand { display: none; }

/* ---- 响应式 ---- */
@media (max-width: 900px) {
  .brand-wall { display: none; }
  .login-side { padding: 24px 20px; }
  .mobile-brand {
    display: flex;
    align-items: center;
    gap: 10px;
    margin-bottom: 26px;
  }
  .mb-mark {
    width: 34px; height: 34px;
    display: flex; align-items: center; justify-content: center;
    border-radius: 9px;
    color: #fff;
    background: linear-gradient(135deg, var(--brand-400), var(--brand-600));
    box-shadow: 0 4px 12px var(--btn-primary-shadow);
  }
  .mb-name { font-size: 15px; font-weight: 600; letter-spacing: 1px; color: var(--text-primary); }
  .mb-sub { font-size: 8.5px; letter-spacing: 1.5px; color: var(--text-placeholder); margin-top: 2px; }
}
@media (max-width: 420px) {
  .login-side { padding: 20px 16px; }
  .login-title { font-size: 24px; }
  .login-card { max-width: 100%; }
}
</style>
