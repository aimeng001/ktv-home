<template>
  <footer
    ref="dockRootEl"
    class="ktv-bottom-dock"
    aria-label="底部播控栏"
  >
    <div class="dock-inner">
      <!-- 左侧 5 个 IKTV 原版白线图标按钮 -->
      <div class="dock-group dock-left">
        <button type="button" class="dock-circle dock-play-btn" :aria-label="player.isPlaying ? '暂停' : '播放'" @click="$emit('toggle-play')">
          <span class="dock-icon-ring">
            <img :src="player.isPlaying ? assets.playerPause : assets.playerPlay" alt="" class="dock-png" />
          </span>
          <span>{{ player.isPlaying ? '暂停' : '播放' }}</span>
        </button>

        <button
          type="button"
          class="dock-circle"
          :class="{ active: player.vocalMode === 'accompaniment' }"
          :disabled="!canVocal"
          :aria-disabled="!canVocal"
          :title="canVocal ? '' : '当前曲目无伴唱音轨'"
          :aria-label="canVocal
            ? (player.vocalMode === 'original' ? '当前原唱，点击切换伴唱' : '当前伴唱，点击切换原唱')
            : '当前曲目无伴唱音轨'"
          @click="$emit('toggle-vocal')"
        >
          <span class="dock-icon-ring">
            <img :src="assets.playerVocal" alt="" class="dock-png" />
          </span>
          <span>{{ player.vocalMode === 'original' ? '原唱' : '伴唱' }}</span>
        </button>

        <button type="button" class="dock-circle" aria-label="重唱" @click="$emit('restart')">
          <span class="dock-icon-ring">
            <img :src="assets.iconReplay" alt="" class="dock-png" />
          </span>
          <span>重唱</span>
        </button>

        <button type="button" class="dock-circle" aria-label="切歌" @click="$emit('next')">
          <span class="dock-icon-ring">
            <img :src="assets.iconNext" alt="" class="dock-png" />
          </span>
          <span>切歌</span>
        </button>

        <button type="button" class="dock-circle" aria-label="减小音量" @click="$emit('volume-delta', -VOLUME_STEP)">
          <span class="dock-icon-ring">
            <img :src="assets.iconVolDown" alt="" class="dock-png" />
          </span>
          <span>音量</span>
        </button>
      </div>

      <!-- 中央贴底 16:9 实时 MV 小窗与左右梯形羽化阴影 -->
      <div class="pip-stage-wrap">
        <img :src="assets.shadowLeft" alt="" class="pip-shadow left" />
        <div
          ref="pipSlotEl"
          class="video-container"
          :class="{ 'playing-passthrough': Boolean(player.nowPlaying) }"
          :aria-hidden="player.nowPlaying ? 'true' : undefined"
          role="button"
          tabindex="0"
          aria-label="展开全屏 MV 播放"
          @click="$emit('enter-fullscreen')"
          @keydown.enter.prevent="$emit('enter-fullscreen')"
          @keydown.space.prevent="$emit('enter-fullscreen')"
        >
          <div v-if="!player.nowPlaying" class="pip-idle">
            <img
              :src="effectiveStandbyLogo"
              alt="待机画面"
              class="pip-idle-img"
              @error="logoLoadFailed = true"
            />
            <span>空闲待点歌</span>
          </div>
          <div v-else class="pip-hover-tip">点击全屏</div>
          <span class="pip-inner-shadow left" aria-hidden="true" />
          <span class="pip-inner-shadow right" aria-hidden="true" />
        </div>
        <img :src="assets.shadowRight" alt="" class="pip-shadow right" />
      </div>

      <!-- 右侧 5 个 IKTV 原版白线图标按钮 -->
      <div class="dock-group dock-right">
        <button type="button" class="dock-circle" aria-label="增加音量" @click="$emit('volume-delta', VOLUME_STEP)">
          <span class="dock-icon-ring">
            <img :src="assets.iconVolUp" alt="" class="dock-png" />
          </span>
          <span>音量</span>
        </button>

        <button type="button" class="dock-circle" aria-label="伴奏降调" @click="$emit('pitch-delta', -1)">
          <span class="dock-icon-ring">
            <img :src="assets.iconToneDown" alt="" class="dock-png" />
          </span>
          <span>降调</span>
        </button>

        <button type="button" class="dock-circle" aria-label="伴奏升调" @click="$emit('pitch-delta', 1)">
          <span class="dock-icon-ring">
            <img :src="assets.iconToneUp" alt="" class="dock-png" />
          </span>
          <span>升调</span>
        </button>

        <button type="button" class="dock-circle" aria-label="氛围音效与音轨说明" @click="$emit('open-mixer')">
          <span class="dock-icon-ring">
            <AudioLines :size="30" class="dock-svg" aria-hidden="true" />
          </span>
          <span>音效</span>
        </button>

        <button type="button" class="dock-circle queue-btn" aria-label="打开已点队列抽屉" @click="$emit('open-queue')">
          <span class="dock-icon-ring">
            <img :src="assets.playerQueue" alt="" class="dock-png" />
            <em class="queue-badge">{{ player.queueCount }}</em>
          </span>
          <span>已点</span>
        </button>
      </div>
    </div>
  </footer>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { AudioLines } from 'lucide-vue-next'
import { KTV_ASSETS } from './ktvCatalogPresets'
import { VOLUME_STEP } from './ktvControlSteps'
import { usePlayerStore } from '../../stores/player'
import { usePointerBlurContainer } from '../../utils/controlButtonFocus'

const props = defineProps({
  standbyLogoUrl: { type: String, default: '' }
})

defineEmits([
  'toggle-play',
  'toggle-vocal',
  'restart',
  'next',
  'volume-delta',
  'pitch-delta',
  'open-mixer',
  'open-queue',
  'enter-fullscreen',
])

const player = usePlayerStore()
const assets = KTV_ASSETS
const dockRootEl = ref(null)
const pipSlotEl = ref(null)
const logoLoadFailed = ref(false)
usePointerBlurContainer(dockRootEl)

watch(() => props.standbyLogoUrl, () => {
  logoLoadFailed.value = false
})

const effectiveStandbyLogo = computed(() => (
  !logoLoadFailed.value && props.standbyLogoUrl
    ? props.standbyLogoUrl
    : assets.standbyBanner
))

const canVocal = computed(() => (
  player.nowPlaying?.song?.hasVocalTrack === true
  || ['DUAL_TRACK', 'DUAL_CHANNEL'].includes(player.audioLayout?.layout)
))

defineExpose({ pipSlotEl })
</script>

<style scoped>
.ktv-bottom-dock {
  --dock-h: var(--ktv-dock-height, clamp(140px, 16vh, 176px));
  height: var(--dock-h);
  width: 100%;
  background: linear-gradient(0deg, rgba(6, 9, 18, 0.9), rgba(6, 9, 18, 0.48) 72%, transparent);
  flex: none;
  z-index: 20;
}
.dock-inner {
  width: min(100%, var(--ktv-stage-max-width, 1680px));
  height: 100%;
  margin-inline: auto;
  padding: 0 clamp(14px, 1.4vw, 24px);
  display: grid;
  grid-template-columns: 1fr auto 1fr;
  align-items: center;
  gap: clamp(8px, 0.9vw, 18px);
}
.dock-group {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: clamp(2px, 0.45vw, 8px);
  height: 100%;
  align-items: center;
}
.dock-circle {
  position: relative;
  border-radius: 14px;
  max-width: clamp(84px, 6.2vw, 118px);
  width: 100%;
  height: clamp(94px, 12.5vh, 134px);
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: clamp(4px, 0.55vh, 8px);
  background: transparent;
  border: none;
  color: rgba(246, 248, 252, 0.96);
  font-size: clamp(13px, 0.85vw, 16px);
  font-weight: 500;
  transition: transform 0.18s ease, opacity 0.18s ease;
}
.dock-icon-ring {
  position: relative;
  width: clamp(54px, 4.2vw, 76px);
  height: clamp(54px, 4.2vw, 76px);
  border-radius: 50%;
  display: grid;
  place-items: center;
  border: 2px solid transparent;
  transition: background-color 0.18s ease, box-shadow 0.18s ease, border-color 0.18s ease, transform 0.18s ease;
}
.dock-circle:focus-visible .dock-icon-ring {
  background: var(--iktv-blue);
  box-shadow: 0 0 18px var(--iktv-blue-glow);
  transform: scale(1.06);
}
.dock-circle:focus-visible {
  outline: none;
}
.dock-circle:not(:disabled):active .dock-icon-ring {
  background: rgba(49, 130, 251, 0.35);
  transform: scale(0.95);
}
.dock-circle.active .dock-icon-ring {
  border-color: rgba(49, 130, 251, 0.72);
  background: rgba(49, 130, 251, 0.22);
}
.dock-circle:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
.dock-play-btn .dock-icon-ring {
  background: var(--iktv-blue);
  box-shadow: 0 0 18px var(--iktv-blue-glow);
}
.ktv-bottom-dock:has(.dock-circle:focus-visible) .dock-play-btn:not(:focus-visible) .dock-icon-ring {
  background: transparent;
  box-shadow: none;
}
@media (hover: hover) and (pointer: fine) {
  .dock-circle:not(:disabled):hover .dock-icon-ring {
    background: var(--iktv-blue);
    box-shadow: 0 0 18px var(--iktv-blue-glow);
    transform: scale(1.06);
  }
  .dock-circle:disabled:hover .dock-icon-ring {
    background: transparent;
    box-shadow: none;
    transform: none;
  }
  .ktv-bottom-dock:has(.dock-circle:hover) .dock-play-btn:not(:hover) .dock-icon-ring {
    background: transparent;
    box-shadow: none;
  }
}
.dock-png {
  width: clamp(32px, 2.4vw, 44px);
  height: clamp(32px, 2.4vw, 44px);
  object-fit: contain;
}
.dock-svg {
  width: clamp(26px, 2vw, 34px);
  height: clamp(26px, 2vw, 34px);
  color: rgba(255, 255, 255, 0.92);
  stroke-width: 1.85;
}
.queue-badge {
  position: absolute;
  top: 2px;
  right: 0;
  min-width: clamp(20px, 1.3vw, 24px);
  height: clamp(20px, 1.3vw, 24px);
  padding: 0 5px;
  border-radius: 999px;
  background: #ef4444;
  color: #fff;
  font-size: clamp(11px, 0.7vw, 13px);
  font-style: normal;
  font-weight: 800;
  display: grid;
  place-items: center;
  box-shadow: 0 2px 6px rgba(0, 0, 0, 0.5);
}

.pip-stage-wrap {
  display: flex;
  align-items: flex-end;
  height: 100%;
}
.pip-shadow {
  width: clamp(34px, 3vw, 56px);
  height: min(var(--dock-h), calc(26vw * 9 / 16));
  object-fit: fill;
  pointer-events: none;
}
.video-container {
  position: relative;
  width: min(calc(var(--dock-h) * 16 / 9), 26vw, 356px);
  max-height: 100%;
  aspect-ratio: 16 / 9;
  border-radius: 2px;
  overflow: hidden;
  background: #04060b;
  box-shadow: 0 0 28px rgba(0, 0, 0, 0.72);
  cursor: pointer;
  transition: box-shadow 0.18s ease;
}
.video-container.playing-passthrough {
  pointer-events: none;
}
.video-container:focus-visible {
  box-shadow: 0 0 0 2px var(--iktv-blue), 0 0 24px var(--iktv-blue-glow);
  outline: none;
}
@media (hover: hover) and (pointer: fine) {
  .video-container:hover {
    box-shadow: 0 0 0 2px var(--iktv-blue), 0 0 24px var(--iktv-blue-glow);
  }
}
.pip-inner-shadow {
  position: absolute;
  top: 0;
  bottom: 0;
  width: clamp(16px, 1.4vw, 26px);
  pointer-events: none;
  z-index: 2;
}
.pip-inner-shadow.left {
  left: 0;
  background: linear-gradient(90deg, rgba(0, 0, 0, 0.72), transparent);
}
.pip-inner-shadow.right {
  right: 0;
  background: linear-gradient(270deg, rgba(0, 0, 0, 0.72), transparent);
}
.pip-idle {
  position: relative;
  width: 100%;
  height: 100%;
  display: grid;
  place-items: center;
}
.pip-idle-img {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
  opacity: 0.78;
}
.pip-idle span {
  position: absolute;
  left: 50%;
  bottom: 8px;
  transform: translateX(-50%);
  z-index: 3;
  white-space: nowrap;
  font-size: 11px;
  color: rgba(255, 255, 255, 0.94);
  background: rgba(6, 9, 16, 0.8);
  border: 1px solid rgba(255, 255, 255, 0.12);
  padding: 2px 10px;
  border-radius: 999px;
}
.pip-hover-tip {
  position: absolute;
  inset: auto 0 6px 0;
  margin: 0 auto;
  width: fit-content;
  padding: 3px 10px;
  border-radius: 999px;
  background: rgba(0, 0, 0, 0.72);
  color: #fff;
  font-size: 11px;
  opacity: 0;
  transition: opacity 0.18s ease;
  pointer-events: none;
  z-index: 3;
}
@media (hover: hover) and (pointer: fine) {
  .video-container:hover .pip-hover-tip {
    opacity: 1;
  }
}

@media (max-width: 1180px) {
  .ktv-bottom-dock {
    --dock-h: var(--ktv-dock-height, clamp(116px, 15vh, 144px));
  }
  .dock-circle {
    height: clamp(82px, 11vh, 102px);
    font-size: 12px;
  }
  .dock-icon-ring {
    width: clamp(44px, 4.4vw, 56px);
    height: clamp(44px, 4.4vw, 56px);
  }
  .dock-png {
    width: clamp(26px, 2.6vw, 34px);
    height: clamp(26px, 2.6vw, 34px);
  }
  .video-container {
    width: min(calc(var(--dock-h) * 16 / 9), 23vw);
  }
  .pip-shadow {
    width: 26px;
    height: min(var(--dock-h), calc(23vw * 9 / 16));
  }
}

@media (max-width: 960px) {
  .pip-shadow { display: none; }
}

@media (max-width: 759px) {
  .ktv-bottom-dock {
    height: auto;
  }
  .dock-inner {
    grid-template-columns: 1fr;
    gap: 6px;
    padding: 6px 8px calc(8px + var(--safe-bottom));
  }
  .pip-stage-wrap {
    order: -1;
    justify-content: center;
    align-items: center;
    height: 108px;
  }
  .video-container {
    width: min(192px, 56vw);
    max-width: 204px;
    height: auto;
    max-height: 108px;
    aspect-ratio: 16 / 9;
    border-radius: 8px;
  }
  .dock-group {
    height: 58px;
    gap: 4px;
  }
  .dock-circle {
    height: 58px;
    border-radius: 10px;
    font-size: 11px;
    gap: 2px;
  }
  .dock-icon-ring {
    width: 34px;
    height: 34px;
  }
  .dock-png { width: 22px; height: 22px; }
  .queue-badge { top: -2px; right: -4px; min-width: 17px; height: 17px; font-size: 10px; }
}
</style>
