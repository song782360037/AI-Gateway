<template>
  <div class="markdown-body" v-html="html" />
</template>

<script setup lang="ts">
import { computed } from 'vue'
import MarkdownIt from 'markdown-it'
import DOMPurify from 'dompurify'

const props = defineProps<{
  /** Markdown 源文本；流式过程中每次 chunk 变化都会重新渲染 */
  source: string
}>()

const md = new MarkdownIt({
  html: false, // 不允许原始 HTML，配合 DOMPurify 双重防护
  linkify: true,
  breaks: true,
})

// 外链统一新窗口打开，避免在后台内跳走
md.renderer.rules.link_open = (tokens, idx, options, _env, self) => {
  const token = tokens[idx]
  token.attrSet('target', '_blank')
  token.attrSet('rel', 'noopener noreferrer')
  return self.renderToken(tokens, idx, options)
}

const html = computed(() => DOMPurify.sanitize(md.render(props.source ?? '')))
</script>

<style scoped>
.markdown-body {
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--ink-primary);
  word-break: break-word;
}

.markdown-body :deep(> :first-child) {
  margin-top: 0;
}

.markdown-body :deep(> :last-child) {
  margin-bottom: 0;
}

.markdown-body :deep(p),
.markdown-body :deep(ul),
.markdown-body :deep(ol),
.markdown-body :deep(blockquote),
.markdown-body :deep(pre),
.markdown-body :deep(table) {
  margin: 0 0 10px;
}

.markdown-body :deep(ul),
.markdown-body :deep(ol) {
  padding-left: 22px;
}

.markdown-body :deep(li + li) {
  margin-top: 3px;
}

.markdown-body :deep(h1),
.markdown-body :deep(h2),
.markdown-body :deep(h3),
.markdown-body :deep(h4) {
  margin: 14px 0 8px;
  font-weight: 700;
  line-height: 1.35;
}

.markdown-body :deep(h1) {
  font-size: 18px;
}

.markdown-body :deep(h2) {
  font-size: 16px;
}

.markdown-body :deep(h3),
.markdown-body :deep(h4) {
  font-size: 14.5px;
}

.markdown-body :deep(code) {
  font-family: var(--font-mono);
  font-size: 12.5px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--bg-subtle);
}

.markdown-body :deep(pre) {
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  background: var(--bg-inset);
  overflow-x: auto;
}

.markdown-body :deep(pre code) {
  padding: 0;
  background: transparent;
  font-size: 12px;
  line-height: 1.55;
}

.markdown-body :deep(blockquote) {
  padding: 4px 12px;
  border-left: 3px solid var(--border-strong);
  color: var(--ink-secondary);
}

.markdown-body :deep(table) {
  border-collapse: collapse;
  display: block;
  max-width: 100%;
  overflow-x: auto;
  font-size: 12.5px;
}

.markdown-body :deep(th),
.markdown-body :deep(td) {
  border: 1px solid var(--border-subtle);
  padding: 5px 10px;
  text-align: left;
}

.markdown-body :deep(th) {
  background: var(--bg-subtle);
  font-weight: 700;
}

.markdown-body :deep(a) {
  color: var(--color-primary);
  text-decoration: none;
}

.markdown-body :deep(a:hover) {
  text-decoration: underline;
}

.markdown-body :deep(img) {
  max-width: 100%;
}

.markdown-body :deep(hr) {
  border: 0;
  border-top: 1px solid var(--border-subtle);
  margin: 12px 0;
}
</style>
