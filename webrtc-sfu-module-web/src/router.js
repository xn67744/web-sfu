import { createRouter, createWebHistory } from 'vue-router'
import Lobby from './views/Lobby.vue'
import Room from './views/Room.vue'
import { session } from './composables/useSession'

export const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: '/', name: 'lobby', component: Lobby },
    { path: '/room', name: 'room', component: Room }
  ]
})

router.beforeEach((to) => {
  if (to.name === 'room' && !session.joined && !session.joining) {
    return { name: 'lobby', query: to.query }
  }
  return true
})
