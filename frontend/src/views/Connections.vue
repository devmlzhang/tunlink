<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>连接管理</h2>
      <div>
        <el-switch v-model="autoRefresh" active-text="自动刷新" @change="setupTimer" style="margin-right: 12px" />
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-card shadow="never">
      <el-table :data="connections" v-loading="loading" stripe size="small">
        <el-table-column prop="clientKey" label="clientKey" min-width="120">
          <template #default="{ row }"><code class="key-text">{{ row.clientKey }}</code></template>
        </el-table-column>
        <el-table-column label="类型" width="80">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="row.type === 'udp' ? 'warning' : row.type === 'http' ? 'success' : 'primary'">
              {{ row.type.toUpperCase() }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="lan" label="内网目标" min-width="160" />
        <el-table-column prop="remoteIp" label="来源 IP" min-width="130" />
        <el-table-column prop="port" label="公网端口" width="100" sortable />
        <el-table-column label="开始时间" width="170">
          <template #default="{ row }">{{ fmtTime(row.startTime) }}</template>
        </el-table-column>
        <el-table-column label="持续" width="110" sortable :sort-by="'startTime'">
          <template #default="{ row }">{{ fmtDuration(row.startTime) }}</template>
        </el-table-column>
        <el-table-column label="上行" width="100" sortable prop="readBytes">
          <template #default="{ row }">{{ fmtBytes(row.readBytes) }}</template>
        </el-table-column>
        <el-table-column label="下行" width="100" sortable prop="writeBytes">
          <template #default="{ row }">{{ fmtBytes(row.writeBytes) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="90" fixed="right">
          <template #default="{ row }">
            <el-popconfirm title="确认断开该连接？" @confirm="kick(row)">
              <template #reference>
                <el-button link type="danger" size="small">断开</el-button>
              </template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="connections.length === 0 && !loading" description="暂无活跃连接（产生用户请求后出现）" />
      <div class="foot">
        <span class="muted">共 {{ connections.length }} 条活跃连接</span>
        <span class="muted">上行 = 用户发给内网，下行 = 内网返回给用户</span>
      </div>
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { onRealtime, realtimeConnected } from '../realtime'
import { api, type ConnectionInfo } from '../api'

const connections = ref<ConnectionInfo[]>([])
const loading = ref(false)
const autoRefresh = ref(true)
let timer: number | undefined
let offRealtime: (() => void) | undefined

function fmtTime(t: number) {
  if (!t) return '-'
  const d = new Date(t)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

function fmtDuration(from: number) {
  if (!from) return '-'
  const s = Math.floor((Date.now() - from) / 1000)
  if (s < 0) return '-'
  const h = Math.floor(s / 3600)
  const m = Math.floor(s % 3600 / 60)
  if (h > 0) return `${h}小时${m}分`
  return `${m}分${s % 60}秒`
}

function fmtBytes(n: number) {
  if (!n) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB']
  let v = n
  let i = 0
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024
    i++
  }
  return `${v.toFixed(v >= 100 || i === 0 ? 0 : 1)} ${units[i]}`
}

async function load() {
  loading.value = true
  try {
    const resp = await api.connectionsList()
    if (resp.code === 20000) {
      connections.value = resp.data || []
    }
  } finally {
    loading.value = false
  }
}

async function kick(row: ConnectionInfo) {
  const resp = await api.connectionsKick(row.clientKey, row.userId)
  if (resp.code === 20000) {
    ElMessage.success('已断开')
    load()
  } else {
    ElMessage.error(resp.message || '操作失败')
  }
}

function setupTimer() {
  if (timer) {
    clearInterval(timer)
    timer = undefined
  }
  if (autoRefresh.value) {
    timer = window.setInterval(() => {
      if (!realtimeConnected()) load()
    }, 5000)
  }
}

onMounted(() => {
  load()
  setupTimer()
  // 实时快照推送：连接列表随快照刷新（自动刷新关闭时也更新数据）
  offRealtime = onRealtime((msg) => {
    if (msg.type === 'snapshot' && msg.data?.connections && autoRefresh.value) {
      connections.value = msg.data.connections
    }
  })
})
onUnmounted(() => {
  timer && clearInterval(timer)
  offRealtime?.()
})
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.foot { display: flex; justify-content: space-between; margin-top: 10px; }
.muted { color: #a6adba; font-size: 12px; }
.key-text { background: #f0f3f8; padding: 2px 8px; border-radius: 4px; font-size: 12px; color: #2b5fad; }
</style>
