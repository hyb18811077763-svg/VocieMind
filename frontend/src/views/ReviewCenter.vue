<template>
  <div>
    <div class="review-switch">
      <el-radio-group v-model="tab" size="small" @change="syncTab">
        <el-radio-button label="gov">治理记录 / 人工复核</el-radio-button>
        <el-radio-button label="nlp">NLP 复核记录</el-radio-button>
      </el-radio-group>
    </div>

    <component :is="currentPane" :key="tab" />
  </div>
</template>

<script setup>
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

const route = useRoute()
const router = useRouter()

const panes = {
  gov: defineAsyncComponent(() => import('@/views/DataGovernance.vue')),
  nlp: defineAsyncComponent(() => import('@/views/NlpReview.vue'))
}

const tab = ref(String(route.query.tab || 'gov') === 'nlp' ? 'nlp' : 'gov')
const currentPane = computed(() => panes[tab.value] || panes.gov)

function syncTab() {
  router.replace({ path: '/review', query: { ...route.query, tab: tab.value } })
}

watch(
  () => route.query.tab,
  (v) => {
    const next = String(v || 'gov') === 'nlp' ? 'nlp' : 'gov'
    if (next !== tab.value) tab.value = next
  }
)
</script>

<style scoped>
.review-switch {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 12px;
}
.muted {
  color: #8a93a3;
  font-size: 12px;
}
</style>
