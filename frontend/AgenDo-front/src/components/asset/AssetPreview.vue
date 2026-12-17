<script setup>
import { computed, ref, watch } from 'vue'
import AppDrawer from '@/components/ui/AppDrawer.vue'
import { assetContent, assetPreviewUrl, DOCX_MEDIA_TYPE, getAsset } from '@/api/resources'

const props = defineProps({
  asset: { type: Object, default: null },
})
const emit = defineEmits(['close'])

const loading = ref(false)
const errorMsg = ref('')
const htmlText = ref('')
const resolved = ref({ mediaType: '', displayName: '' })

const isImage = computed(() => resolved.value.mediaType.startsWith('image/'))
const isPdf = computed(() => resolved.value.mediaType === 'application/pdf')
const isDocx = computed(() => resolved.value.mediaType === DOCX_MEDIA_TYPE)
const isSupported = computed(() => isImage.value || isPdf.value || isDocx.value)

/** 注入适配样式 + 自适应缩放脚本：
 *  - 补 <meta charset="UTF-8">，确保 iframe srcdoc 按 UTF-8 解析中文；
 *  - 去掉 body 默认外边距，图片缩放到页面宽度不变形；
 *  - 运行时测量内容自然宽度，按 视口宽/自然宽 等比缩放，消除横向滚动条（纵向滚动保留）。
 *    用 zoom 而非 transform:scale——zoom 会改变布局尺寸，iframe 滚动条能正确收敛。 */
const FIT_SCRIPT =
  '<script>' +
  '(function(){' +
  'var natural=null;' +
  'function fit(){var de=document.documentElement;' +
  'if(natural===null){document.body.style.zoom=1;natural=de.scrollWidth;}' +
  'var vp=de.clientWidth;' +
  'var s=natural&&natural>vp?vp/natural:1;' +
  'document.body.style.zoom=s;}' +
  'if(document.readyState==="loading"){document.addEventListener("DOMContentLoaded",fit);}else{fit();}' +
  'window.addEventListener("load",fit);' +
  'window.addEventListener("resize",fit);' +
  '})();' +
  '</' + 'script>'

function fitDocxHtml(html) {
  const head = '<meta charset="UTF-8"><style>html,body{margin:0}body{overflow-x:auto;overflow-wrap:anywhere;word-break:break-word}img{max-width:100%;height:auto}</style>'
  let out = html.includes('</head>') ? html.replace('</head>', head + '</head>') : head + html
  out = out.includes('</body>') ? out.replace('</body>', FIT_SCRIPT + '</body>') : out + FIT_SCRIPT
  return out
}

async function load() {
  loading.value = true
  errorMsg.value = ''
  htmlText.value = ''
  resolved.value = { mediaType: '', displayName: '' }
  try {
    let mediaType = props.asset.mediaType
    let displayName = props.asset.displayName
    if (!mediaType) {
      const full = await getAsset(props.asset.id)
      mediaType = full.mediaType
      displayName = full.displayName
    }
    resolved.value = { mediaType: mediaType || '', displayName: displayName || props.asset.displayName || '文件预览' }
    if (!isSupported.value) {
      errorMsg.value = '该文件类型暂不支持在线预览'
      return
    }
    if (isDocx.value) {
      const response = await fetch(assetPreviewUrl(props.asset.id), { credentials: 'include' })
      if (response.status === 401) {
        window.dispatchEvent(new Event('agendo:session-expired'))
        throw new Error('登录已过期，请重新登录')
      }
      if (!response.ok) throw new Error('文档解析失败，请稍后重试或下载后查看')
      htmlText.value = fitDocxHtml(await response.text())
    }
  } catch (failure) {
    errorMsg.value = failure.message || '预览加载失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

watch(() => props.asset?.id, (id) => { if (id) void load() }, { immediate: true })
</script>

<template>
  <Transition name="asset-drawer">
    <AppDrawer v-if="asset" :title="resolved.displayName || '文件预览'" width="880px" @close="emit('close')">
      <div class="asset-preview">
        <div v-if="loading" class="asset-preview__state">正在加载预览…</div>

        <div v-else-if="errorMsg" class="asset-preview__state">
          <p class="asset-preview__error">{{ errorMsg }}</p>
          <a class="asset-preview__download" :href="assetContent(asset.id, true)">
            下载文件
          </a>
        </div>

        <template v-else>
          <img v-if="isImage" class="asset-preview__image" :src="assetPreviewUrl(asset.id)" :alt="resolved.displayName" />
          <iframe v-else-if="isPdf" class="asset-preview__frame" :src="assetPreviewUrl(asset.id)" :title="resolved.displayName" />
          <iframe v-else-if="isDocx" class="asset-preview__frame" :srcdoc="htmlText" :title="resolved.displayName" />
        </template>
      </div>
      <template #footer>
        <a class="asset-preview__foot-btn" :href="assetContent(asset.id, true)">下载</a>
        <button class="asset-preview__foot-btn asset-preview__foot-btn--primary" type="button" @click="emit('close')">关闭</button>
      </template>
    </AppDrawer>
  </Transition>
</template>

<style scoped>
.asset-preview {
  display: flex;
  flex: 1;
  width: 100%;
  min-height: 0;
  align-items: center;
  justify-content: center;
}

.asset-preview__state {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--space-12);
  color: var(--color-text-secondary);
  font-size: var(--font-size-12);
}

.asset-preview__error {
  margin: 0;
  color: var(--color-danger-text);
}

.asset-preview__image {
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
  border-radius: var(--radius-8);
}

.asset-preview__frame {
  width: 100%;
  height: 100%;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-8);
  background: #ffffff;
}

.asset-preview__download {
  color: var(--color-brand);
  font-size: var(--font-size-11);
  text-decoration: underline;
}

.asset-preview__foot-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 30px;
  padding: 0 var(--space-14);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  background: var(--color-bg-card);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  cursor: pointer;
  text-decoration: none;
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

.asset-preview__foot-btn:hover {
  border-color: var(--color-brand);
  background: var(--color-bg-input);
  color: var(--color-brand);
}

.asset-preview__foot-btn--primary {
  border-color: transparent;
  background: var(--color-brand);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.asset-preview__foot-btn--primary:hover {
  border-color: transparent;
  background: var(--color-brand-hover);
  color: var(--color-text-inverse);
}

/* 右侧抽屉滑入/滑出动画：遮罩淡入淡出，面板从右向左滑入 */
.asset-drawer-enter-active,
.asset-drawer-leave-active {
  transition: opacity 0.25s ease;
}
.asset-drawer-enter-active :deep(.drawer),
.asset-drawer-leave-active :deep(.drawer) {
  transition: transform 0.32s cubic-bezier(0.22, 0.61, 0.36, 1);
}
.asset-drawer-enter-from,
.asset-drawer-leave-to {
  opacity: 0;
}
.asset-drawer-enter-from :deep(.drawer),
.asset-drawer-leave-to :deep(.drawer) {
  transform: translateX(100%);
}
</style>
