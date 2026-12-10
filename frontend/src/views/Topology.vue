<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>网络拓扑</h2>
      <div>
        <el-switch v-model="autoRefresh" active-text="自动刷新" @change="setupTimer" style="margin-right: 12px" />
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-card shadow="never">
      <template #header><span>客户端 → 服务端 → 内网服务（连线粗细为活跃连接数，悬浮看流量）</span></template>
      <div ref="chartEl" class="chart" />
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import * as echarts from 'echarts'
import { Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, type ClientDef, type ConnectionInfo, type Metrics } from '../api'

const chartEl = ref<HTMLDivElement>()
const autoRefresh = ref(true)
let chart: echarts.ECharts | undefined
let timer: number | undefined

async function load() {
  const [cfgResp, connResp, metricsResp] = await Promise.all([
    api.configDetail(), api.connectionsList(), api.metricsGet()
  ])
  if (cfgResp.code !== 20000) {
    return
  }
  const clients = cfgResp.data || []
  const conns: ConnectionInfo[] = connResp.code === 20000 ? (connResp.data || []) : []
  const metrics: Metrics[] = metricsResp.code === 20000 ? (metricsResp.data || []) : []

  // 服务端中心节点
  const nodes: any[] = [{
    id: 'server', name: 'Tunlink服务端', category: 0, symbolSize: 70,
    itemStyle: { color: '#409eff' },
    label: { show: true, position: 'bottom', color: '#243249' }
  }]
  const links: any[] = []

  for (const c of clients as ClientDef[]) {
    const online = c.status === 1
    const cid = 'client:' + c.clientKey
    // 客户端与服务端之间活跃连接数
    const connCount = conns.filter(x => x.clientKey === c.clientKey).length
    // 端口流量（字节）
    const ports = (c.proxyMappings || []).map(m => m.inetPort).filter((p): p is number => p != null)
    const bytes = metrics.filter(m => ports.includes(m.port))
      .reduce((n, m) => n + m.readBytes + m.wroteBytes, 0)

    nodes.push({
      id: cid, name: (c.name || c.clientKey.slice(0, 8)) + (online ? '' : '（离线）'),
      category: 1, symbolSize: 44,
      itemStyle: { color: online ? '#67c23a' : '#98a2b3' },
      label: { show: true, position: 'bottom', color: '#243249' }
    })
    links.push({
      source: cid, target: 'server',
      lineStyle: { width: Math.max(1, connCount), color: online ? '#67c23a' : '#c0c4cc', type: online ? 'solid' : 'dashed' },
      tooltip: { formatter: `${online ? '在线' : '离线'}｜活跃连接 ${connCount}｜累计流量 ${fmt(bytes)}` }
    })

    for (const m of c.proxyMappings || []) {
      const mid = 'map:' + c.clientKey + ':' + (m.inetPort ?? m.host ?? m.lan)
      const mConn = conns.filter(x => x.clientKey === c.clientKey
        && (m.inetPort == null || x.port === m.inetPort)).length
      const active = online && m.enabled !== false
      const label = m.type === 'http'
        ? `${m.host} → ${m.lan}`
        : `${m.inetPort}${m.portTo ? '-' + m.portTo : ''} → ${m.lan}`
      nodes.push({
        id: mid, name: label, category: 2, symbolSize: 34,
        itemStyle: { color: m.enabled === false ? '#dcdfe6' : active ? '#e6a23c' : '#98a2b3' },
        label: { show: true, position: 'bottom', fontSize: 11, color: '#606266' }
      })
      links.push({
        source: cid, target: mid,
        lineStyle: { width: Math.max(1, mConn), color: active ? '#e6a23c' : '#c0c4cc', type: active ? 'solid' : 'dashed' },
        tooltip: { formatter: `${m.type?.toUpperCase()}｜活跃连接 ${mConn}` }
      })
    }
  }

  if (!chart && chartEl.value) {
    chart = echarts.init(chartEl.value)
    window.addEventListener('resize', () => chart?.resize())
  }
  chart?.setOption({
    tooltip: { show: true },
    legend: { data: ['服务端', '客户端', '内网服务'], bottom: 0 },
    series: [{
      type: 'graph', layout: 'force', roam: true, draggable: true,
      force: { repulsion: 320, edgeLength: 120 },
      categories: [{ name: '服务端' }, { name: '客户端' }, { name: '内网服务' }],
      data: nodes, links: links,
      emphasis: { focus: 'adjacency' }
    }]
  }, true)
}

function fmt(n: number) {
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

function setupTimer() {
  if (timer) {
    clearInterval(timer)
    timer = undefined
  }
  if (autoRefresh.value) {
    timer = window.setInterval(load, 10000)
  }
}

onMounted(() => {
  load()
  setupTimer()
})
onUnmounted(() => timer && clearInterval(timer))
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.chart { height: calc(100vh - 280px); min-height: 420px; width: 100%; }
</style>
