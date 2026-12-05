<script setup>
/**
 * Una imagen a pantalla completa: zoom (rueda, pellizco o doble toque), arrastrar cuando está
 * ampliada, y las acciones del archivo (compartir, descargar, cerrar). Se cierra con ✕ o Escape:
 * tocar el fondo no cierra, porque al arrastrar una imagen ampliada se toca sin querer.
 */
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { t } from '../i18n'
import { canShareFiles, shareFile, downloadFile } from '../utils/file'
import { asError } from '../utils/errors'

const props = defineProps({
  src: { type: String, required: true },
  name: { type: String, required: true },
  mime: { type: String, required: true }
})
const emit = defineEmits(['close'])

const MAX = 6
const scale = ref(1)
const x = ref(0)
const y = ref(0)
const sharable = canShareFiles()
const style = computed(() => ({ transform: `translate(${x.value}px, ${y.value}px) scale(${scale.value})` }))

/** @param {number} s @param {number} [cx] @param {number} [cy] el punto que se queda quieto, relativo al centro */
const zoomTo = (s, cx = 0, cy = 0) => {
  const next = Math.min(MAX, Math.max(1, s))
  const k = next / scale.value
  x.value = next === 1 ? 0 : cx - (cx - x.value) * k
  y.value = next === 1 ? 0 : cy - (cy - y.value) * k
  scale.value = next
}
/** @param {MouseEvent} e */
const fromCenter = (e) => {
  const r = /** @type {HTMLElement} */ (e.currentTarget).getBoundingClientRect()
  return [e.clientX - r.left - r.width / 2, e.clientY - r.top - r.height / 2]
}
/** @param {WheelEvent} e */
const onWheel = (e) => { e.preventDefault(); zoomTo(scale.value * (e.deltaY < 0 ? 1.2 : 1 / 1.2), ...fromCenter(e)) }
/** @param {MouseEvent} e */
const onDouble = (e) => zoomTo(scale.value > 1 ? 1 : 2.5, ...fromCenter(e))

/** Dedos (o el ratón) sobre la imagen: uno arrastra, dos pellizcan. */
/** @type {Map<number, { x: number, y: number }>} */
const points = new Map()
let pinch = 0
/** @param {PointerEvent} e */
const onDown = (e) => {
  /** @type {HTMLElement} */ (e.currentTarget).setPointerCapture(e.pointerId)
  points.set(e.pointerId, { x: e.clientX, y: e.clientY })
  if (points.size === 2) { const [a, b] = [...points.values()]; pinch = Math.hypot(a.x - b.x, a.y - b.y) }
}
/** @param {PointerEvent} e */
const onMove = (e) => {
  const before = points.get(e.pointerId)
  if (!before) return
  points.set(e.pointerId, { x: e.clientX, y: e.clientY })
  if (points.size === 2) {
    const [a, b] = [...points.values()]
    const d = Math.hypot(a.x - b.x, a.y - b.y)
    if (pinch) zoomTo(scale.value * d / pinch)
    pinch = d
  } else if (scale.value > 1) {
    x.value += e.clientX - before.x
    y.value += e.clientY - before.y
  }
}
/** @param {PointerEvent} e */
const onUp = (e) => { points.delete(e.pointerId); if (points.size < 2) pinch = 0 }

const failed = ref('')
const share = async () => {
  try { await shareFile(props.src, props.name, props.mime) } catch (e) { failed.value = t.value.conv.shareFailed; console.warn('[messenger] share failed:', asError(e).message) }
}
const download = () => downloadFile(props.src, props.name)

/** @param {KeyboardEvent} e */
const onKey = (e) => { if (e.key === 'Escape') emit('close') }
onMounted(() => window.addEventListener('keydown', onKey))
onUnmounted(() => window.removeEventListener('keydown', onKey))
</script>

<template>
  <div class="viewer" data-testid="image-viewer" role="dialog" :aria-label="name">
    <div class="bar">
      <span class="name">{{ name }}</span>
      <button
        type="button" data-testid="viewer-share" :disabled="!sharable"
        :title="sharable ? t.conv.share : t.conv.shareUnavailable" :aria-label="t.conv.share" @click="share"
      >⇪</button>
      <button type="button" data-testid="viewer-download" :title="t.conv.download" :aria-label="t.conv.download" @click="download">⬇</button>
      <button type="button" data-testid="viewer-close" :title="t.conv.close" :aria-label="t.conv.close" @click="emit('close')">✕</button>
    </div>
    <p v-if="failed" class="failed">{{ failed }}</p>
    <img
      :src="src" alt="" draggable="false" :style="style" :class="{ zoomed: scale > 1 }"
      @wheel="onWheel" @dblclick="onDouble"
      @pointerdown="onDown" @pointermove="onMove" @pointerup="onUp" @pointercancel="onUp"
    />
  </div>
</template>

<style scoped>
.viewer {
  position: fixed; inset: 0; z-index: 50;
  background: color-mix(in srgb, #000 90%, transparent);
  display: flex; align-items: center; justify-content: center;
  padding: env(safe-area-inset-top, 0) 12px env(safe-area-inset-bottom, 0);
  overflow: hidden;
}
.viewer img {
  max-width: 100%; max-height: 100%; object-fit: contain;
  touch-action: none; user-select: none; cursor: zoom-in;
  transition: transform 0.05s linear;
}
.viewer img.zoomed { cursor: grab; }
.bar {
  position: absolute; top: env(safe-area-inset-top, 0); left: 0; right: 0; z-index: 1;
  display: flex; align-items: center; gap: 8px; padding: 10px 12px;
  background: linear-gradient(#000a, transparent);
  color: #fff;
}
.name { flex: 1; min-width: 0; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.bar button {
  width: 40px; height: 40px; border-radius: 50%; border: 1px solid #fff8;
  background: #0006; color: #fff; font-size: 17px; cursor: pointer;
}
.bar button:disabled { opacity: 0.35; cursor: not-allowed; }
.failed { position: absolute; top: 64px; margin: 0; color: #fff; font-size: 13px; }
</style>
