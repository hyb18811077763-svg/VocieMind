<template>
  <div class="filter-bar">
    <div class="filter-bar__item">
      <span class="filter-bar__label">品类</span>
      <el-select v-model="inner.categoryId" placeholder="全部品类" clearable style="width: 150px" @change="emit">
        <el-option v-for="c in categories" :key="c.id" :label="c.name" :value="c.id" />
      </el-select>
    </div>
    <div class="filter-bar__item">
      <span class="filter-bar__label">品牌</span>
      <el-select v-model="inner.brandId" placeholder="全部品牌" clearable style="width: 130px" @change="emit">
        <el-option v-for="b in brands" :key="b.id" :label="b.name" :value="b.id" />
      </el-select>
    </div>
    <div class="filter-bar__item">
      <span class="filter-bar__label">渠道</span>
      <el-select v-model="inner.channelId" placeholder="全部渠道" clearable style="width: 130px" @change="emit">
        <el-option v-for="c in channels" :key="c.id" :label="c.name" :value="c.id" />
      </el-select>
    </div>
    <div class="filter-bar__item">
      <span class="filter-bar__label">商品</span>
      <el-select v-model="inner.sku" placeholder="全部商品" clearable filterable style="width: 170px" @change="emit">
        <el-option v-for="s in skus" :key="s.code" :label="s.name" :value="s.code" />
      </el-select>
    </div>
    <div class="filter-bar__item">
      <span class="filter-bar__label">周期</span>
      <el-radio-group v-model="inner.period" @change="emit">
        <el-radio-button label="day">日</el-radio-button>
        <el-radio-button label="week">周</el-radio-button>
        <el-radio-button label="month">月</el-radio-button>
      </el-radio-group>
    </div>
    <div class="filter-bar__item">
      <el-date-picker
        v-model="inner.range"
        type="daterange"
        value-format="YYYY-MM-DD"
        range-separator="至"
        start-placeholder="开始日期"
        end-placeholder="结束日期"
        style="width: 250px"
        @change="emit"
      />
    </div>
    <div class="filter-bar__item" style="margin-left: auto">
      <el-button type="primary" :icon="Refresh" @click="emit">刷新</el-button>
      <el-button :icon="RefreshLeft" @click="reset">重置</el-button>
    </div>
  </div>
</template>

<script setup>
import { reactive, watch } from 'vue'
import { Refresh, RefreshLeft } from '@element-plus/icons-vue'

const props = defineProps({
  modelValue: { type: Object, default: () => ({}) },
  categories: { type: Array, default: () => [] },
  brands: { type: Array, default: () => [] },
  channels: { type: Array, default: () => [] },
  skus: { type: Array, default: () => [] },
  defaultStart: { type: String, default: '' },
  defaultEnd: { type: String, default: '' }
})
const emitEvent = defineEmits(['change'])

const inner = reactive({
  categoryId: props.modelValue.categoryId ?? null,
  brandId: props.modelValue.brandId ?? null,
  channelId: props.modelValue.channelId ?? null,
  sku: props.modelValue.sku ?? null,
  period: props.modelValue.period ?? 'week',
  range: props.modelValue.startDate && props.modelValue.endDate ? [props.modelValue.startDate,props.modelValue.endDate] : null
})

watch(
  () => props.modelValue,
  (v) => {
    inner.range = v.startDate && v.endDate ? [v.startDate,v.endDate] : null
    Object.keys(inner).forEach((k) => {
      if(k !== 'range') inner[k] = v[k] ?? (k === 'period' ? 'week' : null)
    })
  },
  { deep: true }
)

function emit() {
  emitEvent('change', {
    categoryId: inner.categoryId,
    brandId: inner.brandId,
    channelId: inner.channelId,
    sku: inner.sku,
    period: inner.period,
    startDate: inner.range?.[0],
    endDate: inner.range?.[1]
  })
}

function reset() {
  inner.categoryId = null
  inner.brandId = null
  inner.channelId = null
  inner.sku = null
  inner.period = 'week'
  inner.range = props.defaultStart && props.defaultEnd ? [props.defaultStart, props.defaultEnd] : null
  emit()
}
</script>
