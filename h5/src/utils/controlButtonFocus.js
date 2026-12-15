import { onBeforeUnmount, watch } from 'vue'

/**
 * 控制按钮点击失焦守卫：
 * 鼠标或触屏点击操作按钮后立即释放 DOM 焦点，防止 :focus-visible 导致按钮持续点亮，
 * 同时完整保留键盘 Tab / 方向键导航时的 :focus-visible 无障碍焦点环。
 */
export function createControlButtonBlurGuard() {
  let lastPointerAt = null

  function onPointerDown() {
    lastPointerAt = Date.now()
  }

  function onClick(event) {
    if (!event) return
    const target = event.target
    const btn = target && typeof target.closest === 'function' ? target.closest('button') : null
    if (!btn) return
    const container = event.currentTarget
    if (container && typeof container.contains === 'function' && !container.contains(btn)) return

    const isPointerTriggered =
      (typeof event.detail === 'number' && event.detail > 0) ||
      (lastPointerAt !== null && Date.now() - lastPointerAt < 1000)

    if (isPointerTriggered && typeof btn.blur === 'function') {
      btn.blur()
    }
  }

  return { onPointerDown, onClick }
}

/**
 * 在容器挂载/卸载（含 v-if 切换）时绑定原生捕获阶段指针失焦监听，
 * 避免与 Vue 事件代理的时间戳机制及子节点 .stop 修饰符冲突。
 */
export function usePointerBlurContainer(containerRef) {
  const guard = createControlButtonBlurGuard()
  let boundEl = null

  function bind(el) {
    if (boundEl === el) return
    if (boundEl) {
      boundEl.removeEventListener('pointerdown', guard.onPointerDown, true)
      boundEl.removeEventListener('click', guard.onClick, true)
    }
    boundEl = el || null
    if (boundEl) {
      boundEl.addEventListener('pointerdown', guard.onPointerDown, { capture: true, passive: true })
      boundEl.addEventListener('click', guard.onClick, { capture: true })
    }
  }

  watch(containerRef, (el) => bind(el), { immediate: true, flush: 'post' })
  onBeforeUnmount(() => bind(null))
  return guard
}

/**
 * 面板隐藏或退出全屏时清理残留焦点，避免重新唤出控制栏时按钮仍呈聚焦点亮态。
 */
export function blurActiveElementWithin(container) {
  if (!container || typeof document === 'undefined') return
  const active = document.activeElement
  if (active && typeof container.contains === 'function' && container.contains(active) && typeof active.blur === 'function') {
    active.blur()
  }
}
