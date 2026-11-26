import { createApp } from 'vue'
import App from './App.vue'
import './style.css'
import { makeRouter } from './router'

const router = makeRouter()
const app = createApp(App).use(router)
void router.isReady().then(() => app.mount('#app'))
