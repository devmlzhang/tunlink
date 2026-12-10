<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>数据统计</h2>
      <div>
        <el-select v-model="range" @change="loadChart" style="width: 130px; margin-right: 10px">
          <el-option label="最近 10 分钟" :value="10" />
          <el-option label="最近 1 小时" :value="60" />
          <el-option label="最近 6 小时" :value="360" />
          <el-option label="最近 24 小时" :value="1440" />
        </el-select>
        <el-select v-model="chartPorts" multiple collapse-tags placeholder="全部端口" @change="renderChart" style="width: 200px; margin-right: 10px">
          <el-option v-for="p in availablePorts" :key="p" :label="p" :value="p" />
        </el-select>
        <el-switch v-model="autoReset" active-text="读取即重置" style="margin-right: 12px" />
        <el-switch v-model="autoRefresh" active-text="自动刷新" @change="setupTimer" style="margin-right: 12px" />
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-card shadow="never" class="chart-card">
      <template #header><span>流量趋势（每 10 秒采样）</span></template>
      <div ref="chartEl" class="chart" />
    </el-card>

    <el-card shadow="never">
      <el-table :data="rows" v-loading="loading" stripe>
        <el-table-column prop="port" label="端口" width="100" sortable />
        <el-table-column prop="readBytes" label="读流量" min-width="120" sortable>
          <template #default="{ row }">{{ fmt(row.readBytes) }}</template>
        </el-table-column>
        <el-table-column prop="wroteBytes" label="写流量" min-width="120" sortable>
          <template #default="{ row }">{{ fmt(row.wroteBytes) }}</template>
        </el-table-column>
        <el-table-column prop="readMsgs" label="读消息数" width="120" sortable />
        <el-table-column prop="wroteMsgs" label="写消息数" width="120" sortable />
        <el-table-column prop="channels" label="当前连接数" width="120" sortable />
        <el-table-column label="采集时间" min-width="170">
          <template #default="{ row }">{{ new Date(row.timestamp).toLocaleString() }}</template>
        </el-table-column>
      </el-table>
      <el-empty v-if="rows.length === 0 && !loading" description="暂无流量数据（产生用户请求后出现）" />
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import * as echarts from 'echarts'
import { Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, type Metrics, type TrafficRow } from '../api'

const rows = ref<Metrics[]>([])
const loading = ref(false)
const autoReset = ref(false)
const autoRefresh = ref(true)
const range = ref(60)
const chartPorts = ref<number[]>([])
const history = ref<TrafficRow[]>([])
const chartEl = ref<HTMLDivElement>()
let chart: echarts.ECharts | undefined
let timer: number | undefined

const availablePorts = computed(() => {
  const set = new Set<number>()
  for (const r of history.value) set.add(r.port)
  return Array.from(set).sort((a, b) => a - b)
})

function fmt(bytes: number): string {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1048576) return (bytes / 1024).toFixed(2) + ' KB'
  if (bytes < 1073741824) return (bytes / 1048576).toFixed(2) + ' MB'
  return (bytes / 1073741824).toFixed(2) + ' GB'
}

async function loadChart() {
  const resp = await api.trafficHistory(range.value)
  if (resp.code === 20000) {
    history.value = resp.data || []
    renderChart()
  }
}

function renderChart() {
  if (!chartEl.value) return
  if (!chart) {
    chart = echarts.init(chartEl.value)
    window.addEventListener('resize', () => chart?.resize())
  }
  // 过滤端口（未选=全部），按时间聚合
  const selected = chartPorts.value
  const byTime = new Map<number, { read: number, wrote: number }>()
  for (const r of history.value) {
    if (selected.length && !selected.includes(r.port)) continue
    const bucket = byTime.get(r.time) || { read: 0, wrote: 0 }
    bucket.read += r.readBytes
    bucket.wrote += r.wroteBytes
    byTime.set(r.time, bucket)
  }
  const times = Array.from(byTime.keys()).sort((a, b) => a - b)
  const rate = (bytes: number) => bytes / 10 // 每 10 秒采样 -> B/s
  const readSeries = times.map(t => (rate(byTime.get(t)!.read) / 1024).toFixed(2))
  const wroteSeries = times.map(t => (rate(byTime.get(t)!.wrote) / 1024).toFixed(2))
  const labels = times.map(t => {
    const d = new Date(t)
    const p = (n: number) => String(n).padStart(2, '0')
    return range.value <= 60
      ? `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
      : `${p(d.getHours())}:${p(d.getMinutes())}`
  })
  chart.setOption({
    tooltip: { trigger: 'axis', valueFormatter: (v: string) => v + ' KB/s' },
    legend: { data: ['上行', '下行'] },
    grid: { left: 50, right: 20, top: 30, bottom: 24 },
    xAxis: { type: 'category', data: labels },
    yAxis: { type: 'value', name: 'KB/s', axisLabel: { formatter: (v: number) => v >= 1024 ? (v / 1024).toFixed(1) + 'M' : v } },
    series: [
      { name: '上行', type: 'line', smooth: true, showSymbol: false, areaStyle: { opacity: 0.15 }, data: readSeries, itemStyle: { color: '#409eff' } },
      { name: '下行', type: 'line', smooth: true, showSymbol: false, areaStyle: { opacity: 0.15 }, data: wroteSeries, itemStyle: { color: '#67c23a' } }
    ]
  }, true)
}

async function load() {
  loading.value = true
  try {
    const resp = autoReset.value ? await api.metricsGetAndReset() : await api.metricsGet()
    if (resp.code === 20000) {
      rows.value = resp.data || []
    }
  } finally {
    loading.value = false
  }
}

function setupTimer() {
  if (timer) {
    clearInterval(timer)
    timer = undefined
  }
  if (autoRefresh.value) {
    timer = window.setInterval(() => { load(); loadChart() }, 5000)
  }
}

onMounted(() => {
  load()
  loadChart()
  setupTimer()
})
onUnmounted(() => timer && clearInterval(timer))
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.chart-card { margin-bottom: 16px; }
.chart { height: 280px; width: 100%; }
</style>
