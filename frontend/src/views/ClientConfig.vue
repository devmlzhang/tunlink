<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>端口映射</h2>
      <div>
        <el-input v-model="kw" placeholder="搜索名称 / clientKey" :prefix-icon="Search" clearable style="width: 220px; margin-right: 10px" />
        <el-button @click="openSnapshots" style="margin-right: 10px">历史快照</el-button>
        <el-button @click="exportConfig" style="margin-right: 10px">导出配置</el-button>
        <el-button :icon="Refresh" circle @click="load" />
        <el-button type="primary" :icon="Plus" @click="addClient">新增客户端</el-button>
      </div>
    </div>

    <el-dialog v-model="snapVisible" title="配置快照（保留最近 20 份）" width="560px">
      <el-table :data="snapshots" size="small" max-height="420">
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ new Date(row.time).toLocaleString() }}</template>
        </el-table-column>
        <el-table-column prop="note" label="说明" min-width="160" />
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-popconfirm title="确认回滚到该快照？当前未保存的修改将丢失。" @confirm="rollback(row)">
              <template #reference>
                <el-button link type="warning" size="small">回滚</el-button>
              </template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="snapshots.length === 0" description="暂无快照（首次保存配置后自动生成）" />
    </el-dialog>

    <!-- 映射编辑弹窗 -->
    <el-dialog v-model="dlg.visible" :title="dlg.editIndex >= 0 ? '编辑映射' : '添加映射'" width="580px">
      <el-form label-width="100px">
        <el-form-item label="映射类型" required>
          <el-radio-group v-model="dlg.form.type">
            <el-radio-button label="tcp">TCP</el-radio-button>
            <el-radio-button label="udp">UDP</el-radio-button>
            <el-radio-button label="http">HTTP</el-radio-button>
          </el-radio-group>
          <div class="tip">TCP/UDP 按公网端口转发；HTTP 按域名分流，共享 vhost 端口</div>
        </el-form-item>
        <el-form-item v-if="dlg.form.type === 'http'" label="域名" required>
          <el-input v-model="dlg.form.host" placeholder="如 app.example.com" />
        </el-form-item>
        <el-form-item v-else label="公网端口" required>
          <el-input-number v-model="dlg.form.inetPort" :min="1" :max="65535" :controls="false" style="width: 110px" placeholder="18180" />
          <span class="sep">-</span>
          <el-input-number v-model="dlg.form.portTo" :min="1" :max="65535" :controls="false" style="width: 110px" placeholder="段尾(可选)" />
          <span class="tip">填写段尾可批量映射连续端口</span>
        </el-form-item>
        <el-form-item label="内网目标" required>
          <el-input v-model="dlg.form.lan" placeholder="内网真实服务地址，如 192.168.1.99:80" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="dlg.form.name" placeholder="如：内部官网" />
        </el-form-item>
        <el-form-item label="访问白名单">
          <el-input v-model="dlg.form.allowIps" placeholder="留空不限制；如 10.* , 172.16.1.5" />
        </el-form-item>
        <el-form-item label="限速 KB/s">
          <el-input-number v-model="dlg.form.speedLimit" :min="0" :step="64" controls-position="right" style="width: 140px" />
          <span class="tip">0 表示不限速（单连接上下行各限该值）</span>
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="dlg.form.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dlg.visible = false">取消</el-button>
        <el-button type="primary" @click="confirmMapping">确定</el-button>
      </template>
    </el-dialog>

    <el-card v-for="(client, ci) in filtered" :key="ci" shadow="never" class="client-card" v-loading="loading">
      <template #header>
        <div class="card-head">
          <div class="client-title">
            <el-tooltip :content="client.status === 1 && client.clientIp
                ? '连接 IP：' + client.clientIp + (client.clientVersion ? '，版本：' + client.clientVersion + '（协议 v' + client.protocolVersion + '）' : '')
                : '客户端未连接'" placement="top">
              <el-tag :type="client.status === 1 ? 'success' : 'info'" effect="dark" size="small">
                {{ client.status === 1 ? '在线' : '离线' }}
              </el-tag>
            </el-tooltip>
            <el-tag v-if="client.status === 1 && client.clientVersion" size="small" effect="plain" type="info">
              v{{ client.clientVersion }}
            </el-tag>
            <el-input v-model="client.name" placeholder="客户端名称" class="name-input" />
            <el-input v-model="client.clientKey" placeholder="clientKey（认证密钥）" class="key-input">
              <template #append>
                <el-button :icon="CopyDocument" @click="copyKey(client.clientKey)" />
              </template>
            </el-input>
            <el-tag size="small" effect="plain" type="info">{{ client.proxyMappings.length }} 条映射</el-tag>
          </div>
          <div>
            <el-button type="primary" size="small" :icon="Plus" @click="openAdd(ci)">添加映射</el-button>
            <el-button type="success" size="small" :loading="saving" @click="saveClient(ci)">保存</el-button>
            <el-popconfirm title="确认删除该客户端及其全部映射？" @confirm="removeClient(clients.indexOf(client))">
              <template #reference>
                <el-button type="danger" :icon="Delete" plain size="small">删除客户端</el-button>
              </template>
            </el-popconfirm>
          </div>
        </div>
      </template>

      <el-table :data="client.proxyMappings" size="small">
        <el-table-column label="备注" min-width="110">
          <template #default="{ row }">
            <span v-if="row.name">{{ row.name }}</span>
            <span v-else class="dim">-</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="80">
          <template #default="{ row }">
            <el-tag :type="typeTag(row.type)" size="small">{{ (row.type || 'tcp').toUpperCase() }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="公网入口" min-width="170">
          <template #default="{ row }">
            <span v-if="row.type === 'http'" class="mono">{{ row.host }}</span>
            <span v-else class="mono">{{ row.inetPort }}{{ row.portTo ? '-' + row.portTo : '' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="内网目标" min-width="150">
          <template #default="{ row }">
            <span class="mono">{{ row.lan }}</span>
          </template>
        </el-table-column>
        <el-table-column label="白名单" min-width="130">
          <template #default="{ row }">
            <span v-if="row.allowIps">{{ row.allowIps }}</span>
            <span v-else class="dim">不限制</span>
          </template>
        </el-table-column>
        <el-table-column label="限速" width="100">
          <template #default="{ row }">
            <span v-if="row.speedLimit">{{ row.speedLimit }} KB/s</span>
            <span v-else class="dim">不限</span>
          </template>
        </el-table-column>
        <el-table-column label="后端状态" width="92">
          <template #default="{ row }">
            <el-tooltip :content="row.healthError || '产生访问后自动检测'" placement="top">
              <el-tag :type="healthTag(row.health).type" size="small" effect="dark">{{ healthTag(row.health).text }}</el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="启用" width="70">
          <template #default="{ row }">
            <el-switch v-model="row.enabled" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110">
          <template #default="{ row, $index }">
            <el-button link type="primary" size="small" @click="openEdit(ci, $index)">编辑</el-button>
            <el-popconfirm title="确认删除该映射？" @confirm="client.proxyMappings.splice($index, 1)">
              <template #reference>
                <el-button link type="danger" size="small">删除</el-button>
              </template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="client.proxyMappings.length === 0" description="暂无映射，点击右上角「添加映射」" :image-size="60" />
    </el-card>

    <el-empty v-if="clients.length === 0 && !loading" description="暂无客户端，点击右上角新增" />
  </Layout>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Delete, Refresh, Search, CopyDocument } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, type ClientDef, type MappingDef, type Snapshot } from '../api'
import { copyText } from '../utils/clipboard'

const clients = ref<ClientDef[]>([])
const loading = ref(false)
const saving = ref(false)
const kw = ref('')
const snapVisible = ref(false)
const snapshots = ref<Snapshot[]>([])

const dlg = reactive({
  visible: false,
  clientIndex: -1,
  editIndex: -1,
  form: newForm()
})

function newForm() {
  return { type: 'tcp' as string, inetPort: null as number | null, portTo: null as number | null, host: '', lan: '', name: '', allowIps: '', speedLimit: 0, enabled: true }
}

const filtered = computed(() => {
  const k = kw.value.trim().toLowerCase()
  if (!k) return clients.value
  return clients.value.filter(c =>
    (c.name || '').toLowerCase().includes(k) || (c.clientKey || '').toLowerCase().includes(k))
})

onMounted(load)

async function load() {
  loading.value = true
  try {
    const resp = await api.configDetail()
    if (resp.code === 20000) {
      clients.value = (resp.data || []).map((c: ClientDef) => ({
        name: c.name || '',
        clientKey: c.clientKey || '',
        proxyMappings: (c.proxyMappings || []).map(m => ({
          inetPort: m.inetPort,
          lan: m.lan || '',
          name: m.name || '',
          type: m.type || 'tcp',
          portTo: m.portTo ?? null,
          allowIps: m.allowIps || '',
          enabled: m.enabled !== false,
          host: m.host || '',
          speedLimit: m.speedLimit ?? 0,
          health: m.health || 'unknown',
          healthError: m.healthError || null
        })),
        status: c.status,
        clientIp: c.clientIp,
        clientVersion: c.clientVersion || '',
        protocolVersion: c.protocolVersion || 0
      }))
    }
  } finally {
    loading.value = false
  }
}

function addClient() {
  const bytes = new Uint8Array(16)
  crypto.getRandomValues(bytes)
  const key = Array.from(bytes).map(b => b.toString(16).padStart(2, '0')).join('')
  clients.value.push({ name: '', clientKey: key, proxyMappings: [], status: 0 })
}

function removeClient(index: number) {
  clients.value.splice(index, 1)
}

async function copyKey(key: string) {
  if (!key) {
    ElMessage.warning('clientKey 为空')
    return
  }
  if (await copyText(key)) {
    ElMessage.success('已复制 clientKey')
  } else {
    ElMessage.error('复制失败')
  }
}

function openAdd(ci: number) {
  dlg.clientIndex = ci
  dlg.editIndex = -1
  dlg.form = newForm()
  dlg.visible = true
}

function openEdit(ci: number, mi: number) {
  const m = clients.value[ci].proxyMappings[mi]
  dlg.clientIndex = ci
  dlg.editIndex = mi
  dlg.form = {
    type: m.type || 'tcp',
    inetPort: m.inetPort,
    portTo: m.portTo ?? null,
    host: m.host || '',
    lan: m.lan || '',
    name: m.name || '',
    allowIps: m.allowIps || '',
    speedLimit: m.speedLimit ?? 0,
    enabled: m.enabled !== false
  }
  dlg.visible = true
}

function confirmMapping() {
  const f = dlg.form
  if (f.type === 'http') {
    if (!f.host.trim()) {
      ElMessage.warning('请填写域名')
      return
    }
  } else {
    if (!f.inetPort) {
      ElMessage.warning('请填写公网端口')
      return
    }
    if (f.portTo && f.portTo < f.inetPort) {
      ElMessage.warning('端口段结束端口需大于等于起始端口')
      return
    }
  }
  if (!f.lan.includes(':')) {
    ElMessage.warning('内网目标需为 ip:port 格式，如 192.168.1.99:80')
    return
  }
  // 端口冲突校验（排除自身）
  if (f.type !== 'http') {
    const size = f.portTo ? f.portTo - f.inetPort! + 1 : 1
    for (let ci = 0; ci < clients.value.length; ci++) {
      const maps = clients.value[ci].proxyMappings
      for (let mi = 0; mi < maps.length; mi++) {
        if (ci === dlg.clientIndex && mi === dlg.editIndex) continue
        const m = maps[mi]
        if ((m.type || 'tcp') !== f.type) continue
        const s = m.inetPort || 0
        const e = m.portTo ? m.portTo : s
        if (f.inetPort! <= e && s <= f.inetPort! + size - 1) {
          ElMessage.warning(`公网端口冲突：${m.inetPort}${m.portTo ? '-' + m.portTo : ''} 已被占用`)
          return
        }
      }
    }
  }
  const m: MappingDef = {
    inetPort: f.type === 'http' ? null : f.inetPort,
    lan: f.lan.trim(),
    name: f.name.trim(),
    type: f.type,
    portTo: f.type === 'http' ? null : (f.portTo ?? null),
    allowIps: f.allowIps.trim(),
    enabled: f.enabled,
    host: f.type === 'http' ? f.host.trim() : '',
    speedLimit: f.speedLimit ?? 0
  }
  const target = clients.value[dlg.clientIndex]
  if (dlg.editIndex >= 0) {
    target.proxyMappings[dlg.editIndex] = { ...target.proxyMappings[dlg.editIndex], ...m }
  } else {
    target.proxyMappings.push(m)
  }
  dlg.visible = false
  ElMessage.success(dlg.editIndex >= 0 ? '已更新，记得点击「保存」生效' : '已添加，记得点击「保存」生效')
}

function typeTag(type?: string) {
  switch (type) {
    case 'udp': return 'warning'
    case 'http': return 'success'
    default: return 'primary'
  }
}

function healthTag(health?: string): { type: 'success' | 'danger' | 'info' | 'primary', text: string } {
  switch (health) {
    case 'ok': return { type: 'success', text: '后端正常' }
    case 'fail': return { type: 'danger', text: '后端异常' }
    case 'off': return { type: 'info', text: '已停用' }
    default: return { type: 'primary', text: '待检测' }
  }
}

/** 保存单个客户端：先校验该客户端，再全量提交 */
async function saveClient(ci: number) {
  const c = clients.value[ci]
  if (!c.clientKey.trim()) {
    ElMessage.warning('clientKey 不能为空')
    return
  }
  const keyDup = clients.value.some((x, i) => i !== clients.value.indexOf(c) && x.clientKey === c.clientKey)
  if (keyDup) {
    ElMessage.error(`clientKey 重复: ${c.clientKey}`)
    return
  }
  for (const m of c.proxyMappings) {
    if (!m.lan.includes(':')) {
      ElMessage.error(`客户端 ${c.clientKey} 的映射需要 ip:port 格式的内网地址`)
      return
    }
    if (m.type === 'http') {
      if (!m.host || !m.host.trim()) {
        ElMessage.error(`客户端 ${c.clientKey} 的域名映射需要填写域名`)
        return
      }
      continue
    }
    if (!m.inetPort) {
      ElMessage.error(`客户端 ${c.clientKey} 的映射需要公网端口`)
      return
    }
    if (m.portTo && m.portTo < m.inetPort) {
      ElMessage.error(`端口段结束端口需 >= 起始端口: ${m.inetPort}-${m.portTo}`)
      return
    }
  }
  // 全局端口冲突校验
  const portSet = new Set<string>()
  for (const cc of clients.value) {
    for (const m of cc.proxyMappings) {
      if (m.type === 'http' || !m.inetPort) continue
      const size = m.portTo ? m.portTo - m.inetPort! + 1 : 1
      for (let i = 0; i < size; i++) {
        const p = `${m.type || 'tcp'}:${m.inetPort! + i}`
        if (portSet.has(p)) {
          ElMessage.error(`公网端口重复: ${m.inetPort! + i} (${m.type || 'tcp'})`)
          return
        }
        portSet.add(p)
      }
    }
  }
  await doSave()
}

async function doSave() {
  saving.value = true
  try {
    const resp = await api.configUpdate(clients.value)
    if (resp.code === 20000) {
      ElMessage.success('已保存')
      if (resp.warning) {
        ElMessage.warning({ message: resp.warning, duration: 8000 })
      }
      load()
    } else {
      ElMessage.error(resp.message || '保存失败')
    }
  } finally {
    saving.value = false
  }
}

async function openSnapshots() {
  const resp = await api.configSnapshots()
  if (resp.code === 20000) {
    snapshots.value = resp.data || []
    snapVisible.value = true
  }
}

async function rollback(row: Snapshot) {
  const resp = await api.configRollback(row.id)
  if (resp.code === 20000) {
    ElMessage.success('已回滚')
    snapVisible.value = false
    load()
  } else {
    ElMessage.error(resp.message || '回滚失败')
  }
}

async function exportConfig() {
  const resp = await api.configExport()
  if (resp.code === 20000) {
    const blob = new Blob([resp.data], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = 'tunlink-config.json'
    a.click()
    URL.revokeObjectURL(url)
  } else {
    ElMessage.error(resp.message || '导出失败')
  }
}
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.client-card { margin-bottom: 14px; }
.card-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.client-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.name-input { width: 170px; }
.key-input { width: 280px; }
.dim { color: #a6adba; font-size: 12px; }
.mono { font-family: Menlo, Consolas, monospace; font-size: 12px; }
.tip { color: #a6adba; font-size: 12px; margin-left: 8px; }
.sep { margin: 0 6px; color: #a6adba; }
</style>
