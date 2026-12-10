<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>安全设置</h2>
      <el-button :icon="Refresh" circle @click="load" />
    </div>

    <el-alert v-if="webSsl !== null" :type="webSsl.type" show-icon :closable="false" style="margin-bottom: 16px"
      :title="webSsl.title" :description="webSsl.desc" />

    <el-row :gutter="16">
      <el-col :span="12">
        <el-card shadow="never" class="card">
          <template #header><span>修改密码</span></template>
          <el-form label-width="90px" style="max-width: 400px">
            <el-form-item label="原密码">
              <el-input v-model="pwd.old" type="password" show-password />
            </el-form-item>
            <el-form-item label="新密码">
              <el-input v-model="pwd.new1" type="password" show-password placeholder="至少 6 位" />
            </el-form-item>
            <el-form-item label="确认密码">
              <el-input v-model="pwd.new2" type="password" show-password />
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="changing" @click="changePassword">修改密码</el-button>
              <span class="hint">修改后立即生效，其他会话需重新登录</span>
            </el-form-item>
          </el-form>
        </el-card>

        <el-card shadow="never" class="card">
          <template #header>
            <span>登录会话（{{ sessions.length }}）</span>
          </template>
          <el-table :data="sessions" size="small">
            <el-table-column prop="ip" label="登录 IP" min-width="130" />
            <el-table-column label="登录时间" width="170">
              <template #default="{ row }">{{ new Date(row.loginTime).toLocaleString() }}</template>
            </el-table-column>
            <el-table-column label="最近活跃" width="170">
              <template #default="{ row }">{{ new Date(row.lastActive).toLocaleString() }}</template>
            </el-table-column>
            <el-table-column label="操作" width="100">
              <template #default="{ row }">
                <el-popconfirm title="确认强制下线该会话？" @confirm="kick(row)">
                  <template #reference>
                    <el-button link type="danger" size="small">下线</el-button>
                  </template>
                </el-popconfirm>
                <el-tag v-if="row.token === currentToken" size="small" type="success" effect="plain">当前</el-tag>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-col>

      <el-col :span="12">
        <el-card shadow="never" class="card">
          <template #header><span>IP 封禁（{{ blocks.length }}）</span></template>
          <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px"
            title="自动封禁：同 IP 10 分钟内登录/认证失败 5 次，封 30 分钟（重启失效）"
            description="手动黑名单永久生效（SQLite 持久化），同时作用于 Web 登录与客户端 AUTH 认证。" />
          <div class="block-add">
            <el-input v-model="blockIp" placeholder="IP 地址，如 1.2.3.4" style="width: 200px; margin-right: 10px" />
            <el-input v-model="blockNote" placeholder="备注（可选）" style="width: 160px; margin-right: 10px" />
            <el-button type="primary" :disabled="!blockIp.trim()" @click="addBlock">封禁</el-button>
          </div>
          <el-table :data="blocks" size="small" style="margin-top: 12px">
            <el-table-column prop="ip" label="IP" min-width="130" />
            <el-table-column prop="note" label="备注" min-width="180" />
            <el-table-column label="类型" width="100">
              <template #default="{ row }">
                <el-tag :type="row.auto ? 'warning' : 'danger'" size="small">{{ row.auto ? '自动' : '手动' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="90">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="removeBlock(row)">解封</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-if="blocks.length === 0" description="暂无封禁记录" />
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="card">
      <template #header>
        <div class="audit-head">
          <span>连接与操作审计（{{ audit.length }}）</span>
          <div class="audit-filters">
            <el-select v-model="auditAction" style="width: 150px" @change="loadAudit">
              <el-option label="全部类型" value="" />
              <el-option label="用户连接" value="conn." />
              <el-option label="认证/登录" value="auth." />
              <el-option label="管理操作" value="op." />
            </el-select>
            <el-select v-model="auditResult" style="width: 110px" @change="loadAudit">
              <el-option label="全部结果" value="" />
              <el-option label="仅拒绝" value="deny" />
              <el-option label="仅放行" value="accept" />
            </el-select>
          </div>
        </div>
      </template>
      <el-table :data="audit" size="small" v-loading="auditLoading">
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ new Date(row.time).toLocaleString() }}</template>
        </el-table-column>
        <el-table-column prop="action" label="类型" width="110" />
        <el-table-column label="结果" width="80">
          <template #default="{ row }">
            <el-tag :type="row.result === 'accept' ? 'success' : 'danger'" size="small">
              {{ row.result === 'accept' ? '放行' : '拒绝' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="actor" label="操作者" width="120" show-overflow-tooltip />
        <el-table-column prop="sourceIp" label="来源 IP" width="130" />
        <el-table-column prop="target" label="对象" width="150" show-overflow-tooltip />
        <el-table-column prop="detail" label="详情" min-width="220" show-overflow-tooltip />
      </el-table>
      <el-empty v-if="audit.length === 0" description="暂无审计记录（连接访问、客户端认证与管理操作会自动记录）" />
    </el-card>
  </Layout>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, getToken, type AuditItem, type IpBlockItem, type SessionInfo } from '../api'

const pwd = reactive({ old: '', new1: '', new2: '' })
const changing = ref(false)
const sessions = ref<SessionInfo[]>([])
const webSsl = ref<{ type: 'success' | 'warning' | 'info'; title: string; desc: string } | null>(null)
const blocks = ref<IpBlockItem[]>([])
const blockIp = ref('')
const blockNote = ref('')
const audit = ref<AuditItem[]>([])
const auditAction = ref('')
const auditResult = ref('')
const auditLoading = ref(false)
const currentToken = getToken()
let timer: number | undefined

async function changePassword() {
  if (!pwd.old || !pwd.new1) {
    ElMessage.warning('请填写原密码与新密码')
    return
  }
  if (pwd.new1 !== pwd.new2) {
    ElMessage.warning('两次输入的新密码不一致')
    return
  }
  changing.value = true
  try {
    const resp = await api.passwordChange(pwd.old, pwd.new1)
    if (resp.code === 20000) {
      ElMessage.success(resp.message || '修改成功')
      pwd.old = pwd.new1 = pwd.new2 = ''
    } else {
      ElMessage.error(resp.message || '修改失败')
    }
  } finally {
    changing.value = false
  }
}

async function kick(row: SessionInfo) {
  const resp = await api.sessionsKick(row.token)
  if (resp.code === 20000) {
    ElMessage.success('已下线')
    load()
  } else {
    ElMessage.error(resp.message || '操作失败')
  }
}

async function addBlock() {
  const resp = await api.ipblockAdd(blockIp.value.trim(), blockNote.value.trim())
  if (resp.code === 20000) {
    ElMessage.success('已封禁')
    blockIp.value = blockNote.value = ''
    load()
  } else {
    ElMessage.error(resp.message || '操作失败')
  }
}

async function removeBlock(row: IpBlockItem) {
  const resp = await api.ipblockRemove(row.ip)
  if (resp.code === 20000) {
    ElMessage.success('已解封')
    load()
  } else {
    ElMessage.error(resp.message || '操作失败')
  }
}

async function loadAudit() {
  auditLoading.value = true
  try {
    const resp = await api.auditList(100, auditAction.value, auditResult.value)
    if (resp.code === 20000) audit.value = resp.data || []
  } finally {
    auditLoading.value = false
  }
}

async function load() {
  const [s, b] = await Promise.all([api.sessionsList(), api.ipblockList()])
  if (s.code === 20000) sessions.value = s.data || []
  if (b.code === 20000) blocks.value = b.data || []
  loadAudit()
  try {
    const resp = await api.entryStatus()
    if (resp.code === 20000) {
      const d = resp.data
      if (d?.webSslEnabled) {
        webSsl.value = d.webSslDomain
          ? { type: 'success', title: '管理台已启用 HTTPS（证书域名：' + d.webSslDomain + '）', desc: '登录密码经 TLS 加密传输。' }
          : { type: 'warning', title: '管理台已启用 HTTPS，但使用演示证书 tunlink.jks', desc: '浏览器会提示证书不受信任；建议在 config.properties 配置 web.ssl.domain 并上传对应域名证书。' }
      } else {
        webSsl.value = { type: 'info', title: '管理台当前为 HTTP，登录密码明文传输', desc: '公网部署建议在服务端 config.properties 中设置 web.ssl.enable=true 开启管理台 HTTPS。' }
      }
    }
  } catch { /* 忽略，不影响页面其他功能 */ }
}

onMounted(() => {
  load()
  timer = window.setInterval(load, 10000)
})
onUnmounted(() => timer && clearInterval(timer))
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.card { margin-bottom: 16px; }
.hint { margin-left: 12px; color: #a6adba; font-size: 12px; }
.block-add { display: flex; align-items: center; }
.audit-head { display: flex; justify-content: space-between; align-items: center; }
.audit-filters { display: flex; gap: 8px; }
</style>
