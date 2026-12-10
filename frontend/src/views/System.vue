<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>系统监控</h2>
      <div>
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-row :gutter="16" class="cards">
      <el-col :span="6">
        <el-card shadow="hover">
          <div class="stat-num">{{ info.version }}</div>
          <div class="stat-label">服务端版本</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover">
          <div class="stat-num online">{{ info.clientsOnline }} / {{ info.clientsTotal }}</div>
          <div class="stat-label">在线客户端 / 总数</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover">
          <div class="stat-num">{{ info.portsBound }} / {{ info.portsTotal }}</div>
          <div class="stat-label">已绑定 / 配置公网端口</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover">
          <div class="stat-num">{{ fmtUptime(info.uptimeMillis) }}</div>
          <div class="stat-label">服务运行时长</div>
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="16">
      <el-col :span="12">
        <el-card shadow="never" class="table-card">
          <template #header><span>JVM 运行环境</span></template>
          <el-descriptions :column="1" border>
            <el-descriptions-item label="版本">{{ info.version }}</el-descriptions-item>
            <el-descriptions-item label="Java 版本">{{ info.javaVersion }}</el-descriptions-item>
            <el-descriptions-item label="操作系统">{{ info.osName }}</el-descriptions-item>
            <el-descriptions-item label="运行时长">{{ fmtUptime(info.uptimeMillis) }}</el-descriptions-item>
            <el-descriptions-item label="线程数">{{ info.threadCount }}</el-descriptions-item>
            <el-descriptions-item label="堆内存">
              <div class="mem-line">
                <el-progress :percentage="heapPercent" :stroke-width="14" :format="() => heapPercent + '%'" />
                <span class="mem-text">{{ fmtBytes(info.heapUsed) }} / {{ fmtBytes(info.heapMax) }}</span>
              </div>
            </el-descriptions-item>
          </el-descriptions>
        </el-card>
      </el-col>
      <el-col :span="12">
        <el-card shadow="never" class="table-card">
          <template #header><span>代理概况</span></template>
          <el-descriptions :column="1" border>
            <el-descriptions-item label="端口映射总数">{{ info.mappingsTotal }}</el-descriptions-item>
            <el-descriptions-item label="活跃连接数">{{ info.activeChannels }}</el-descriptions-item>
            <el-descriptions-item label="累计接收流量">{{ fmtBytes(info.readBytes) }}</el-descriptions-item>
            <el-descriptions-item label="累计发送流量">{{ fmtBytes(info.wroteBytes) }}</el-descriptions-item>
            <el-descriptions-item label="事件保留">SQLite 30 天（事件日志页查看）</el-descriptions-item>
            <el-descriptions-item label="流量历史">每 10 秒采样，保留 7 天</el-descriptions-item>
          </el-descriptions>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header><span>告警通知（Webhook）</span></template>
      <el-form label-width="110px" style="max-width: 640px">
        <el-form-item label="启用告警">
          <el-switch v-model="alarm.enabled" />
        </el-form-item>
        <el-form-item label="Webhook 地址">
          <el-input v-model="alarm.url" placeholder="http://...（飞书/钉钉机器人或任意接收 JSON POST 的地址）" />
        </el-form-item>
        <el-form-item label="推送渠道">
          <el-select v-model="alarm.channel" style="width: 200px">
            <el-option label="自动识别" value="auto" />
            <el-option label="飞书机器人" value="feishu" />
            <el-option label="钉钉机器人" value="dingtalk" />
            <el-option label="Telegram" value="telegram" />
            <el-option label="自定义 JSON" value="custom" />
          </el-select>
          <span v-if="alarm.channel === 'telegram'" class="alarm-hint" style="margin-left: 8px">
            URL 需携带 chat_id 参数，如 .../sendMessage?chat_id=123456
          </span>
        </el-form-item>
        <el-form-item label="触发级别">
          <el-select v-model="alarm.minLevel" style="width: 200px">
            <el-option label="警告及以上" value="warn" />
            <el-option label="仅错误" value="error" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="savingAlarm" @click="saveAlarm">保存设置</el-button>
          <el-button @click="testAlarm">发送测试</el-button>
          <span class="alarm-hint">飞书/钉钉/Telegram 自动按机器人格式组包；自定义渠道推送体：{"time","level","type","clientKey","message"}</span>
        </el-form-item>
      </el-form>
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, type SystemInfo } from '../api'

const info = ref<SystemInfo>({
  version: '-',
  javaVersion: '-',
  osName: '-',
  uptimeMillis: 0,
  heapUsed: 0,
  heapMax: 0,
  threadCount: 0,
  clientsTotal: 0,
  clientsOnline: 0,
  mappingsTotal: 0,
  portsTotal: 0,
  portsBound: 0,
  readBytes: 0,
  wroteBytes: 0,
  activeChannels: 0
})
let timer: number | undefined

const alarm = reactive({ enabled: false, url: '', minLevel: 'warn', channel: 'auto' })
const savingAlarm = ref(false)

async function loadAlarm() {
  const resp = await api.settingsGet()
  if (resp.code === 20000 && resp.data) {
    alarm.enabled = resp.data['alarm.enabled'] === '1'
    alarm.url = resp.data['alarm.url'] || ''
    alarm.minLevel = resp.data['alarm.minLevel'] || 'warn'
    alarm.channel = resp.data['alarm.channel'] || 'auto'
  }
}

async function saveAlarm() {
  savingAlarm.value = true
  try {
    await api.settingsUpdate('alarm.enabled', alarm.enabled ? '1' : '0')
    await api.settingsUpdate('alarm.url', alarm.url.trim())
    await api.settingsUpdate('alarm.minLevel', alarm.minLevel)
    await api.settingsUpdate('alarm.channel', alarm.channel)
    ElMessage.success('已保存')
  } finally {
    savingAlarm.value = false
  }
}

async function testAlarm() {
  const resp = await api.alarmTest(alarm.url.trim() || undefined)
  if (resp.code === 20000) {
    ElMessage.success(resp.message)
  } else {
    ElMessage.error(resp.message)
  }
}

const heapPercent = computed(() => {
  if (!info.value.heapMax) return 0
  return Math.round(info.value.heapUsed / info.value.heapMax * 100)
})

function fmtUptime(ms: number) {
  if (!ms) return '-'
  const s = Math.floor(ms / 1000)
  const d = Math.floor(s / 86400)
  const h = Math.floor(s % 86400 / 3600)
  const m = Math.floor(s % 3600 / 60)
  if (d > 0) return `${d}天${h}小时`
  if (h > 0) return `${h}小时${m}分`
  return `${m}分${s % 60}秒`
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

async function load() {
  const resp = await api.systemInfo()
  if (resp.code === 20000 && resp.data) {
    info.value = resp.data
  }
}

onMounted(() => {
  load()
  loadAlarm()
  timer = window.setInterval(load, 5000)
})
onUnmounted(() => timer && clearInterval(timer))
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.cards { margin-bottom: 16px; }
.stat-num { font-size: 26px; font-weight: 700; color: #243249; }
.stat-num.online { color: #67c23a; }
.stat-label { color: #8892a4; font-size: 13px; margin-top: 4px; }
.mem-line { display: flex; align-items: center; gap: 10px; width: 100%; }
.mem-line :deep(.el-progress) { flex: 1; }
.mem-text { color: #606266; font-size: 12px; white-space: nowrap; }
.alarm-hint { margin-left: 12px; color: #a6adba; font-size: 12px; }
</style>
