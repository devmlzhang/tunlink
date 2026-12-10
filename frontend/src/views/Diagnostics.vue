<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>一键诊断</h2>
      <el-button type="primary" :icon="Search" :loading="running" @click="run">开始诊断</el-button>
    </div>

    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 16px"
      title="自动体检：端口绑定、客户端在线、后端健康、配置合法性、白名单格式、证书加载、默认密码、近期错误事件" />

    <el-card shadow="never" v-if="results.length">
      <el-table :data="results" stripe>
        <el-table-column label="级别" width="90">
          <template #default="{ row }">
            <el-tag :type="row.level === 'error' ? 'danger' : row.level === 'warn' ? 'warning' : 'success'"
              effect="dark" size="small">
              {{ row.level === 'error' ? '错误' : row.level === 'warn' ? '警告' : '正常' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="item" label="检查项" width="140" />
        <el-table-column prop="message" label="描述与建议" min-width="480" />
      </el-table>
    </el-card>
    <el-empty v-else description="点击右上角「开始诊断」运行体检" />

    <el-card shadow="never" class="probe-card">
      <template #header><span>内网探测（定位"慢在哪一段"）</span></template>
      <div class="probe-bar">
        <el-select v-model="probeKey" placeholder="选择客户端" style="width: 240px" :disabled="probing">
          <el-option v-for="c in clients" :key="c.clientKey" :value="c.clientKey"
            :label="(c.name || c.clientKey) + (c.status === 1 ? '（在线）' : '（离线）')"
            :disabled="c.status !== 1" />
        </el-select>
        <el-button type="primary" :loading="probing" :disabled="!probeKey" @click="doProbe">开始探测</el-button>
        <span class="probe-hint">客户端将逐个 TCP 连接其映射的内网服务并回传耗时，UDP 目标不支持连接级探测</span>
      </div>
      <el-table v-if="probeResults.length" :data="probeResults" stripe size="small" style="margin-top: 12px">
        <el-table-column prop="lan" label="内网目标" min-width="200" />
        <el-table-column label="结果" width="90">
          <template #default="{ row }">
            <el-tag :type="row.ok ? 'success' : 'danger'" size="small">{{ row.ok ? '可达' : '失败' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="耗时" width="100">
          <template #default="{ row }"><span v-if="row.ok">{{ row.costMs }}ms</span><span v-else>-</span></template>
        </el-table-column>
        <el-table-column prop="error" label="说明" min-width="220" />
      </el-table>
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, type ClientDef, type DiagnosticItem, type LanProbeResult } from '../api'

const results = ref<DiagnosticItem[]>([])
const running = ref(false)
const clients = ref<ClientDef[]>([])
const probeKey = ref('')
const probing = ref(false)
const probeResults = ref<LanProbeResult[]>([])

async function run() {
  running.value = true
  try {
    const resp = await api.diagnose()
    if (resp.code === 20000) {
      results.value = resp.data || []
    }
  } finally {
    running.value = false
  }
}

async function doProbe() {
  probing.value = true
  probeResults.value = []
  try {
    const resp = await api.probeLan(probeKey.value)
    if (resp.code === 20000) {
      probeResults.value = resp.data || []
      if (probeResults.value.length === 0) {
        ElMessage.info('该客户端没有启用的内网映射')
      }
    } else {
      ElMessage.error(resp.message || '探测失败')
    }
  } finally {
    probing.value = false
  }
}

onMounted(async () => {
  const resp = await api.configDetail()
  if (resp.code === 20000) {
    clients.value = resp.data || []
    const firstOnline = clients.value.find(c => c.status === 1)
    if (firstOnline) probeKey.value = firstOnline.clientKey
  }
})
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.probe-card { margin-top: 16px; }
.probe-bar { display: flex; align-items: center; gap: 12px; }
.probe-hint { color: #a6adba; font-size: 12px; }
</style>
