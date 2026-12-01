<template>
  <ConsoleLayout>
    <div class="console-view">
      <div class="sheet">
        <div class="tabs-bar">
          <div class="tabs-nav" role="tablist">
            <button
              type="button"
              class="tab-btn"
              :class="{ 'is-active': activeTab === 'auto-route' }"
              @click="activeTab = 'auto-route'"
            >
              智能路由 (Auto Route)
            </button>
            <button
              type="button"
              class="tab-btn"
              :class="{ 'is-active': activeTab === 'supported-model' }"
              @click="activeTab = 'supported-model'"
            >
              模型支持 (/v1/models)
            </button>
          </div>
        </div>

        <AutoRouteTab v-show="activeTab === 'auto-route'" />
        <SupportedModelView v-show="activeTab === 'supported-model'" />
      </div>
    </div>
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import AutoRouteTab from './AutoRouteTab.vue'
import SupportedModelView from './SupportedModelView.vue'

const activeTab = ref<'auto-route' | 'supported-model'>('auto-route')
</script>

<style scoped>
.tabs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-bottom: 1px solid var(--border-subtle);
  padding: 0 20px;
}

.tabs-nav {
  display: flex;
  gap: 24px;
}

.tab-btn {
  position: relative;
  height: 46px;
  border: none;
  background: transparent;
  color: var(--ink-secondary);
  font-size: 14px;
  font-weight: 600;
  padding: 0 2px;
  cursor: pointer;
  transition: color var(--transition-fast);
}

.tab-btn:hover {
  color: var(--ink-primary);
}

.tab-btn.is-active {
  color: var(--accent);
}

.tab-btn.is-active::after {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  bottom: -1px;
  height: 2px;
  background: var(--accent);
}
</style>
