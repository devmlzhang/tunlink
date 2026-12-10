<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <div class="nf">
    <h1>404</h1>
    <p>页面不存在或已被移除</p>
    <el-button type="primary" @click="$router.push('/')">返回首页</el-button>
  </div>
</template>

<style scoped>
.nf {
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 14px;
}
.nf h1 { font-size: 80px; color: #409eff; font-weight: 800; }
.nf p { color: #8892a4; }
</style>
