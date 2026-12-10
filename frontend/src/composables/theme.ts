// SPDX-License-Identifier: Apache-2.0
import { ref } from 'vue'

const THEME_KEY = 'wq-theme'
const dark = ref<boolean>(localStorage.getItem(THEME_KEY) === 'dark')

function apply() {
  document.documentElement.classList.toggle('dark', dark.value)
}

export function useTheme() {
  if (dark.value) apply()
  return {
    dark,
    toggle() {
      dark.value = !dark.value
      localStorage.setItem(THEME_KEY, dark.value ? 'dark' : 'light')
      apply()
    }
  }
}
