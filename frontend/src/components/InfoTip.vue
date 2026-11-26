<template>
  <el-popover
    placement="top"
    :width="260"
    trigger="click"
    :show-arrow="true"
    popper-class="vm-infotip"
  >
    <template #reference>
      <button type="button" class="infotip" :aria-label="`口径说明：${text}`" :title="text">
        <el-icon :size="13"><InfoFilled /></el-icon>
      </button>
    </template>
    <div class="infotip__body">{{ text }}</div>
  </el-popover>
</template>

<script setup>
import { InfoFilled } from '@element-plus/icons-vue'

/**
 * 口径提示：把公式/统计说明从正文移到标题旁。
 *
 * 为什么用 click 而不是 hover：hover 对键盘和触屏都不可靠。
 * 触发体是真 <button>，Enter/Space 可开，Esc 关闭（Element Plus 自带）。
 */
defineProps({
  text: { type: String, required: true }
})
</script>

<style scoped>
.infotip {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  margin-left: 4px;
  padding: 0;
  color: #9aa3b2;
  background: transparent;
  border: 0;
  border-radius: 50%;
  cursor: pointer;
  vertical-align: middle;
}
.infotip:hover,
.infotip:focus-visible {
  color: var(--eagle-primary, #315dda);
  outline: 2px solid rgba(49, 93, 218, 0.35);
  outline-offset: 1px;
}
.infotip__body {
  font-size: 12.5px;
  line-height: 1.6;
  color: #1f2937;
}
</style>
