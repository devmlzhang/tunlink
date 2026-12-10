<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <Layout>
    <div class="page-head">
      <h2>HTTPS 证书</h2>
      <div>
        <el-button type="primary" :icon="Plus" @click="openUpload">上传证书</el-button>
        <el-button :icon="Refresh" circle @click="load" />
      </div>
    </div>

    <el-alert type="info" show-icon :closable="false" style="margin-bottom: 16px"
      title="证书用于 HTTPS 域名映射（SNI 按域名匹配，支持 *.example.com 通配符）"
      description="服务端需开启 vhost.https.port（默认 443，0 为关闭）；域名映射的流量仍按 HTTP Host 头转发到对应客户端。" />

    <el-card shadow="never" class="entry-card">
      <template #header>
        <div class="card-head">
          <span>统一入口状态</span>
          <el-tag v-if="entry" :type="entryTag.type" effect="dark" size="small">{{ entryTag.text }}</el-tag>
        </div>
      </template>
      <div v-if="entry" class="entry-body">
        <div class="entry-stats">
          <div class="entry-stat">
            <div class="entry-num">{{ entry.httpsPort > 0 ? entry.httpsPort : '未开启' }}</div>
            <div class="entry-label">HTTPS 入口端口</div>
          </div>
          <div class="entry-stat">
            <div class="entry-num">{{ entry.domains.length }}</div>
            <div class="entry-label">启用域名映射</div>
          </div>
          <div class="entry-stat">
            <div class="entry-num">{{ entry.certLoaded }}/{{ entry.certEnabled }}</div>
            <div class="entry-label">证书加载</div>
          </div>
          <div class="entry-stat">
            <div class="entry-num">{{ entry.httpPort > 0 ? entry.httpPort : '未开启' }}</div>
            <div class="entry-label">HTTP 入口端口</div>
          </div>
        </div>
        <div v-if="entry.domains.length" class="entry-domains">
          <span class="muted-label">已承载域名：</span>
          <el-tag v-for="d in entry.domains" :key="d" size="small" effect="plain" style="margin: 2px 6px 2px 0">{{ d }}</el-tag>
        </div>
        <el-alert v-if="entry.httpsPort <= 0" type="warning" show-icon :closable="false" class="entry-tip"
          title="443 统一入口未开启，域名映射仅支持 HTTP 访问"
          description="开启方法：conf/config.properties 中设置 vhost.https.port=443 后重启服务端，并在云安全组放行 443；非 root 部署请改为 8443 等高位端口。" />
        <el-alert v-else-if="!entry.httpsBound" type="error" show-icon :closable="false" class="entry-tip"
          :title="'端口 ' + entry.httpsPort + ' 绑定失败，可能被 nginx 等其他程序占用'"
          description="请释放该端口，或让占用程序做前置分流把流量转发到本服务；绑定失败期间 HTTPS 域名映射不可用。" />
        <el-alert v-else-if="entry.certEnabled === 0" type="warning" show-icon :closable="false" class="entry-tip"
          title="入口已开启但还没有证书，所有 HTTPS 握手都会失败"
          description="点击右上角「上传证书」上传 PEM/JKS/P12 证书后即可按域名分流。" />
        <el-alert v-else-if="entry.certLoaded < entry.certEnabled" type="warning" show-icon :closable="false" class="entry-tip"
          :title="'部分证书加载失败（成功 ' + entry.certLoaded + '/' + entry.certEnabled + '）'"
          description="加载失败的证书对应域名握手会失败，可删除后重新上传。" />
      </div>
    </el-card>

    <el-card shadow="never" class="entry-card">
      <template #header>
        <div class="card-head">
          <span>ACME 自动证书</span>
          <el-tag v-if="acme" :type="acmeTag.type" effect="dark" size="small">{{ acmeTag.text }}</el-tag>
        </div>
      </template>
      <div v-if="acme" class="acme-body">
        <div v-if="acme.message" style="margin-bottom: 12px">
          <el-text :type="acme.state === 'ERROR' ? 'danger' : acme.state === 'OK' ? 'success' : 'primary'"
            size="small">{{ acme.message }}</el-text>
        </div>
        <el-form label-width="120px" style="max-width: 620px">
          <el-form-item label="账号邮箱">
            <el-input v-model="acmeForm.email" placeholder="Let's Encrypt 账号邮箱，用于到期提醒" />
          </el-form-item>
          <el-form-item label="域名列表">
            <el-input v-model="acmeForm.domains" type="textarea" :rows="2"
              placeholder="逗号分隔，如 it.example.com, *.tunlink.cn；需已解析到本服务器" />
          </el-form-item>
          <el-form-item label="测试环境">
            <el-switch v-model="acmeForm.staging" active-text="使用 Let's Encrypt 测试环境（staging，不占正式签发额度）" />
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="acmeSaving" @click="saveAcme">保存配置</el-button>
            <el-button type="success" :loading="acme.issuing" :disabled="!acme.enabled" @click="issueAcme">
              {{ acme.issuing ? '申请中...' : '立即申请' }}
            </el-button>
            <el-tag v-if="acme.expiresAt > 0" size="small" effect="plain" style="margin-left: 12px">
              当前证书有效期至 {{ new Date(acme.expiresAt).toLocaleDateString() }}，30 天内自动续期
            </el-tag>
          </el-form-item>
        </el-form>
        <el-alert type="info" show-icon :closable="false"
          title="http-01 挑战要求公网 80 端口可达（默认 acme.http.port=80，可在 config.properties 修改并在前置代理转发 /.well-known/acme-challenge/）"
          description="申请成功后证书自动加入下方证书列表并参与 SNI 分流，之后由服务端每 6 小时检查、到期前 30 天自动续签。" />
      </div>
    </el-card>

    <el-card shadow="never">
      <el-table :data="certs" v-loading="loading" stripe>
        <el-table-column prop="domain" label="主域名" min-width="160" />
        <el-table-column label="覆盖域名" min-width="240">
          <template #default="{ row }">
            <el-tag v-for="d in row.domains.split(',')" :key="d" size="small" effect="plain" style="margin: 2px 6px 2px 0">
              {{ d }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="type" label="格式" width="90" />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '启用' : '停用' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="上传时间" width="170">
          <template #default="{ row }">{{ new Date(row.time).toLocaleString() }}</template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link size="small" @click="toggle(row)">{{ row.enabled ? '停用' : '启用' }}</el-button>
            <el-popconfirm title="确认删除该证书？" @confirm="remove(row)">
              <template #reference>
                <el-button link type="danger" size="small">删除</el-button>
              </template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="certs.length === 0 && !loading" description="暂无证书" />
    </el-card>

    <el-dialog v-model="uploadVisible" title="上传证书" width="560px">
      <el-form label-width="90px">
        <el-form-item label="格式">
          <el-radio-group v-model="form.type">
            <el-radio-button value="pem">PEM</el-radio-button>
            <el-radio-button value="p12">P12/PFX</el-radio-button>
            <el-radio-button value="jks">JKS</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <template v-if="form.type === 'pem'">
          <el-form-item label="证书链">
            <el-input v-model="form.certContent" type="textarea" :rows="4"
              placeholder="粘贴 PEM 证书链（fullchain，含 BEGIN CERTIFICATE 多段）" />
          </el-form-item>
          <el-form-item label="私钥">
            <el-input v-model="form.keyContent" type="textarea" :rows="4"
              placeholder="粘贴私钥（PKCS8 格式，BEGIN PRIVATE KEY；Let's Encrypt 默认即是）" />
          </el-form-item>
        </template>

        <template v-else>
          <el-form-item label="证书库">
            <el-input v-model="form.storeContent" type="textarea" :rows="4"
              placeholder="证书库文件内容的 Base64 编码" />
          </el-form-item>
          <el-form-item label="密码">
            <el-input v-model="form.password" type="password" show-password placeholder="证书库密码" />
          </el-form-item>
          <el-form-item label="别名">
            <el-input v-model="form.alias" placeholder="可空，默认取库中第一个私钥条目" />
          </el-form-item>
        </template>

        <el-form-item label="绑定域名">
          <el-input v-model="form.domain" placeholder="可空，自动从证书 CN/SAN 识别；支持 *.example.com" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="uploadVisible = false">取消</el-button>
        <el-button type="primary" :loading="uploading" @click="upload">上传</el-button>
      </template>
    </el-dialog>
  </Layout>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import Layout from './Layout.vue'
import { api, type AcmeStatus, type CertItem, type CertUploadPayload, type EntryStatus } from '../api'

const certs = ref<CertItem[]>([])
const loading = ref(false)
const uploadVisible = ref(false)
const uploading = ref(false)
const entry = ref<EntryStatus | null>(null)
const acme = ref<AcmeStatus | null>(null)
const acmeSaving = ref(false)
const acmeForm = reactive({ email: '', domains: '', staging: false })
let acmeTimer: number | undefined

const acmeTag = computed(() => {
  const a = acme.value
  if (!a) return { type: 'info' as const, text: '-' }
  if (a.issuing || a.state === 'RUNNING') return { type: 'warning' as const, text: '申请中' }
  if (a.state === 'ERROR') return { type: 'danger' as const, text: '失败' }
  if (a.state === 'OK') return { type: 'success' as const, text: '运行中' }
  return { type: 'info' as const, text: '未启用' }
})

const entryTag = computed(() => {
  const e = entry.value
  if (!e) return { type: 'info' as const, text: '-' }
  if (e.httpsPort <= 0) return { type: 'info' as const, text: '未开启' }
  if (!e.httpsBound) return { type: 'danger' as const, text: '绑定失败' }
  if (e.certEnabled === 0) return { type: 'warning' as const, text: '缺证书' }
  if (e.certLoaded < e.certEnabled) return { type: 'warning' as const, text: '部分证书异常' }
  return { type: 'success' as const, text: '运行中' }
})

const form = reactive<CertUploadPayload>({
  type: 'pem',
  domain: '',
  certContent: '',
  keyContent: '',
  storeContent: '',
  password: '',
  alias: ''
})

async function load() {
  loading.value = true
  try {
    const resp = await api.certsList()
    if (resp.code === 20000) {
      certs.value = resp.data || []
    }
  } finally {
    loading.value = false
  }
  try {
    const resp = await api.entryStatus()
    if (resp.code === 20000) {
      entry.value = resp.data
    }
  } catch { /* 状态接口失败不影响证书列表 */ }
  try {
    const resp = await api.acmeStatus()
    if (resp.code === 20000) {
      acme.value = resp.data
      acmeForm.email = resp.data.email
      acmeForm.domains = resp.data.domains
      acmeForm.staging = resp.data.staging
    }
  } catch { /* ACME 状态失败不影响主列表 */ }
  // 签发进行中时自动轮询状态
  clearInterval(acmeTimer)
  if (acme.value?.issuing) {
    acmeTimer = window.setInterval(async () => {
      try {
        const resp = await api.acmeStatus()
        if (resp.code === 20000) {
          acme.value = resp.data
          if (!resp.data.issuing) {
            clearInterval(acmeTimer)
            load()
          }
        }
      } catch { /* 轮询失败忽略 */ }
    }, 3000)
  }
}

function openUpload() {
  Object.assign(form, {
    type: 'pem', domain: '', certContent: '', keyContent: '',
    storeContent: '', password: '', alias: ''
  })
  uploadVisible.value = true
}

async function upload() {
  uploading.value = true
  try {
    const resp = await api.certUpload({ ...form })
    if (resp.code === 20000) {
      ElMessage.success('证书上传成功')
      uploadVisible.value = false
      load()
    } else {
      ElMessage.error(resp.message || '上传失败')
    }
  } finally {
    uploading.value = false
  }
}

async function toggle(row: CertItem) {
  const resp = await api.certToggle(row.id, !row.enabled)
  if (resp.code === 20000) {
    load()
  } else {
    ElMessage.error(resp.message || '操作失败')
  }
}

async function remove(row: CertItem) {
  const resp = await api.certDelete(row.id)
  if (resp.code === 20000) {
    ElMessage.success('已删除')
    load()
  } else {
    ElMessage.error(resp.message || '删除失败')
  }
}

async function saveAcme() {
  acmeSaving.value = true
  try {
    const resp = await api.acmeSave({ ...acmeForm })
    if (resp.code === 20000) {
      ElMessage.success('ACME 配置已保存')
      load()
    } else {
      ElMessage.error(resp.message || '保存失败')
    }
  } finally {
    acmeSaving.value = false
  }
}

async function issueAcme() {
  const resp = await api.acmeIssue()
  if (resp.code === 20000) {
    ElMessage.success(resp.message || '已开始申请')
    load()
  } else {
    ElMessage.error(resp.message || '触发失败')
  }
}

onBeforeUnmount(() => clearInterval(acmeTimer))

onMounted(load)
</script>

<style scoped>
.page-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.page-head h2 { color: #243249; }
.entry-card { margin-bottom: 16px; }
.card-head { display: flex; justify-content: space-between; align-items: center; }
.entry-stats { display: flex; gap: 32px; flex-wrap: wrap; }
.entry-stat { min-width: 90px; }
.entry-num { font-size: 22px; font-weight: 700; color: #243249; }
.entry-label { font-size: 12px; color: #8a94a6; margin-top: 2px; }
.entry-domains { margin-top: 12px; }
.muted-label { font-size: 12px; color: #8a94a6; }
.entry-tip { margin-top: 12px; }
.acme-body { padding: 4px 0; }
</style>
