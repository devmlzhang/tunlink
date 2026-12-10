// SPDX-License-Identifier: Apache-2.0
import { createRouter, createWebHashHistory } from 'vue-router'
import { getToken } from '../api'

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/login', name: 'login', component: () => import('../views/Login.vue') },
    { path: '/', name: 'dashboard', component: () => import('../views/Dashboard.vue') },
    { path: '/config', name: 'config', component: () => import('../views/ClientConfig.vue') },
    { path: '/keys', name: 'keys', component: () => import('../views/KeyManager.vue') },
    { path: '/connections', name: 'connections', component: () => import('../views/Connections.vue') },
    { path: '/accesslog', name: 'accesslog', component: () => import('../views/AccessLog.vue') },
    { path: '/certs', name: 'certs', component: () => import('../views/Certs.vue') },
    { path: '/stats', name: 'stats', component: () => import('../views/Statistics.vue') },
    { path: '/events', name: 'events', component: () => import('../views/Events.vue') },
    { path: '/security', name: 'security', component: () => import('../views/Security.vue') },
    { path: '/diagnose', name: 'diagnose', component: () => import('../views/Diagnostics.vue') },
    { path: '/topology', name: 'topology', component: () => import('../views/Topology.vue') },
    { path: '/logs', name: 'logs', component: () => import('../views/Logs.vue') },
    { path: '/system', name: 'system', component: () => import('../views/System.vue') },
    { path: '/:pathMatch(.*)*', name: 'notfound', component: () => import('../views/NotFound.vue') }
  ]
})

router.beforeEach((to) => {
  if (to.name !== 'login' && !getToken()) {
    return { name: 'login' }
  }
  if (to.name === 'login' && getToken()) {
    return { name: 'dashboard' }
  }
  return true
})

export default router
