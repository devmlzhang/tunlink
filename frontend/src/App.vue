<!-- SPDX-License-Identifier: Apache-2.0 -->
<template>
  <router-view />
</template>

<style>
* { margin: 0; padding: 0; box-sizing: border-box; }
html, body, #app { height: 100%; }
body {
  font-family: 'Helvetica Neue', Helvetica, 'PingFang SC', 'Microsoft YaHei', Arial, sans-serif;
  background: var(--wq-bg-page);
  color: var(--wq-text-1);
  transition: background-color 0.25s ease, color 0.25s ease;
}
</style>
