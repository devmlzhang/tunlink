<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>日志查看</h2>
      <div>
        <el-select v-model="level" style="width: 110px; margin-right: 10px" @change="load">
          <el-option label="全部级别" value="" />
          <el-option label="ERROR" value="ERROR" />
          <el-option label="WARN" value="WARN" />
          <el-option label="INFO" value="INFO" />
        </el-select>
        <el-input v-model="kw" placeholder="关键字过滤" clearable style="width: 180px; margin-right: 10px" @keyup.enter="load" />
        <el-select v-model="lines" style="width: 110px; margin-right: 10px" @change="load">
          <el-option label="200 行" :value="200" />
          <el-option label="500 行" :value="500" />
          <el-option label="1000 行" :value="1000" />
        </el-select>
        <el-switch v-model="autoRefresh" active-text="自动刷新" @change="setupTimer" style="margin-right: 12px" />
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-card shadow="never">
      <template #header>
        <span class="muted">{{ file || '未找到日志文件（app.home/logs/tunlink-server.log）' }}</span>
      </template>
      <div class="log-box" v-loading="loading">
        <div v-for="(line, i) in logLines" :key="i" class="log-line" :class="lineClass(line)">{{ line }}</div>
        <el-empty v-if="logLines.length === 0 && !loading" description="无匹配日志" />
      </div>
      <div class="foot">
        <span class="muted">{{ logLines.length }} 行（尾部倒序过滤后正序展示）</span>
        <span class="muted">{{ autoRefresh ? '每 3 秒自动刷新' : '手动刷新' }}</span>
      </div>
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api } from '../api'

const file = ref('')
const logLines = ref<string[]>([])
const loading = ref(false)
const level = ref('')
const kw = ref('')
const lines = ref(200)
const autoRefresh = ref(true)
let timer: number | undefined

function lineClass(line: string) {
  if (line.includes(' ERROR ')) return 'err'
  if (line.includes(' WARN ')) return 'warn'
  return ''
}

async function load() {
  loading.value = true
  try {
    const resp = await api.logTail(lines.value, kw.value.trim(), level.value)
    if (resp.code === 20000 && resp.data) {
      file.value = resp.data.file || ''
      logLines.value = resp.data.lines || []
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
    timer = window.setInterval(load, 3000)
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
.muted { color: #a6adba; font-size: 12px; }
.log-box {
  background: #0f172a;
  color: #cbd5e1;
  font-family: Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.7;
  border-radius: 6px;
  padding: 12px 16px;
  height: calc(100vh - 300px);
  overflow: auto;
}
.log-line { white-space: pre-wrap; word-break: break-all; }
.log-line.err { color: #f87171; }
.log-line.warn { color: #fbbf24; }
.foot { display: flex; justify-content: space-between; margin-top: 10px; }
</style>
