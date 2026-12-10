<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>总览</h2>
      <div>
        <el-select v-model="tagFilter" multiple filterable allow-create default-first-option
          :reserve-keyword="false" placeholder="按标签筛选" clearable style="width: 200px; margin-right: 10px">
          <el-option v-for="t in allTags" :key="t" :label="t" :value="t" />
        </el-select>
        <el-input v-model="kw" placeholder="搜索名称 / clientKey / 标签" :prefix-icon="Search" clearable style="width: 220px; margin-right: 10px" />
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-row :gutter="16" class="cards">
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-icon" style="--icon-color: var(--wq-primary); --icon-bg: var(--wq-primary-bg)">
            <el-icon :size="22"><Monitor /></el-icon>
          </div>
          <div class="stat-body">
            <div class="stat-num">{{ clients.length }}</div>
            <div class="stat-label">客户端总数</div>
          </div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-icon" style="--icon-color: var(--wq-success); --icon-bg: rgba(34, 165, 95, 0.12)">
            <el-icon :size="22"><Connection /></el-icon>
          </div>
          <div class="stat-body">
            <div class="stat-num success">
              <span class="pulse-dot" :class="{ 'is-off': onlineCount === 0 }"></span>{{ onlineCount }}
            </div>
            <div class="stat-label">在线客户端</div>
          </div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-icon" style="--icon-color: var(--wq-warning); --icon-bg: rgba(216, 160, 18, 0.12)">
            <el-icon :size="22"><Share /></el-icon>
          </div>
          <div class="stat-body">
            <div class="stat-num">{{ mappingCount }}</div>
            <div class="stat-label">端口映射数</div>
          </div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-icon" style="--icon-color: var(--wq-primary-dark); --icon-bg: var(--wq-primary-bg)">
            <el-icon :size="22"><DataLine /></el-icon>
          </div>
          <div class="stat-body">
            <div class="stat-num">{{ fmtRate(totalRate) }}</div>
            <div class="stat-label">实时吞吐 <span class="muted">最近 10 分钟</span></div>
          </div>
          <div ref="sparkEl" class="spark"></div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="table-card">
      <template #header>
        <div class="card-head"><span>客户端列表</span><el-button type="primary" size="small" @click="$router.push('/config')">管理配置</el-button></div>
      </template>
      <el-table :data="filtered" v-loading="loading" stripe>
        <el-table-column prop="name" label="名称" min-width="140" />
        <el-table-column label="clientKey" min-width="180">
          <template #default="{ row }">
            <code class="key-text">{{ row.clientKey }}</code>
            <el-button link size="small" :icon="CopyDocument" @click="copy(row.clientKey)" />
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <span class="status-cell" :class="row.status === 1 ? 'on' : 'off'">
              <span class="status-dot" :class="{ 'pulse-dot': row.status === 1, 'is-off': row.status !== 1 }"></span>
              {{ row.status === 1 ? '在线' : '离线' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="IP" width="130">
          <template #default="{ row }">
            <span v-if="row.clientIp">{{ row.clientIp }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="在线时长" width="120">
          <template #default="{ row }">
            <span v-if="row.status === 1 && row.onlineTime">{{ fmtDuration(row.onlineTime) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="延迟" width="90">
          <template #default="{ row }">
            <span v-if="row.status === 1 && row.latency >= 0" :class="latencyClass(row.latency)">{{ row.latency }}ms</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="标签" min-width="120">
          <template #default="{ row }">
            <el-tag v-for="t in row.tags || []" :key="t" size="small" effect="plain" class="mapping-tag">{{ t }}</el-tag>
            <span v-if="!row.tags || row.tags.length === 0" class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="端口映射" min-width="240">
          <template #default="{ row }">
            <el-tag v-for="(m, i) in row.proxyMappings" :key="i" size="small" class="mapping-tag" :type="m.type === 'udp' ? 'warning' : m.type === 'http' ? 'success' : m.type === 'stcp' ? 'danger' : m.type === 'static_file' ? 'info' : 'primary'" effect="plain">
              {{ m.type === 'udp' ? 'UDP ' : m.type === 'http' ? 'HTTP ' : m.type === 'stcp' ? 'STCP ' : m.type === 'static_file' ? 'FILE ' : '' }}{{ m.type === 'http' ? m.host : m.inetPort ?? '' }} → {{ m.lan }}
            </el-tag>
            <span v-if="!row.proxyMappings || row.proxyMappings.length === 0" class="muted">无</span>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, nextTick } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Search, CopyDocument, Monitor, Connection, Share, DataLine } from '@element-plus/icons-vue'
import * as echarts from 'echarts'
import { copyText } from '../utils/clipboard'
import { onRealtime, realtimeConnected } from '../realtime'
import Layout from './Layout.vue'
import { api, type ClientDef, type TrafficRow } from '../api'

const clients = ref<ClientDef[]>([])
const loading = ref(false)
const kw = ref('')
const sparkEl = ref<HTMLElement>()
const totalRate = ref(0)
let timer: number | undefined
let sparkTimer: number | undefined
let offRealtime: (() => void) | undefined
let chart: echarts.ECharts | undefined

const filtered = computed(() => {
  const k = kw.value.trim().toLowerCase()
  const tf = tagFilter.value
  return clients.value.filter(c => {
    if (tf.length > 0) {
      const tags = c.tags || []
      if (!tf.every(t => tags.includes(t))) return false
    }
    if (!k) return true
    return (c.name || '').toLowerCase().includes(k) || (c.clientKey || '').toLowerCase().includes(k)
      || (c.tags || []).some(t => t.toLowerCase().includes(k))
  })
})
const tagFilter = ref<string[]>([])
const allTags = computed(() => {
  const set = new Set<string>()
  for (const c of clients.value) {
    for (const t of c.tags || []) set.add(t)
  }
  return Array.from(set)
})

async function copy(text: string) {
  const ok = await copyText(text)
  if (ok) {
    ElMessage.success('已复制')
  } else {
    ElMessage.warning('复制失败，请手动选择复制')
  }
}

const onlineCount = computed(() => clients.value.filter(c => c.status === 1).length)
const mappingCount = computed(() => clients.value.reduce((n, c) => n + (c.proxyMappings?.length || 0), 0))

function latencyClass(ms: number) {
  if (ms < 50) return 'lat-good'
  if (ms < 200) return 'lat-mid'
  return 'lat-bad'
}

function fmtDuration(from: number) {
  const s = Math.floor((Date.now() - from) / 1000)
  if (s < 0) return '-'
  const d = Math.floor(s / 86400)
  const h = Math.floor(s % 86400 / 3600)
  const m = Math.floor(s % 3600 / 60)
  if (d > 0) return `${d}天${h}小时`
  if (h > 0) return `${h}小时${m}分`
  return `${m}分${s % 60}秒`
}

function fmtRate(kbps: number) {
  if (!kbps || kbps <= 0) return '0 KB/s'
  if (kbps >= 1024) return (kbps / 1024).toFixed(1) + ' MB/s'
  if (kbps >= 1) return kbps.toFixed(1) + ' KB/s'
  return (kbps * 1024).toFixed(0) + ' B/s'
}

/** 最近 10 分钟全端口吞吐迷你趋势 */
async function loadSpark() {
  try {
    const resp = await api.trafficHistory(10)
    if (resp.code !== 20000) return
    const rows: TrafficRow[] = resp.data || []
    const byTime = new Map<number, number>()
    for (const r of rows) {
      byTime.set(r.time, (byTime.get(r.time) || 0) + r.readBytes + r.wroteBytes)
    }
    const times = Array.from(byTime.keys()).sort((a, b) => a - b)
    if (!times.length) return
    const rateSeries = times.map(t => Number((byTime.get(t)! / 10 / 1024).toFixed(2)))
    totalRate.value = rateSeries[rateSeries.length - 1]
    await nextTick()
    if (!sparkEl.value) return
    if (!chart) {
      chart = echarts.init(sparkEl.value)
      window.addEventListener('resize', () => chart?.resize())
    }
    const dark = document.documentElement.classList.contains('dark')
    const axisColor = dark ? '#5b6472' : '#a6adba'
    chart.setOption({
      grid: { left: 2, right: 2, top: 4, bottom: 0 },
      xAxis: { type: 'category', data: times.map(t => t), show: false, axisLine: { show: false } },
      yAxis: { type: 'value', show: false },
      tooltip: { trigger: 'axis', valueFormatter: (v: number) => fmtRate(v) },
      series: [{
        type: 'line', smooth: true, showSymbol: false, data: rateSeries,
        lineStyle: { width: 1.5, color: '#0d9488' },
        areaStyle: { opacity: 0.18, color: '#0d9488' }
      }],
      textStyle: { color: axisColor }
    })
  } catch { /* ignore */ }
}

async function load() {
  loading.value = true
  try {
    const resp = await api.configDetail()
    if (resp.code === 20000) {
      clients.value = resp.data || []
    }
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  load()
  loadSpark()
  // 实时推送：快照到达直接刷新客户端列表，WS 未连接时回退 10s 轮询
  offRealtime = onRealtime((msg) => {
    if (msg.type === 'snapshot' && msg.data?.clients) {
      clients.value = msg.data.clients
    }
  })
  timer = window.setInterval(() => {
    if (!realtimeConnected()) load()
  }, 10000)
  sparkTimer = window.setInterval(loadSpark, 10000)
})
onUnmounted(() => {
  timer && clearInterval(timer)
  sparkTimer && clearInterval(sparkTimer)
  offRealtime?.()
  chart?.dispose()
  chart = undefined
})
</script>

<style scoped>
.lat-good { color: var(--wq-success); font-weight: 600; }
.lat-mid { color: var(--wq-warning); font-weight: 600; }
.lat-bad { color: var(--wq-danger); font-weight: 600; }
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: var(--wq-text-1); font-size: 20px; }
.cards { margin-bottom: 16px; }
.stat-card :deep(.el-card__body) {
  display: flex;
  align-items: center;
  gap: 14px;
  position: relative;
  transition: box-shadow 0.25s ease;
}
.stat-card:hover { box-shadow: var(--wq-shadow-card-hover); }
.stat-icon {
  width: 46px;
  height: 46px;
  border-radius: var(--wq-radius);
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--icon-color);
  background: var(--icon-bg);
  flex-shrink: 0;
}
.stat-body { flex: 1; min-width: 0; }
.stat-num { font-size: 28px; font-weight: 700; color: var(--wq-text-1); line-height: 1.2; font-variant-numeric: tabular-nums; }
.stat-num.success { color: var(--wq-success); display: flex; align-items: center; gap: 8px; }
.stat-label { color: var(--wq-text-3); font-size: 12px; margin-top: 3px; }
.pulse-dot {
  width: 10px; height: 10px; border-radius: 50%;
  background: var(--wq-success);
  box-shadow: 0 0 0 0 rgba(34, 165, 95, 0.5);
  animation: pulse 2s infinite;
  flex-shrink: 0;
}
.pulse-dot.is-off { background: var(--wq-text-4); animation: none; box-shadow: none; }
@keyframes pulse {
  0% { box-shadow: 0 0 0 0 rgba(34, 165, 95, 0.5); }
  70% { box-shadow: 0 0 0 8px rgba(34, 165, 95, 0); }
  100% { box-shadow: 0 0 0 0 rgba(34, 165, 95, 0); }
}
.spark { position: absolute; left: 0; right: 0; bottom: 0; height: 34px; opacity: 0.85; pointer-events: none; }
.status-cell { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; }
.status-cell.on { color: var(--wq-success); font-weight: 600; }
.status-cell.off { color: var(--wq-text-3); }
.status-dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
.status-dot.is-off { background: var(--wq-text-4); }
.card-head { display: flex; justify-content: space-between; align-items: center; }
.table-card { border-radius: var(--wq-radius-lg); border: none; box-shadow: var(--wq-shadow-card); }
.mapping-tag { margin: 2px 6px 2px 0; }
.muted { color: var(--wq-text-4); font-size: 12px; font-weight: 400; }
.key-text { background: var(--wq-bg-code); padding: 2px 8px; border-radius: 4px; font-size: 12px; color: var(--wq-primary-dark); }
</style>
