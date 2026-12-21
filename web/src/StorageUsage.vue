<script setup lang="ts">
import { HardDrive } from '@lucide/vue'
import type { DiskSpace } from './openlist'

defineProps<{ space: DiskSpace | null | undefined }>()
const gib = (n: number) => (n / 1024 ** 3).toFixed(2) + ' GiB'
</script>
<template>
  <section class="storage" aria-label="网盘存储空间" aria-live="polite">
    <strong><HardDrive :size="16" />网盘存储空间</strong>
    <template v-if="space">
      <progress aria-label="磁盘使用率" :max="space.totalBytes" :value="space.usedBytes" />
      <dl>
        <dt>总容量</dt>
        <dd>{{ gib(space.totalBytes) }}</dd>
        <dt>已用</dt>
        <dd>{{ gib(space.usedBytes) }}</dd>
        <dt>剩余</dt>
        <dd>{{ gib(space.freeBytes) }}</dd>
      </dl>
      <span>含系统及其他文件，扣除保留空间后可用 {{ gib(space.availableBytes) }}。</span>
    </template>
    <span v-else>{{ space === undefined ? '正在读取容量…' : '容量暂不可用' }}</span>
  </section>
</template>
