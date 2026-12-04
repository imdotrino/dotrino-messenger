<script setup>
// Wrapper delgado sobre el Web Component compartido <dotrino-profile>
// (@dotrino/profile). La UI/UX del perfil + reputación vive en
// el paquete del ecosistema; aquí solo cableamos los datos del messenger
// (vault + registro) vía el provider y refrescamos los stores tras calificar.
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import '@dotrino/profile'
import { createVaultProfileProvider } from '@dotrino/profile'
import { getIdentity } from '../services/identity'
import { getReputation } from '../services/reputation'
import { useContactsStore } from '../stores/contactsStore'
import { useThreadsStore } from '../stores/threadsStore'
import { lang } from '../i18n'

// Perfil de OTRO peer (calificar). Mi propio perfil ya no pasa por aquí: lo abre
// <dotrino-topbar> con su <dotrino-profile mode="self"> (§6.1).
const props = defineProps({
  pubkey: { type: String, required: true }
})
const emit  = defineEmits(['close'])

const contacts = useContactsStore()
const threads = useThreadsStore()

/** @type {import('vue').Ref<import('@dotrino/profile').DotrinoProfile|null>} */
const el = ref(null)
const contact = computed(() => contacts.findByPubkey(props.pubkey))
const peer = computed(() => contacts.peerFor(props.pubkey))
const name = computed(() => contact.value?.nickname || '')
const since = computed(() => peer.value?.firstSeen || null)
const online = computed(() => contacts.isOnline(props.pubkey))
// Solo Dotrino lleva foto (su logo); los demás, sin atributo, salen con su identicon.
const avatar = computed(() => (contacts.isPinned(props.pubkey) ? contacts.avatarFor(props.pubkey) : undefined))

const onClose = () => emit('close')
const onRate = () => { contacts.refresh(); contacts.refreshPeers() }
const onRefresh = () => threads.askRatingsAbout(props.pubkey)
// Bloquear se aplica ya en la bóveda: hay que releer el libro para que el filtro lo vea.
const onBlock = () => { contacts.refreshPeers() }

onMounted(async () => {
  contacts.refreshPeers()
  threads.askRatingsAbout(props.pubkey)
  const node = el.value
  if (!node) return
  node.addEventListener('cc-profile-close', onClose)
  node.addEventListener('cc-profile-rate', onRate)
  node.addEventListener('cc-profile-refresh', onRefresh)
  node.addEventListener('cc-profile-block', onBlock)
  try {
    const [identity, reputation] = await Promise.all([getIdentity(), getReputation()])
    // Sin las dos no hay provider: el componente muestra "registro no disponible".
    if (!identity || !reputation) return
    node.provider = createVaultProfileProvider({ identity, reputation })
  } catch (_) { /* sin provider el componente muestra "registro no disponible" */ }
})

onBeforeUnmount(() => {
  const node = el.value
  if (!node) return
  node.removeEventListener('cc-profile-close', onClose)
  node.removeEventListener('cc-profile-rate', onRate)
  node.removeEventListener('cc-profile-refresh', onRefresh)
  node.removeEventListener('cc-profile-block', onBlock)
})
</script>

<template>
  <!-- `:lang.attr` (no `:lang`): `lang` es propiedad nativa de HTMLElement, así que
       Vue la asignaría como propiedad y el atributo nunca llegaría al componente
       (mismo motivo que en el topbar). Sin esto la tarjeta de perfil salía en el
       idioma del navegador, no en el de la app. -->
  <dotrino-profile
    ref="el"
    modal
    mode="edit"
    :lang.attr="lang"
    :pubkey="pubkey"
    :name="name"
    :since="since || undefined"
    :online="online || undefined"
    :avatar="avatar"
  />
</template>
