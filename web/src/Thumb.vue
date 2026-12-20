<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { ImageOff, Film } from '@lucide/vue'
import type { Member } from './catalog'
import { useMedia } from './media'
const props = defineProps<{ file: Member | null }>()
const visible = ref(false)
const holder = ref<HTMLElement>()
const { src, error, failed } = useMedia(() => (visible.value ? props.file : null))
let observer: IntersectionObserver
onMounted(() => {
  observer = new IntersectionObserver(
    (entries) => {
      if (entries.some((e) => e.isIntersecting)) {
        visible.value = true
        observer.disconnect()
      }
    },
    { rootMargin: '120px' },
  )
  observer.observe(holder.value!)
})
onUnmounted(() => observer.disconnect())
</script>
<template>
  <span class="thumb" ref="holder">
    <img v-if="src" :src="src" @error="failed" alt="" loading="lazy" decoding="async" />
    <span v-else-if="error" class="missing"><ImageOff />封面不可用</span>
    <Film v-else-if="!file" :size="30" />
    <slot />
  </span>
</template>
