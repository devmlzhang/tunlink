<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>密钥管理</h2>
      <div>
        <el-input v-model="kw" placeholder="搜索名称 / clientKey" :prefix-icon="Search" clearable style="width: 220px; margin-right: 10px" />
        <el-button type="primary" :icon="Plus" @click="openAdd">新增密钥</el-button>
      </div>
    </div>

    <el-card shadow="never">
      <el-table :data="filtered" v-loading="loading" stripe>
        <el-table-column label="备注名称" min-width="160">
          <template #default="{ row }">
            <span v-if="row._editingName" @keyup.enter="confirmRename(row)">
              <el-input v-model="row.name" size="small" style="width: 140px" />
              <el-button link type="primary" size="small" @click="confirmRename(row)">确定</el-button>
            </span>
            <span v-else>{{ row.name || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="clientKey" min-width="220">
          <template #default="{ row }">
            <code class="key-text">{{ row.clientKey }}</code>
            <el-button link size="small" :icon="CopyDocument" @click="copy(row.clientKey)" />
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'" effect="dark" size="small">
              {{ row.status === 1 ? '在线' : '离线' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="端口映射" width="100">
          <template #default="{ row }">
            {{ row.proxyMappings.length }} 条
          </template>
        </el-table-column>
        <el-table-column label="操作" width="320">
          <template #default="{ row, $index }">
            <el-button link type="primary" size="small" @click="row._editingName = true">改名</el-button>
            <el-button link type="success" size="small" @click="openDeploy(row)">部署</el-button>
            <el-tooltip :disabled="row.status === 1" content="客户端离线时无法在线轮换，可使用重置密钥" placement="top">
              <span>
                <el-button link type="warning" size="small" :disabled="row.status !== 1" @click="rotateOnline(row)">在线轮换</el-button>
              </span>
            </el-tooltip>
            <el-button link type="warning" size="small" @click="regen(row)">重置密钥</el-button>
            <el-popconfirm :title="row.proxyMappings.length ? '该密钥下有端口映射，删除后一并清除，确认？' : '确认删除该密钥？'" width="260" @confirm="del($index)">
              <template #reference>
                <el-button link type="danger" size="small">删除</el-button>
              </template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="filtered.length === 0 && !loading" description="暂无密钥，点击右上角新增" />
    </el-card>

    <el-dialog v-model="addVisible" title="新增密钥" width="440px">
      <el-form label-width="80px">
        <el-form-item label="备注名称">
          <el-input v-model="addForm.name" placeholder="如：办公室电脑" />
        </el-form-item>
        <el-form-item label="clientKey">
          <el-input v-model="addForm.key">
            <template #append>
              <el-button @click="addForm.key = genKey()">随机生成</el-button>
            </template>
          </el-input>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="addVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="doAdd">创建</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="deployVisible" title="部署信息（发给别人即插即用）" width="560px">
      <el-form label-width="90px">
        <el-form-item label="服务器地址">
          <el-input v-model="deploy.server" placeholder="公网服务器 IP 或域名" />
        </el-form-item>
        <el-form-item label="TLS 加密">
          <el-switch v-model="deploy.ssl" active-text="启用" inactive-text="关闭" />
        </el-form-item>
        <el-form-item label="clientKey">
          <el-input :model-value="deployRow?.clientKey" readonly>
            <template #append>
              <el-button @click="copy(deployRow?.clientKey || '')">复制</el-button>
            </template>
          </el-input>
        </el-form-item>
        <el-form-item label="二维码">
          <div class="qr-wrap">
            <img v-if="qrData" :src="qrData" class="qr-img" alt="部署二维码" />
            <span v-else class="hint">生成中...</span>
          </div>
        </el-form-item>
        <el-form-item label="配置文本">
          <el-input :model-value="deployText" type="textarea" :rows="5" readonly />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :icon="CopyDocument" @click="copy(deployText)">一键复制全部</el-button>
          <span class="hint">接收方扫码或粘贴到客户端 config.properties 对应项即可接入</span>
        </el-form-item>
      </el-form>
    </el-dialog>
  </Layout>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Search, CopyDocument } from '@element-plus/icons-vue'
import QRCode from 'qrcode'
import { copyText } from '../utils/clipboard'
import Layout from './Layout.vue'
import { api, type ClientDef } from '../api'

interface KeyRow {
  name: string
  clientKey: string
  proxyMappings: { inetPort: number | null; lan: string; name: string; type?: string; portTo?: number | null; allowIps?: string | null; enabled?: boolean; host?: string | null }[]
  status?: number
  _editingName?: boolean
}

const rows = ref<KeyRow[]>([])
const loading = ref(false)
const saving = ref(false)
const kw = ref('')
const addVisible = ref(false)
const addForm = ref({ name: '', key: '' })

const deployVisible = ref(false)
const deployRow = ref<KeyRow | null>(null)
const deploy = reactive({ server: `${location.hostname}:4900`, ssl: true })
const qrData = ref('')

const deployText = computed(() => {
  const row = deployRow.value
  if (!row) return ''
  return [
    '# Tunlink客户端配置',
    `server.host=${deploy.server}`,
    `server.ssl.enable=${deploy.ssl ? 'true' : 'false'}`,
    `client.key=${row.clientKey}`
  ].join('\n')
})

async function openDeploy(row: KeyRow) {
  deployRow.value = row
  deployVisible.value = true
  try {
    qrData.value = await QRCode.toDataURL(deployText.value, { width: 180, margin: 1 })
  } catch {
    qrData.value = ''
  }
}

const filtered = computed(() => {
  const k = kw.value.trim().toLowerCase()
  if (!k) return rows.value
  return rows.value.filter(r =>
    (r.name || '').toLowerCase().includes(k) || r.clientKey.toLowerCase().includes(k))
})

function genKey(): string {
  const arr = new Uint8Array(16)
  crypto.getRandomValues(arr)
  return Array.from(arr).map(b => b.toString(16).padStart(2, '0')).join('')
}

async function load() {
  loading.value = true
  try {
    const resp = await api.configDetail()
    if (resp.code === 20000) {
      rows.value = (resp.data || []).map((c: ClientDef) => ({
        name: c.name || '',
        clientKey: c.clientKey || '',
        proxyMappings: (c.proxyMappings || []).map(m => ({
          inetPort: m.inetPort,
          lan: m.lan || '',
          name: m.name || '',
          type: m.type || 'tcp',
          portTo: m.portTo ?? null,
          allowIps: m.allowIps || null,
          enabled: m.enabled !== false,
          host: m.host || null
        })),
        status: c.status,
        _editingName: false
      }))
    }
  } finally {
    loading.value = false
  }
}

async function save(): Promise<boolean> {
  saving.value = true
  try {
    const payload = rows.value.map(r => ({
      name: r.name,
      clientKey: r.clientKey,
      proxyMappings: r.proxyMappings.map(m => ({
        inetPort: m.inetPort,
        lan: m.lan.trim(),
        name: m.name,
        type: m.type || 'tcp',
        portTo: m.portTo || null,
        allowIps: m.allowIps || null,
        enabled: m.enabled !== false,
        host: m.host || null
      }))
    }))
    const resp = await api.configUpdate(payload)
    if (resp.code === 20000) {
      ElMessage.success('已保存并生效')
      await load()
      return true
    }
    ElMessage.error(resp.message || '保存失败')
    return false
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || '保存失败')
    return false
  } finally {
    saving.value = false
  }
}

function openAdd() {
  addForm.value = { name: '', key: genKey() }
  addVisible.value = true
}

async function doAdd() {
  const key = addForm.value.key.trim()
  if (!key) {
    ElMessage.error('clientKey 不能为空')
    return
  }
  if (rows.value.some(r => r.clientKey === key)) {
    ElMessage.error('该 clientKey 已存在')
    return
  }
  rows.value.push({ name: addForm.value.name.trim(), clientKey: key, proxyMappings: [] })
  addVisible.value = false
  await save()
}

async function confirmRename(row: KeyRow) {
  row._editingName = false
  await save()
}

async function regen(row: KeyRow) {
  const { value } = await ElMessageBox.confirm(
    `重置后旧密钥立即失效，需更新客户端配置为 "${row.clientKey.slice(0, 6)}..." → 新密钥。继续？`,
    '重置密钥',
    { confirmButtonText: '重置', cancelButtonText: '取消' }
  ).then(() => ({ value: true })).catch(() => ({ value: false }))
  if (!value) return
  const old = row.clientKey
  row.clientKey = genKey()
  const ok = await save()
  if (ok) {
    copy(row.clientKey)
    await ElMessageBox.alert(`密钥已重置：${old.slice(0, 6)}... → ${row.clientKey}\n（已复制到剪贴板，请更新客户端 config.properties 的 client.key）`, '重置成功')
  }
}

/** 密钥在线轮换：新密钥直接下发到在线客户端并持久化，无需手动改配置 */
async function rotateOnline(row: KeyRow) {
  const { value } = await ElMessageBox.confirm(
    '新密钥将在线下发到正在运行的客户端，客户端自动持久化并重连，无需手动改配置文件。继续？',
    '在线轮换密钥',
    { confirmButtonText: '下发新密钥', cancelButtonText: '取消' }
  ).then(() => ({ value: true })).catch(() => ({ value: false }))
  if (!value) return
  const loading = ElMessage({ message: '正在下发新密钥，等待客户端确认...', type: 'info', duration: 0 })
  try {
    const resp = await api.rotateKey(row.clientKey)
    loading.close()
    if (resp.code === 20000 && resp.data?.clientKey) {
      const old = row.clientKey
      row.clientKey = resp.data.clientKey
      copy(row.clientKey)
      await ElMessageBox.alert(
        `密钥已在线轮换：${old.slice(0, 6)}... → ${row.clientKey}\n（已复制到剪贴板；客户端已持久化新密钥并自动重连）`,
        '轮换成功')
    } else {
      ElMessage.error(resp.message || '轮换失败')
    }
  } catch (e) {
    loading.close()
    ElMessage.error('轮换请求失败')
  }
}

async function del(index: number) {
  rows.value.splice(index, 1)
  await save()
}

async function copy(text: string) {
  const ok = await copyText(text)
  if (ok) {
    ElMessage.success('已复制：' + text.slice(0, 10) + '...')
  } else {
    ElMessage.warning('复制失败，请手动选择复制')
  }
}

onMounted(load)
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.key-text { background: #f0f3f8; padding: 2px 8px; border-radius: 4px; font-size: 12px; color: #2b5fad; }
.qr-wrap { display: flex; align-items: center; }
.qr-img { width: 160px; height: 160px; border: 1px solid #ebeef5; border-radius: 6px; }
.hint { margin-left: 10px; color: #a6adba; font-size: 12px; }
</style>
