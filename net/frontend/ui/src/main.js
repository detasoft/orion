import { createApp } from 'vue'
import App from './App.vue'
import './styles.css'
import { DEFAULT_THEME } from './themes/index.js'
import { consumeDevLogin } from './lib/dev-login.js'

document.documentElement.dataset.theme = DEFAULT_THEME
consumeDevLogin()
createApp(App).mount('#app')
