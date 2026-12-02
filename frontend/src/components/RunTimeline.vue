<script setup lang="ts">
import { Activity, ArrowDown, Check, CircleAlert, Clock3, SkipForward } from 'lucide-vue-next'
import { computed } from 'vue'
import type { Run } from '../types'
import { statusLabel } from '../types'

const props = defineProps<{ run: Run }>()

const successfulSteps = computed(() => props.run.steps.filter((step) => step.status === 'SUCCEEDED').length)
const totalSteps = computed(() => props.run.steps.length)
const successPercent = computed(() => totalSteps.value ? successfulSteps.value / totalSteps.value * 100 : 0)
</script>

<template>
  <section class="run-panel" aria-label="测试运行详情">
    <div class="run-banner" :class="props.run.status.toLowerCase()">
      <span class="run-emblem">
        <Check v-if="props.run.status === 'SUCCEEDED'" :size="27" />
        <CircleAlert v-else-if="props.run.status === 'FAILED'" :size="27" />
        <Activity v-else :size="26" />
      </span>
      <div class="run-title">
        <p class="eyebrow">INSTANCE RUN</p>
        <h2>{{ props.run.instanceName }}</h2>
        <p v-if="props.run.status === 'SUCCEEDED'">调用链全部通过 · {{ successfulSteps }} / {{ totalSteps }}</p>
        <p v-else>{{ statusLabel[props.run.status] }} · {{ successfulSteps }} / {{ totalSteps }} 节点通过</p>
      </div>
      <span class="run-status" role="status">{{ statusLabel[props.run.status] }}</span>
    </div>
    <div
      class="run-progress"
      role="progressbar"
      aria-label="成功节点"
      :aria-valuemin="0"
      :aria-valuemax="100"
      :aria-valuenow="successPercent"
    ><div :style="{ width: successPercent + '%' }"></div></div>

    <p v-if="props.run.error" class="inline-error run-error" role="alert">{{ props.run.error }}</p>

    <ol class="timeline">
      <li v-for="(step, index) in props.run.steps" :key="step.nodeId" :class="step.status.toLowerCase()">
        <span class="timeline-icon">
          <Check v-if="step.status === 'SUCCEEDED'" :size="17" />
          <CircleAlert v-else-if="step.status === 'FAILED'" :size="17" />
          <SkipForward v-else-if="step.status === 'SKIPPED'" :size="16" />
          <Activity v-else-if="step.status === 'RUNNING'" :size="17" />
          <span v-else>{{ String(index + 1).padStart(2, '0') }}</span>
        </span>
        <div class="timeline-copy">
          <strong>{{ step.name }}</strong>
          <p v-if="step.exports.length" class="export-names">输出 <code v-for="key in step.exports" :key="key">{{ key }}</code></p>
          <p v-if="step.error" class="inline-error">{{ step.error }}</p>
        </div>
        <div class="timeline-meta">
          <span class="status-pill" :class="step.status.toLowerCase()">{{ statusLabel[step.status] }}</span>
          <code v-if="step.httpStatus !== null">HTTP {{ step.httpStatus }}</code>
          <small v-if="step.durationMs !== null"><Clock3 :size="12" />{{ step.durationMs }} ms</small>
        </div>
        <ArrowDown
          v-if="index + 1 < props.run.steps.length"
          class="timeline-arrow"
          :class="{ flowing: props.run.status === 'RUNNING' && step.status === 'SUCCEEDED' && props.run.steps[index + 1]?.status !== 'SUCCEEDED' }"
          :size="15"
          aria-hidden="true"
        />
      </li>
    </ol>
  </section>
</template>
