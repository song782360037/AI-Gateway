<template>
  <ConsoleLayout>
    <div class="page-card">
      <div class="card-header">
        <span class="card-header__title">模型配置</span>
      </div>

      <el-tabs v-model="activeTab" class="model-config-tabs">
        <el-tab-pane label="智能路由" name="auto-route">
          <AutoRouteTab @error="loadError = true" />
        </el-tab-pane>
        <el-tab-pane label="模型支持" name="supported-model">
          <SupportedModelView />
        </el-tab-pane>
      </el-tabs>
    </div>
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import AutoRouteTab from './AutoRouteTab.vue'
import SupportedModelView from './SupportedModelView.vue'

const activeTab = ref('auto-route')
const loadError = ref(false)
</script>

<style scoped>
.model-config-tabs :deep(.el-tabs__item) {
  font-weight: 600;
  font-size: 14px;
  padding: 0 20px;
  height: 44px;
  line-height: 44px;
  transition: all var(--transition-fast);
}

.model-config-tabs :deep(.el-tabs__item.is-active) {
  font-weight: 700;
  color: var(--color-primary);
}

.model-config-tabs :deep(.el-tabs__active-bar) {
  height: 3px;
  border-radius: 2px;
  background: var(--border-strong);
}

.model-config-tabs :deep(.el-tabs__nav-wrap::after) {
  height: 1px;
  background: var(--border-light);
}
</style>
