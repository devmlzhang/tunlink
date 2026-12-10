<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>事件日志</h2>
      <div>
        <el-select v-model="level" style="width: 120px; margin-right: 10px">
          <el-option label="全部级别" value="" />
          <el-option label="信息" value="info" />
          <el-option label="警告" value="warn" />
          <el-option label="错误" value="error" />
        </el-select>
        <el-input v-model="kw" placeholder="搜索 clientKey / 内容" clearable style="width: 200px; margin-right: 10px" />
        <el-button :icon="Refresh" circle @click="load" style="margin-right: 10px" />
        <el-popconfirm title="确认清空全部事件？" @confirm="clearAll">
          <template #reference>
            <el-button type="danger" plain>清空</el-button>
          </template>
        </el-popconfirm>
      </div>
    </div>

    <el-card shadow="never">
      <el-table :data="filtered" v-loading="loading" stripe size="small" height="calc(100vh - 240px)">
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ fmtTime(row.time) }}</template>
        </el-table-column>
        <el-table-column label="级别" width="90">
          <template #default="{ row }">
            <el-tag :type="levelTag(row.level)" effect="dark" size="small">{{ levelText(row.level) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="type" label="类型" width="90" />
        <el-table-column prop="clientKey" label="clientKey" min-width="120">
          <template #default="{ row }">
            <code v-if="row.clientKey" class="key-text">{{ row.clientKey }}</code>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column prop="message" label="内容" min-width="360" />
      </el-table>
      <div class="foot">
        <span class="muted">共 {{ filtered.length }} 条（服务端保留最近 1000 条）</span>
        <span class="muted">实时推送，断线自动回退轮询</span>
      </div>
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { onRealtime, realtimeConnected } from '../realtime'
import Layout from './Layout.vue'
import { api, type EventItem } from '../api'

const events = ref<EventItem[]>([])
const loading = ref(false)
const level = ref('')
const kw = ref('')
let timer: number | undefined
let offRealtime: (() => void) | undefined

/** 实时事件下发：与当前级别过滤匹配且比列表首条新时插入队首 */
function onPushedEvent(data: any) {
  if (!data || typeof data.time !== 'number') return
  if (level.value && data.level !== level.value) return
  const first = events.value[0]
  if (first && data.time < first.time) return
  events.value.unshift(data as EventItem)
  if (events.value.length > 1000) events.value.pop()
}

const filtered = computed(() => {
  const k = kw.value.trim().toLowerCase()
  return events.value.filter(e =>
    (!level.value || e.level === level.value) &&
    (!k || (e.clientKey || '').toLowerCase().includes(k) || (e.message || '').toLowerCase().includes(k)))
})

function levelTag(level: string) {
  if (level === 'error') return 'danger'
  if (level === 'warn') return 'warning'
  return 'info'
}

function levelText(level: string) {
  if (level === 'error') return '错误'
  if (level === 'warn') return '警告'
  return '信息'
}

function fmtTime(t: number) {
  const d = new Date(t)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

async function load() {
  loading.value = true
  try {
    const resp = await api.eventsList(500)
    if (resp.code === 20000) {
      events.value = resp.data || []
    }
  } finally {
    loading.value = false
  }
}

async function clearAll() {
  const resp = await api.eventsClear()
  if (resp.code === 20000) {
    ElMessage.success('已清空')
    load()
  } else {
    ElMessage.error(resp.message || '操作失败')
  }
}

onMounted(() => {
  load()
  // 实时事件推送：WS 未连接时回退 5s 轮询
  offRealtime = onRealtime((msg) => {
    if (msg.type === 'event') onPushedEvent(msg.data)
  })
  timer = window.setInterval(() => {
    if (!realtimeConnected()) load()
  }, 5000)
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
