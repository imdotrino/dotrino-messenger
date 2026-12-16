<script setup>
import { computed } from 'vue'
import { useContactsStore } from '../stores/contactsStore'
import { useThreadsStore } from '../stores/threadsStore'
import { t, locale } from '../i18n'
import { arrivingText } from '../arriving.js'


const contacts = useContactsStore()
const threads = useThreadsStore()
const emit = defineEmits(['select', 'rate'])

const items = computed(() => {
  contacts.ratingTick // dependency
  return contacts.contacts
    .map(c => {
      const thread = threads.threads[c.publickey] || []
      const last = thread.length ? thread[thread.length - 1] : null
      const r = contacts.ratingFor(c.publickey)
      return {
        ...c,
        online: contacts.isOnline(c.publickey),
        lastText: last?.text || null,
        // Cuándo se movió AQUÍ (lo recibido, o lo que llega ahora), no cuándo se escribió.
        lastTs: threads.lastActivity(c.publickey) || c.lastSeen,
        unread: thread.filter(e => e.dir === 'in' && !e._read).length,
        coming: threads.incoming[c.publickey] || null,
        rating: r,
        blocked: contacts.isBlocked(c.publickey),
        // Dotrino, el contacto fijo: su propio testid para que las pruebas lo distingan.
        pinned: contacts.isPinned(c.publickey)
      }
    })
    .sort((a, b) => (b.lastTs || 0) - (a.lastTs || 0))
})

// Mis otros aparatos con conversación (el acta dice cuáles): van aparte, sin calificación.
/** Un hilo de un aparato mío como lo pinta la lista. @param {import('../types').Peer} d */
const asRow = (d) => {
  const thread = threads.threads[d.publickey] || []
  const last = thread.length ? thread[thread.length - 1] : null
  return {
    ...d,
    lastText: last ? (last.text || last.file?.name || '') : null,
    lastTs: threads.lastActivity(d.publickey),
    coming: threads.incoming[d.publickey] || null,
    unread: thread.filter(e => e.dir === 'in' && !e._read).length
  }
}
/** @type {(a: { lastTs: number }, b: { lastTs: number }) => number} */
const newestFirst = (a, b) => b.lastTs - a.lastTs
const devices = computed(() => threads.ownThreads.map(asRow).sort(newestFirst))
// Las personas que escriben por un aparato mío (el agente de WhatsApp): un chat cada una, arriba.
const chats = computed(() => threads.chatThreads.map(asRow).sort(newestFirst))
const sections = computed(() => [
  { id: 'chats', title: t.value.list.chats, testid: 'chat-item', icon: '👤', empty: t.value.list.noMessages, rows: chats.value },
  { id: 'devices', title: t.value.list.ownDevices, testid: 'own-device-item', icon: '💻', empty: t.value.list.ownDevice, rows: devices.value }
].filter(s => s.rows.length))

/** Lo que está llegando, en la lista: «Recibiendo… N %» o «Abriendo un mensaje…». @param {{ got: number, of: number, processing?: boolean }} x */
const comingText = (x) => arrivingText(t.value, x, 'short')

/** @param {number|null} val */
const stars = (val) => {
  if (val == null) return ''
  const full = Math.round(val)
  return '★'.repeat(full) + '☆'.repeat(5 - full)
}

// El día ("lun"/"Mon") y el mes ("ene"/"Jan") son texto VISIBLE: van en el idioma
// de la app, no en el del navegador (antes `[]` = locale del navegador).
/** @param {number|null|undefined} ts */
const fmtTime = (ts) => {
  if (!ts) return ''
  const d = new Date(ts)
  const now = new Date()
  if (d.toDateString() === now.toDateString()) {
    return d.toLocaleTimeString(locale.value, { hour: '2-digit', minute: '2-digit' })
  }
  const diffDays = Math.floor((now.getTime() - d.getTime()) / 86400000)
  if (diffDays < 7) return d.toLocaleDateString(locale.value, { weekday: 'short' })
  return d.toLocaleDateString(locale.value, { day: '2-digit', month: 'short' })
}
</script>

<template>
  <div class="list">
    <template v-for="s in sections" :key="s.id">
      <div class="section" :data-testid="s.id === 'devices' ? 'own-devices-title' : 'chats-title'">{{ s.title }}</div>
      <div
        v-for="d in s.rows"
        :key="d.publickey"
        class="item"
        :data-testid="s.testid"
        :class="{ active: threads.activePubkey === d.publickey }"
        @click="emit('select', d.publickey)"
      >
        <div class="avatar-wrap device" aria-hidden="true">{{ s.icon }}</div>
        <div class="body">
          <div class="row1">
            <span class="name">{{ d.nickname }}</span>
            <span class="time">{{ fmtTime(d.lastTs) }}</span>
          </div>
          <div class="row2">
            <span v-if="d.coming" class="snippet coming" data-testid="contact-arriving"><span v-if="!d.coming.failed || d.coming.retrying" class="spin" aria-hidden="true"></span>{{ comingText(d.coming) }}</span>
            <span v-else class="snippet">{{ d.lastText || s.empty }}</span>
            <span v-if="d.unread > 0" class="unread">{{ d.unread }}</span>
          </div>
        </div>
      </div>
    </template>
    <div v-if="items.length && sections.length" class="section">{{ t.list.contacts }}</div>
    <div v-if="items.length === 0 && !sections.length" class="empty">
      {{ t.list.emptyBefore }}<br>{{ t.list.emptyPress }} <strong>+</strong> {{ t.list.emptyAfter }}
    </div>
    <div
      v-for="c in items"
      :key="c.publickey"
      class="item"
      :data-testid="c.pinned ? 'contact-dotrino' : 'contact-item'"
      :class="{ active: threads.activePubkey === c.publickey }"
      @click="emit('select', c.publickey)"
    >
      <div class="avatar-wrap" @click.stop="emit('rate', c.publickey)" :title="t.list.rate">
        <img class="avatar" :src="contacts.avatarFor(c.publickey, { size: 84 })" alt="" />
        <span v-if="c.online" class="online-dot"></span>
      </div>
      <div class="body">
        <div class="row1">
          <span class="name">{{ c.nickname }}</span>
          <span v-if="c.blocked" class="blocked" data-testid="contact-blocked">{{ t.list.blocked }}</span>
          <span class="time">{{ fmtTime(c.lastTs) }}</span>
        </div>
        <div class="row2">
          <span v-if="c.coming" class="snippet coming" data-testid="contact-arriving"><span v-if="!c.coming.failed || c.coming.retrying" class="spin" aria-hidden="true"></span>{{ comingText(c.coming) }}</span>
          <span class="snippet" v-else-if="c.lastText">{{ c.lastText }}</span>
          <span class="snippet muted" v-else>{{ t.list.noMessages }}</span>
          <span v-if="c.unread > 0" class="unread">{{ c.unread }}</span>
        </div>
        <div v-if="c.rating.value != null" class="row3">
          <span
            :class="['stars', c.rating.source]"
            @click.stop="emit('rate', c.publickey)"
            :title="c.rating.source === 'mine' ? t.list.ratingMine : t.list.ratingDerived"
          >{{ stars(c.rating.value) }}</span>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.list { flex: 1; overflow-y: auto; }
.section {
  padding: 10px 16px 6px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: .04em;
  text-transform: uppercase;
  color: var(--muted);
}
.avatar-wrap.device {
  width: 42px; height: 42px; border-radius: 50%; flex-shrink: 0;
  display: flex; align-items: center; justify-content: center;
  font-size: 22px; background: var(--bg-3);
}
.empty {
  padding: 32px 24px;
  text-align: center;
  color: var(--muted);
  font-size: 14px;
  line-height: 1.5;
}
.empty strong { color: var(--accent); }

.item {
  display: flex;
  gap: 12px;
  padding: 14px 16px;
  cursor: pointer;
  border-bottom: 1px solid var(--border);
  border-left: 3px solid transparent;
  transition: background 150ms ease-out, border-left-color 150ms ease-out;
}
.item:hover { background: var(--bg-3); }
.item.active {
  background: var(--bg-3);
  border-left-color: var(--accent);
}

.avatar-wrap {
  position: relative;
  flex-shrink: 0;
  cursor: pointer;
}
.avatar-wrap:hover .avatar { filter: brightness(1.1); }
.avatar {
  width: 42px; height: 42px;
  border-radius: 50%;
  display: block;
  background: var(--bg-4);
}
.online-dot {
  position: absolute;
  right: -1px; bottom: -1px;
  width: 12px; height: 12px;
  border-radius: 50%;
  background: var(--online);
  border: 2px solid var(--bg-2);
}

.body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
.row1 {
  display: flex; align-items: center; gap: 8px;
}
.name {
  font-weight: 600;
  flex: 1;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  color: var(--text);
}
.blocked {
  font-size: 11px; font-weight: 600; flex-shrink: 0;
  color: var(--danger, #c0392b); border: 1px solid currentColor; border-radius: 999px; padding: 1px 7px;
}
.time {
  font-size: 11px;
  color: var(--muted);
  flex-shrink: 0;
}

.row2 { display: flex; align-items: center; gap: 8px; }
.snippet {
  flex: 1;
  font-size: 13px;
  color: var(--muted);
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
}
.snippet.muted { font-style: italic; }
.snippet.coming { color: var(--dt-primary, var(--accent)); font-weight: 600; display: flex; align-items: center; gap: 6px; }
.spin { width: 12px; height: 12px; flex: none; border-radius: 50%; border: 2px solid currentColor; border-right-color: transparent; animation: spin 0.8s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
.unread {
  flex-shrink: 0;
  background: var(--accent);
  color: var(--on-accent);
  font-size: 11px;
  font-weight: 600;
  min-width: 18px;
  height: 18px;
  padding: 0 6px;
  border-radius: 9px;
  display: inline-flex; align-items: center; justify-content: center;
}

.row3 { margin-top: 2px; }
.stars { font-size: 13px; cursor: pointer; letter-spacing: 1px; }
.stars.mine    { color: var(--gold); }
.stars.derived { color: var(--derived); }
</style>
