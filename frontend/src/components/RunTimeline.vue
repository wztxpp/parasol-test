<script setup lang="ts">
import { Activity, ArrowDown, Check, CircleAlert, SkipForward } from 'lucide-vue-next'
import { computed } from 'vue'
import type { Run } from '../types'
import { formatRunTime, statusLabel } from '../types'

const props = defineProps<{ run: Run }>()

const successfulSteps = computed(() => props.run.steps.filter((step) => step.status === 'SUCCEEDED').length)
const failedSteps = computed(() => props.run.steps.filter((step) => step.status === 'FAILED').length)
const skippedSteps = computed(() => props.run.steps.filter((step) => step.status === 'SKIPPED').length)
const totalSteps = computed(() => props.run.steps.length)
const successPercent = computed(() => totalSteps.value ? successfulSteps.value / totalSteps.value * 100 : 0)
const pendingSteps = computed(() => totalSteps.value - successfulSteps.value - failedSteps.value - skippedSteps.value)
const runTitle = computed(() => {
  if (props.run.status === 'SUCCEEDED') {
    return '执行成功'
  }
  if (props.run.status === 'FAILED') {
    return '执行失败'
  }
  return props.run.status === 'RUNNING' ? '正在执行' : '等待执行'
})
const runDuration = computed(() => {
  if (!props.run.finishedAt) {
    return '尚未结束'
  }
  const elapsedMs = Date.parse(props.run.finishedAt) - Date.parse(props.run.startedAt)
  return elapsedMs + ' ms'
})

// 正文保持原文，避免重新解析 JSON 改变大整数等内容；模板插值负责转义 HTML。
function formatBody(body: string): string {
  return body === '' ? '（空正文）' : body
}

function sourceNodeName(nodeId: string): string {
  return props.run.steps.find((step) => step.nodeId === nodeId)?.name ?? nodeId
}
</script>

<template>
  <section class="run-panel" aria-label="测试运行详情">
    <div class="run-banner" :class="props.run.status.toLowerCase()">
      <span class="run-emblem" aria-hidden="true">
        <Check v-if="props.run.status === 'SUCCEEDED'" :size="27" />
        <CircleAlert v-else-if="props.run.status === 'FAILED'" :size="27" />
        <Activity v-else :size="26" />
      </span>
      <div class="run-title">
        <p class="run-instance">{{ props.run.instanceName }}</p>
        <h2 role="status">{{ runTitle }}</h2>
        <p v-if="props.run.status === 'SUCCEEDED'">全部 {{ totalSteps }} 个节点通过</p>
        <p v-else-if="props.run.status === 'FAILED'">{{ successfulSteps }} / {{ totalSteps }} 个节点通过 · 本次运行未通过</p>
        <p v-else>结果尚未确定，请等待执行结束</p>
      </div>
      <div class="run-counts" aria-label="节点结果汇总">
        <span class="succeeded">成功 <strong>{{ successfulSteps }}</strong></span>
        <span class="failed">失败 <strong>{{ failedSteps }}</strong></span>
        <span>跳过 <strong>{{ skippedSteps }}</strong></span>
        <span v-if="pendingSteps">待完成 <strong>{{ pendingSteps }}</strong></span>
      </div>
    </div>
    <dl class="run-facts">
      <div><dt>开始时间</dt><dd>{{ formatRunTime(props.run.startedAt) }}</dd></div>
      <div><dt>结束时间</dt><dd>{{ props.run.finishedAt ? formatRunTime(props.run.finishedAt) : '尚未结束' }}</dd></div>
      <div><dt>总耗时（含等待）</dt><dd>{{ runDuration }}</dd></div>
      <div class="run-id"><dt>运行编号</dt><dd><code>{{ props.run.id }}</code></dd></div>
    </dl>
    <div
      class="run-progress"
      role="progressbar"
      aria-label="成功节点"
      :aria-valuemin="0"
      :aria-valuemax="100"
      :aria-valuenow="successPercent"
    ><div :style="{ width: successPercent + '%' }"></div></div>

    <p v-if="props.run.error" class="inline-error run-error" role="alert"><strong>失败原因：</strong>{{ props.run.error }}</p>

    <div class="run-transmission-heading">
      <h3>节点结果与传输信息</h3>
      <p>请求、响应及传递值按本次执行记录展示</p>
    </div>

    <ol class="timeline">
      <li v-for="(step, index) in props.run.steps" :key="step.nodeId" :class="step.status.toLowerCase()">
        <span class="timeline-icon" aria-hidden="true">
          <Check v-if="step.status === 'SUCCEEDED'" :size="17" />
          <CircleAlert v-else-if="step.status === 'FAILED'" :size="17" />
          <SkipForward v-else-if="step.status === 'SKIPPED'" :size="16" />
          <Activity v-else-if="step.status === 'RUNNING'" :size="17" />
          <span v-else>{{ String(index + 1).padStart(2, '0') }}</span>
        </span>
        <div class="timeline-copy">
          <strong>{{ index + 1 }}. {{ step.name }}</strong>
        </div>
        <div class="timeline-meta">
          <span class="status-pill" :class="step.status.toLowerCase()">{{ statusLabel[step.status] }}</span>
        </div>
        <div class="step-transmission">
          <div class="step-facts">
            <span>HTTP 状态：<strong>{{ step.httpStatus ?? '未记录' }}</strong></span>
            <span v-if="step.expectedStatus != null">期望状态：<strong>{{ step.expectedStatus }}</strong></span>
            <span>节点耗时：<strong>{{ step.durationMs == null ? '未记录' : step.durationMs + ' ms' }}</strong></span>
          </div>
          <p v-if="step.error" class="inline-error step-error"><strong>失败原因：</strong>{{ step.error }}</p>
          <p v-if="step.status === 'SKIPPED'" class="transmission-empty">此节点已跳过，未执行请求。</p>
          <p v-else-if="step.expectedStatus == null" class="transmission-empty">
            此历史记录未保存请求、响应和传递值。
            <span v-if="step.exports.length">已记录的输出字段：{{ step.exports.join('、') }}</span>
          </p>
          <p v-else-if="step.status === 'QUEUED'" class="transmission-empty">等待执行，尚无传输信息。</p>
          <template v-else>
            <div class="transmission-grid">
              <section class="transfer-block" aria-label="请求内容">
                <h4>请求</h4>
                <template v-if="step.request">
                  <p class="transfer-url"><strong>{{ step.request.method }}</strong> <code>{{ step.request.url }}</code></p>
                  <h5>请求头（应用发送）</h5>
                  <dl v-if="Object.keys(step.request.headers).length" class="transfer-values">
                    <div v-for="(values, name) in step.request.headers" :key="name">
                      <dt>{{ name }}</dt><dd><code>{{ values.join('\n') }}</code></dd>
                    </div>
                  </dl>
                  <p v-else class="transmission-empty">无请求头</p>
                  <h5>请求正文</h5>
                  <pre class="transfer-body">{{ formatBody(step.request.body) }}</pre>
                </template>
                <p v-else class="transmission-empty">尚未记录已准备发送的请求。</p>
              </section>
              <section class="transfer-block" aria-label="响应内容">
                <h4>响应 <span v-if="step.httpStatus != null">HTTP {{ step.httpStatus }}</span></h4>
                <template v-if="step.response">
                  <h5>响应头</h5>
                  <dl v-if="Object.keys(step.response.headers).length" class="transfer-values">
                    <div v-for="(values, name) in step.response.headers" :key="name">
                      <dt>{{ name }}</dt><dd><code>{{ values.join('\n') }}</code></dd>
                    </div>
                  </dl>
                  <p v-else class="transmission-empty">无响应头</p>
                  <h5>响应正文 <span v-if="step.response.bodyEncoding === 'base64'">（Base64）</span></h5>
                  <pre class="transfer-body">{{ step.response.bodyEncoding === 'base64' ? step.response.body : formatBody(step.response.body) }}</pre>
                </template>
                <p v-else class="transmission-empty">未取得完整响应。{{ step.request ? '请求可能已到达目标服务。' : '' }}</p>
              </section>
            </div>
            <div class="transfer-bindings">
              <section aria-label="节点输入">
                <h4>节点输入 · 传入字段和值</h4>
                <dl v-if="step.inputs?.length" class="transfer-values input-values">
                  <div v-for="input in step.inputs" :key="input.targetKey">
                    <dt>{{ sourceNodeName(input.sourceNodeId) }} / <code>{{ input.sourceKey }}</code> → <code>{{ input.targetKey }}</code></dt>
                    <dd><code>{{ JSON.stringify(input.value) }}</code></dd>
                  </div>
                </dl>
                <p v-else class="transmission-empty">{{ step.inputs == null ? '未记录输入绑定结果' : '没有已绑定的输入值' }}</p>
              </section>
              <section aria-label="节点输出">
                <h4>节点输出 · 提取字段和值</h4>
                <dl v-if="step.outputs && Object.keys(step.outputs).length" class="transfer-values">
                  <div v-for="(value, key) in step.outputs" :key="key">
                    <dt><code>{{ key }}</code></dt><dd><code>{{ JSON.stringify(value) }}</code></dd>
                  </div>
                </dl>
                <p v-else class="transmission-empty">{{ step.outputs == null ? '未记录输出提取结果' : '没有已提取的输出值' }}</p>
              </section>
            </div>
          </template>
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
