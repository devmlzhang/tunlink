<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>访问日志</h2>
      <div>
        <el-select v-model="clientKey" placeholder="全部客户端" clearable filterable style="width: 180px; margin-right: 10px">
          <el-option v-for="c in clients" :key="c" :label="c" :value="c" />
        </el-select>
        <el-input v-model="portInput" placeholder="公网端口" clearable style="width: 120px; margin-right: 10px" />
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-card shadow="never">
      <el-table :data="rows" v-loading="loading" stripe size="small" height="calc(100vh - 240px)">
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ fmtTime(row.time) }}</template>
        </el-table-column>
        <el-table-column label="类型" width="80">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="row.type === 'udp' ? 'warning' : row.type === 'http' ? 'success' : 'primary'">
              {{ row.type.toUpperCase() }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="公网端口 / 域名" min-width="150">
          <template #default="{ row }">
            <span v-if="row.host">{{ row.host }}<span class="muted">（vhost）</span></span>
            <span v-else>{{ row.port }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="lan" label="内网目标" min-width="150" />
        <el-table-column prop="clientKey" label="clientKey" min-width="120">
          <template #default="{ row }">
            <code class="key-text">{{ row.clientKey }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="sourceIp" label="来源 IP" width="140">
          <template #default="{ row }">
            <span v-if="row.sourceIp">{{ row.sourceIp }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="上行" width="95" align="right">
          <template #default="{ row }">{{ fmtBytes(row.readBytes) }}</template>
        </el-table-column>
        <el-table-column label="下行" width="95" align="right">
          <template #default="{ row }">{{ fmtBytes(row.wroteBytes) }}</template>
        </el-table-column>
        <el-table-column label="时长" width="100" align="right">
          <template #default="{ row }">{{ fmtDuration(row.duration) }}</template>
        </el-table-column>
      </el-table>
      <div class="foot">
        <span class="muted">共 {{ rows.length }} 条（SQLite 保留 30 天，连接关闭时记录）</span>
      </div>
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, type AccessLogItem } from '../api'

const rows = ref<AccessLogItem[]>([])
const clients = ref<string[]>([])
const loading = ref(false)
const clientKey = ref('')
const portInput = ref('')

async function load() {
  loading.value = true
  try {
    const port = portInput.value.trim() ? Number(portInput.value.trim()) : null
    const resp = await api.accessLogList(200, clientKey.value || undefined, port)
    if (resp.code === 20000) {
      rows.value = resp.data || []
    }
  } finally {
    loading.value = false
  }
}

async function loadClients() {
  const resp = await api.configDetail()
  if (resp.code === 20000) {
    clients.value = (resp.data || []).map((c: any) => c.clientKey)
  }
}

function fmtTime(t: number) {
  const d = new Date(t)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${d.getDate()} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

function fmtBytes(n: number) {
  if (!n) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  let v = n
  let i = 0
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024
    i++
  }
  return `${v.toFixed(v >= 100 || i === 0 ? 0 : 1)} ${units[i]}`
}

function fmtDuration(ms: number) {
  if (!ms || ms < 0) return '-'
  const s = Math.floor(ms / 1000)
  if (s < 60) return `${s} 秒`
  const m = Math.floor(s / 60)
  if (m < 60) return `${m} 分 ${s % 60} 秒`
  return `${Math.floor(m / 60)} 时 ${m % 60} 分`
}

onMounted(() => {
  load()
  loadClients()
})
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: var(--wq-text-1); font-size: 20px; }
.foot { margin-top: 10px; }
.muted { color: var(--wq-text-4); font-size: 12px; }
.key-text { background: var(--wq-bg-code); padding: 2px 8px; border-radius: 4px; font-size: 12px; color: var(--wq-primary-dark); }
</style>
