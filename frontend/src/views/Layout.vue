<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <el-container class="layout">
    <el-aside width="200px" class="aside">
      <div class="logo">Tunlink</div>
      <el-menu :default-active="active" router background-color="transparent" text-color="var(--wq-aside-text)" active-text-color="var(--wq-aside-active)">
        <el-menu-item-group title="监控">
          <el-menu-item index="/">
            <el-icon><Monitor /></el-icon><span>总览</span>
          </el-menu-item>
          <el-menu-item index="/connections">
            <el-icon><Connection /></el-icon><span>连接管理</span>
          </el-menu-item>
          <el-menu-item index="/accesslog">
            <el-icon><Tickets /></el-icon><span>访问日志</span>
          </el-menu-item>
          <el-menu-item index="/topology">
            <el-icon><Share /></el-icon><span>网络拓扑</span>
          </el-menu-item>
          <el-menu-item index="/events">
            <el-icon><Bell /></el-icon><span>事件日志</span>
          </el-menu-item>
          <el-menu-item index="/stats">
            <el-icon><DataLine /></el-icon><span>数据统计</span>
          </el-menu-item>
          <el-menu-item index="/diagnose">
            <el-icon><Aim /></el-icon><span>一键诊断</span>
          </el-menu-item>
        </el-menu-item-group>
        <el-menu-item-group title="代理管理">
          <el-menu-item index="/keys">
            <el-icon><Key /></el-icon><span>密钥管理</span>
          </el-menu-item>
          <el-menu-item index="/config">
            <el-icon><Setting /></el-icon><span>端口映射</span>
          </el-menu-item>
          <el-menu-item index="/certs">
            <el-icon><Stamp /></el-icon><span>HTTPS 证书</span>
          </el-menu-item>
        </el-menu-item-group>
        <el-menu-item-group title="系统">
          <el-menu-item index="/security">
            <el-icon><Lock /></el-icon><span>安全设置</span>
          </el-menu-item>
          <el-menu-item index="/logs">
            <el-icon><Document /></el-icon><span>日志查看</span>
          </el-menu-item>
          <el-menu-item index="/system">
            <el-icon><Cpu /></el-icon><span>系统监控</span>
          </el-menu-item>
        </el-menu-item-group>
      </el-menu>
      <div class="aside-footer">
        <el-button link :icon="theme.dark ? Sunny : Moon" @click="theme.toggle" class="theme-btn">
          {{ theme.dark ? '浅色模式' : '深色模式' }}
        </el-button>
        <el-button link type="danger" @click="doLogout">退出登录</el-button>
      </div>
    </el-aside>

    <el-main class="main">
      <slot />
    </el-main>
  </el-container>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Monitor, Setting, Key, DataLine, Bell, Cpu, Connection, Stamp, Lock, Aim, Share, Document, Moon, Sunny, Tickets } from '@element-plus/icons-vue'
import { api, clearToken } from '../api'
import { useTheme } from '../composables/theme'

const route = useRoute()
const router = useRouter()
const theme = useTheme()
const active = computed(() => route.path)

async function doLogout() {
  try {
    await api.logout()
  } catch { /* ignore */ }
  clearToken()
  ElMessage.success('已退出')
  router.push({ name: 'login' })
}
</script>

<style scoped>
.layout { height: 100%; }
.aside {
  background: var(--wq-aside-bg);
  display: flex;
  flex-direction: column;
  transition: background-color 0.25s ease;
}
.logo {
  height: 60px;
  color: var(--wq-aside-active);
  font-weight: 700;
  font-size: 16px;
  display: flex;
  align-items: center;
  padding: 0 20px;
  border-bottom: 1px solid rgba(255,255,255,0.08);
  letter-spacing: 1px;
}
.logo::before {
  content: '';
  width: 10px;
  height: 10px;
  border-radius: 50%;
  background: var(--wq-primary);
  margin-right: 10px;
  box-shadow: 0 0 8px var(--wq-primary);
}
.aside :deep(.el-menu) { border-right: none; flex: 1; overflow-y: auto; }
.aside :deep(.el-menu-item.is-active) { background: rgba(13, 148, 136, 0.25); }
.aside :deep(.el-menu-item:hover) { background: rgba(255,255,255,0.06); }
.aside :deep(.el-menu-item-group__title) {
  color: var(--wq-aside-group);
  font-size: 12px;
  padding: 12px 20px 4px;
}
.aside :deep(.el-menu-item) { height: 44px; }
.aside-footer {
  padding: 14px 16px;
  text-align: center;
  border-top: 1px solid rgba(255,255,255,0.08);
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.theme-btn { color: var(--wq-aside-text); justify-content: center; width: 100%; margin-left: 0; }
.main { padding: 20px; overflow: auto; }
</style>
