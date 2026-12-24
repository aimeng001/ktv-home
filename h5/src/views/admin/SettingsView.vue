<template>
  <AdminLayout active="settings">
    <div class="settings-page">
      <header class="page-head">
        <div><h1>系统设置</h1><p>按类别管理服务、AI 模型、入库转码与 TV 展示</p></div>
        <span class="page-context">{{ categories.length }} 个配置分类</span>
      </header>
      <div class="settings-shell">
        <div class="settings-nav">
          <div class="search-wrap"><Search :size="16" /><input v-model="search" class="search" placeholder="搜索设置" aria-label="搜索设置" /></div>
          <div v-if="search" class="search-results">
            <button v-for="item in searchResults" :key="item.key" @click="jump(item)"><span><strong>{{ item.label }}</strong><small>{{ item.category }}</small></span><ChevronRight :size="14" /></button>
            <span v-if="!searchResults.length" class="empty">没有匹配设置</span>
          </div>
          <nav v-else class="category-nav">
            <button v-for="item in categories" :key="item.key" class="category-button" :class="{active: section === item.key}" @click="selectSection(item.key)">
              <span class="category-icon"><component :is="item.icon" :size="17" /></span>
              <span class="category-copy"><strong>{{ item.label }}</strong><small>{{ item.description }}</small></span>
              <ChevronRight :size="15" class="chevron" />
            </button>
          </nav>
        </div>

        <div class="settings-content">
        <div v-if="hasLoadErrors" class="settings-load-alert" role="alert">
          <span>部分设置读取失败，失败分区不会保存默认值。</span>
          <button class="text-btn" :disabled="loading" @click="retryFailedSections">重试</button>
        </div>
        <div v-if="sectionStateFor(section) === 'error'" class="settings-error" role="alert">
          当前分区读取失败；请先重试成功后再保存，避免覆盖服务器上的原配置。
        </div>
        <section v-show="section === 'basic'" class="section" id="section-basic">
          <SectionHead title="基础配置" description="扫描路径和局域网访问相关选项"><SlidersHorizontal :size="19" /></SectionHead>
          <div class="setting-group">
            <div class="group-head"><strong>曲库路径</strong><span>管理源文件监听和正式曲库目录</span></div>
            <SettingRow id="library_watch_enabled" label="源目录自动扫描" hint="关闭后只在仪表盘手动扫描；开启后会监听源目录变更，可能阻止机械硬盘休眠"><Toggle v-model="form.library_watch_enabled" /></SettingRow>
            <SettingRow id="library_filename_metadata_preferred" label="规范文件名元数据优先" hint="四段式规范文件名（歌手-歌名-语种-曲风）元数据优先于音频标签"><Toggle v-model="form.library_filename_metadata_preferred" /></SettingRow>
            <SettingRow label="扫描源目录"><span class="readonly path-value">/source-music</span></SettingRow>
            <SettingRow label="KTV 曲库目录"><span class="readonly path-value">/music</span></SettingRow>
            <SettingRow label="歌手头像库目录" hint="本地头像自动识别与匹配路径"><span class="readonly path-value">/avatar-library (或 /data 任意子目录)</span></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>外部曲库音频默认</strong><span>只用于外部只读曲库中新建索引的文件；单曲设置优先</span></div>
            <SettingRow id="external_default_audio_layout" label="默认 AudioLayout" hint="DUAL_CHANNEL 默认 Original = LEFT、Accompaniment = RIGHT"><span class="select-control"><select v-model="form.external_default_audio_layout" class="input"><option value="NORMAL_STEREO">普通立体声</option><option value="DUAL_TRACK">双独立音轨</option><option value="DUAL_CHANNEL">单音轨左右声道</option></select><ChevronDown :size="15" aria-hidden="true" /></span></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>局域网访问</strong><span>控制电视端展示的手机点歌地址</span></div>
            <SettingRow id="display_address" label="二维码展示地址" hint="留空时使用当前访问地址"><input v-model="form.display_address" class="input" placeholder="192.168.1.10:8080" /></SettingRow>
            <SettingRow id="discovery_name" label="设备与房间名称" hint="局域网点歌端与电视端主动发现时显示的名称（1~32 字）"><input v-model="form.discovery_name" class="input" placeholder="家庭KTV" maxlength="32" /></SettingRow>
            <SettingRow id="discovery_enabled" label="局域网主动发现广播" hint="开启 UDP 局域网广播发现，方便局域网内电视端与手机自动发现当前设备"><Toggle v-model="form.discovery_enabled" /></SettingRow>
          </div>
        </section>

        <section v-show="section === 'ai'" class="section ai-section" id="section-ai">
          <SectionHead title="AI 模型" description="支持任意 OpenAI-compatible 服务，未配置时继续使用本地解析"><Bot :size="19" /><template #aside><span class="source-pill" :class="{ok: isAiConfigured(ai)}"><i></i>{{ isAiConfigured(ai) ? '服务可用' : '未配置' }}</span></template></SectionHead>
          <div class="ai-status"><div><span>配置来源</span><strong>{{ sourceLabel(ai.sources?.bulk_model) }}</strong></div><div><span>最近测试</span><strong>{{ ai.lastTestAt ? formatTime(ai.lastTestAt) : '尚未测试' }}</strong></div><div><span>JSON 模式</span><strong>{{ ai.jsonMode || 'AUTO' }}</strong></div></div>
          <div class="setting-group">
            <div class="group-head"><strong>服务连接</strong><span>兼容 Chat Completions 的服务地址与鉴权</span></div>
            <SettingRow id="ai_enabled" label="启用 AI" hint="AI 故障不会中断扫描、转码和入库"><Toggle v-model="aiForm.enabled" /></SettingRow>
            <SettingRow label="服务预设" hint="仅填充地址，所有字段仍可修改"><div class="presets"><button v-for="preset in presets" :key="preset.name" class="preset" @click="applyPreset(preset)">{{ preset.name }}</button></div></SettingRow>
            <SettingRow id="ai_base_url" label="API Base URL" hint="填写完整 API 前缀；Docker 部署使用局域网 AI 时需填写主机 IP 并设置 KTV_AI_ALLOW_PRIVATE_NETWORK=true"><input v-model="aiForm.baseUrl" class="input wide" placeholder="https://api.example.com/v1" /></SettingRow>
            <SettingRow id="ai_api_key" label="API Key" hint="留空保留已配置的 Key"><div class="key-control"><input v-model="aiForm.apiKey" class="input wide" type="password" placeholder="输入新的 API Key" /><div class="key-meta" v-if="ai.apiKeyConfigured"><span class="key-tail">已配置 · ****{{ ai.apiKeySuffix }}</span><button class="text-btn danger" @click="clearKey = !clearKey">{{ clearKey ? '取消清除' : '清除 Key' }}</button></div></div></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>任务模型</strong><span>分别承担批量分析和歧义复核</span></div>
            <SettingRow id="ai_bulk_model" label="批量模型 ID" hint="可填写任意兼容服务的模型名"><div class="model-control"><input v-model="aiForm.bulkModel" class="input wide" placeholder="例如 deepseek-chat / gpt-4o-mini" /><button class="btn ghost small" @click="loadModels('bulk')" :disabled="testing">获取模型</button></div></SettingRow>
            <SettingRow id="ai_reasoning_model" label="增强模型 ID" hint="留空时使用批量模型"><div class="model-control"><input v-model="aiForm.reasoningModel" class="input wide" placeholder="可选" /><button class="btn ghost small" @click="loadModels('reasoning')" :disabled="testing">获取模型</button></div></SettingRow>
            <div v-if="models.length" class="model-list"><span class="model-list-label">{{ modelTarget === 'reasoning' ? '增强模型候选' : '批量模型候选' }}</span><button v-for="model in models" :key="model" type="button" @click="chooseModel(model)">{{ model }}</button></div>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>高级设置</strong><span>输出格式、超时、阈值和任务并发</span></div>
            <SettingRow id="ai_allow_private_network" label="允许局域网私网模型" hint="放行 http:// 及局域网私网 IP（如 Ollama / LocalAI），防范公网未授权访问"><Toggle v-model="aiForm.allowPrivateNetwork" /></SettingRow>
            <SettingRow id="ai_json_mode" label="JSON 模式"><span class="select-control"><select v-model="aiForm.jsonMode" class="input"><option value="AUTO">自动检测</option><option value="FORCE">强制 response_format</option><option value="PROMPT_ONLY">仅提示词约束</option></select><ChevronDown :size="15" aria-hidden="true" /></span></SettingRow>
            <SettingRow id="ai_timeout" label="请求超时"><div class="unit-input"><input v-model.number="aiForm.timeoutSeconds" class="input short" type="number" min="5" max="600" /><span>秒</span></div></SettingRow>
            <SettingRow id="ai_threshold" label="自动应用阈值" hint="低于阈值的结果进入人工审核"><div class="thresholds"><label><span>身份</span><input v-model.number="aiForm.identityThreshold" class="input short" type="number" min="0" max="1" step="0.01" /></label><label><span>分类</span><input v-model.number="aiForm.classificationThreshold" class="input short" type="number" min="0" max="1" step="0.01" /></label></div></SettingRow>
            <SettingRow label="任务并发数"><div class="thresholds"><label><span>批量</span><input v-model.number="aiForm.bulkConcurrency" class="input short" type="number" min="1" max="10" /></label><label><span>增强</span><input v-model.number="aiForm.reasoningConcurrency" class="input short" type="number" min="1" max="5" /></label></div></SettingRow>
          </div>
          <div class="section-actions"><button class="btn" @click="testAi" :disabled="testing"><TestTube2 :size="15" />{{ testing ? '测试中…' : '测试连接与模型' }}</button><span v-if="testMessage" class="test-message">{{ testMessage }}</span></div>
        </section>

        <section v-show="section === 'metadata'" class="section" id="section-metadata">
          <SectionHead title="音乐元数据与头像刮削" description="为 KTV 曲库补全歌名、歌手、专辑、发行时间（不在线刮削歌曲封面）；歌手头像按本地优先 + 5 大音乐平台并行与 6 大网页图源兜底补全"><Music2 :size="19" /><template #aside><span class="source-pill" :class="{ok: musicForm.enabled && (musicForm.providers.length || musicForm.fallbackProviders.length)}"><i></i>{{ musicForm.enabled && (musicForm.providers.length || musicForm.fallbackProviders.length) ? '已启用' : '默认关闭' }}</span></template></SectionHead>
          <div class="setting-group">
            <div class="group-head"><strong>刮削来源</strong><span>音乐平台并行优先匹配高置信度肖像；未命中时按顺序触发网页/图库兜底源（海外源超时自动熔断）</span></div>
            <SettingRow id="music_sources_enabled" label="启用在线刮削"><Toggle v-model="musicForm.enabled" /></SettingRow>
            <SettingRow id="music_sources_providers" label="音乐平台（主源）" hint="网易云、QQ、酷狗支持歌曲文本与头像；酷我、iTunes 专用于歌手头像补全"><Checks v-model="musicForm.providers" :options="musicProviderOptions" /></SettingRow>
            <SettingRow id="music_sources_fallback_providers" label="网页 / 图库兜底源" hint="主源全部未命中后按序兜底；Bing / 百度图片覆盖冷门歌手，Deezer / 维基适合海外网络"><Checks v-model="musicForm.fallbackProviders" :options="fallbackProviderOptions" /></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>请求与限速（保守稳健并行）</strong><span>多平台之间最多 3 线程并行不阻塞，单平台严格串行防封禁；静态 CDN 头像下载走独立通道</span></div>
            <SettingRow id="music_sources_limit" label="每个平台搜索数量"><div class="unit-input"><input v-model.number="musicForm.resultLimit" class="input short" type="number" min="1" max="50" /><span>条</span></div></SettingRow>
            <SettingRow id="music_sources_timeout" label="请求超时"><div class="unit-input"><input v-model.number="musicForm.timeoutSeconds" class="input short" type="number" min="2" max="30" /><span>秒</span></div></SettingRow>
            <SettingRow id="music_sources_cache" label="搜索缓存"><div class="unit-input"><input v-model.number="musicForm.searchCacheHours" class="input short" type="number" min="1" max="168" /><span>小时</span></div></SettingRow>
            <SettingRow id="music_sources_threshold" label="自动写入阈值" hint="达到该置信度的歌曲文本元数据自动写入，低于阈值进入人工审核"><div class="unit-input"><input v-model.number="musicForm.autoApplyThreshold" class="input short" type="number" min="0.5" max="1" step="0.01" /><span>{{ Math.round(musicForm.autoApplyThreshold * 100) }}%</span></div></SettingRow>
            <SettingRow id="music_sources_concurrency" label="单平台并发上限" hint="保守稳健模式：后端按每平台 1 并发防封禁执行，跨平台最多 3 线程并行"><div class="unit-input"><input v-model.number="musicForm.concurrencyLimit" class="input short" type="number" min="1" max="4" /><span>个</span></div></SettingRow>
            <SettingRow id="music_sources_interval" label="同平台请求间隔" hint="后端安全下限为 1500 毫秒（推荐 2500 毫秒兼顾速度与防封）；静态 CDN 头像下载走独立通道"><div class="unit-input"><input v-model.number="musicForm.requestIntervalMs" class="input short" type="number" min="1500" max="30000" step="100" /><span>毫秒</span></div></SettingRow>
            <SettingRow id="music_sources_daily_limit" label="单平台每日请求上限" hint="各音乐平台每日最高请求次数（10 ~ 10000），达到上限后等待次日 UTC 零点自动重置"><div class="unit-input"><input v-model.number="musicForm.dailyLimit" class="input short" type="number" min="10" max="10000" /><span>次/天</span></div></SettingRow>
            <SettingRow id="music_sources_fallback_daily_limit" label="兜底图源每日总上限" hint="所有网页/图库兜底源共享的每日总触发次数上限（10 ~ 10000）"><div class="unit-input"><input v-model.number="musicForm.fallbackDailyLimit" class="input short" type="number" min="10" max="10000" /><span>次/天</span></div></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>音乐平台状态</strong><span>支持按平台查看今日请求配额、错误冷却并单独测试连接</span></div>
            <div v-for="item in musicStatus" :key="item.provider" class="provider-health">
              <span class="health-dot" :class="{ok:item.healthy}"></span>
              <div><strong>{{ item.displayName }}<em class="provider-role">{{ item.supportsSongMetadata === false ? '仅歌手头像' : '歌曲 + 头像' }}</em></strong><small v-if="isCooling(item)">请求冷却至 {{ formatTime(item.cooldownUntil) }}</small><small v-else-if="item.lastError">{{ item.lastError }}</small><small v-else-if="item.lastSuccessAt">最近成功 {{ formatTime(item.lastSuccessAt) }}</small><small v-else>尚未测试</small><small v-if="item.requestCount != null">今日外部请求 {{ item.requestCount }} / {{ item.dailyLimit || 3000 }}</small></div>
              <button class="btn ghost small" :disabled="testingMusic" @click="testMusic([item.provider])">测试连接</button>
            </div>
          </div>
          <div v-if="fallbackStatus.length" class="setting-group">
            <div class="group-head"><strong>网页 / 图库兜底源状态</strong><span>连续超时 3 次自动熔断 30 分钟，避免拖慢整体刮削队列</span></div>
            <div v-for="item in fallbackStatus" :key="item.provider" class="provider-health">
              <span class="health-dot" :class="{ok:item.healthy}"></span>
              <div><strong>{{ item.displayName }}<em v-if="item.overseas" class="provider-role overseas">海外/需代理</em></strong><small v-if="isCooling(item)">超时熔断至 {{ formatTime(item.cooldownUntil) }}</small><small v-else-if="item.lastError">{{ item.lastError }}</small><small v-else-if="item.lastSuccessAt">最近成功 {{ formatTime(item.lastSuccessAt) }}</small><small v-else>尚未触发或测试</small><small>累计请求 {{ item.requestCount || 0 }} 次 · 命中 {{ item.successCount || 0 }} 次（总配额 {{ item.totalDailyUsed || 0 }} / {{ item.dailyLimit || musicForm.fallbackDailyLimit }}）</small></div>
              <button class="btn ghost small" :disabled="testingMusic" @click="testFallback([item.provider])">测试连接</button>
            </div>
          </div>
          <div class="section-actions"><button class="btn" :disabled="testingMusic || !musicForm.providers.length" @click="testMusic(musicForm.providers)"><TestTube2 :size="15" />{{ testingMusic ? '测试中…' : '测试已选平台连通性' }}</button><button class="btn ghost" :disabled="testingMusic" @click="resetMusicCooldowns">重置冷却与熔断</button><span v-if="musicTestMessage" class="test-message">{{ musicTestMessage }}</span></div>
        </section>

        <section v-show="section === 'transcode'" class="section" id="section-transcode">
          <SectionHead title="入库与转码" description="管理直拷规则、转码输出与源文件清理"><Database :size="19" /></SectionHead>
          <div v-if="libraryMode !== 'MANAGED'" class="readonly-notice">{{ libraryMode === 'EXTERNAL_READ_ONLY' ? '当前使用外部只读曲库；入库、删除和转码设置不适用于该模式。' : '曲库模式尚未确认；为保护源文件，入库、删除和转码设置暂不可用。' }}</div>
          <template v-else>
          <div class="setting-group warning-group">
            <div class="group-head"><strong>源文件清理</strong><span>仅作用于管理员手动启动的转码任务</span></div>
            <SettingRow id="delete_source_after_transcode" label="转码成功后删除源文件" hint="默认关闭；完成入库与校验后才会逐首删除"><Toggle v-model="form.delete_source_after_transcode" /></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><div><strong>视频直拷条件</strong><span>同时满足容器、视频和音频编码时无需转码</span></div><button class="text-btn" :disabled="restoring || saving" @click="restoreTranscodeDefaults">{{ restoring ? '恢复中…' : '恢复默认' }}</button></div>
            <SettingRow label="容器白名单"><Checks v-model="form.direct_copy_containers" :options="containerOptions" /></SettingRow>
            <SettingRow label="视频编码白名单"><Checks v-model="form.direct_copy_video_codecs" :options="videoOptions" /></SettingRow>
            <SettingRow label="音频编码白名单"><Checks v-model="form.direct_copy_audio_codecs" :options="audioOptions" /></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>转码输出</strong><span>不满足直拷条件时使用以下输出格式</span></div>
            <SettingRow label="纯音频文件转码"><Toggle v-model="form.transcode_audio_only" /></SettingRow>
            <SettingRow label="输出容器"><span class="select-control"><select v-model="form.transcode_output_container" class="input"><option value="mkv">MKV</option><option value="mp4">MP4</option></select><ChevronDown :size="15" aria-hidden="true" /></span></SettingRow>
            <SettingRow label="输出视频编码"><span class="select-control"><select v-model="form.transcode_video_codec" class="input"><option value="h264">H.264</option><option value="hevc">H.265 / HEVC</option></select><ChevronDown :size="15" aria-hidden="true" /></span></SettingRow>
            <SettingRow label="输出音频编码"><span class="select-control"><select v-model="form.transcode_audio_codec" class="input"><option value="aac">AAC</option><option value="mp3">MP3</option><option value="opus">Opus</option></select><ChevronDown :size="15" aria-hidden="true" /></span></SettingRow>
            <SettingRow label="硬件加速" :hint="hardwareStatusText"><Toggle v-model="form.transcode_hardware_acceleration" /></SettingRow>
          </div>
          </template>
        </section>

        <section v-show="section === 'tv'" class="section" id="section-tv">
          <SectionHead title="TV 显示" description="待机页、视频画面和防烧屏设置"><Tv :size="19" /></SectionHead>
          <div class="setting-group">
            <div class="group-head"><strong>播放画面</strong><span>控制视频比例和播放页附加信息</span></div>
            <SettingRow id="tv_video_scale_mode" label="视频画面模式"><span class="select-control"><select v-model="form.tv_video_scale_mode" class="input"><option value="zoom">铺满（等比裁切）</option><option value="fit">原画（完整显示）</option><option value="fill">拉伸（充满屏幕）</option></select><ChevronDown :size="15" aria-hidden="true" /></span></SettingRow>
            <SettingRow label="播放页迷你二维码"><Toggle v-model="form.mini_qr" /></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>待机轮播</strong><span>设置无人播放时的歌曲内容和轮播节奏</span></div>
            <SettingRow label="待机热门轮播"><Toggle v-model="form.standby_carousel" /></SettingRow>
            <SettingRow id="standby_source" label="待机内容来源"><span class="select-control"><select v-model="form.standby_source" class="input"><option value="mixed">热门与新歌混合</option><option value="hot">热门歌曲</option><option value="new">最近入库</option><option value="custom">指定歌曲</option></select><ChevronDown :size="15" aria-hidden="true" /></span></SettingRow>
            <SettingRow v-if="form.standby_source === 'custom'" id="standby_song_ids" label="指定歌曲 ID" :hint="standbySongsHint"><input :value="(form.standby_song_ids || []).join(',')" class="input wide" @input="setStandbySongIds($event.target.value)" /></SettingRow>
            <SettingRow label="防烧屏微移"><Toggle v-model="form.anti_burn" /></SettingRow>
            <SettingRow label="轮播间隔"><div class="unit-input"><input v-model.number="form.standby_interval_sec" class="input short" type="number" min="3" max="60" /><span>秒</span></div></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>待机品牌</strong><span>欢迎语和 Logo 会显示在 TV 待机页</span></div>
            <SettingRow label="待机欢迎语"><input v-model="form.standby_welcome" class="input wide" /></SettingRow>
            <SettingRow label="欢迎语副标题"><textarea v-model="form.standby_subtitle" class="input wide" rows="2"></textarea></SettingRow>
            <SettingRow id="standby_logo" label="待机 Logo" :hint="form.standby_logo_configured ? '已配置自定义 Logo' : '使用默认 Logo'">
              <div class="logo-actions">
                <label class="upload-btn">上传图片<input type="file" accept="image/png,image/jpeg,image/webp" @change="uploadStandbyLogo" /></label>
                <button v-if="form.standby_logo_configured" type="button" class="btn ghost small" :disabled="resettingLogo" @click="resetStandbyLogo">
                  {{ resettingLogo ? '恢复中…' : '恢复默认' }}
                </button>
              </div>
            </SettingRow>
          </div>
        </section>

        <section v-show="section === 'maintenance'" class="section" id="section-maintenance">
          <SectionHead title="数据维护" description="存量曲库修复、心愿和系统信息"><Wrench :size="19" /></SectionHead>
          <div class="setting-group">
            <div class="group-head"><strong>曲库维护</strong><span>修复元数据并处理待办内容</span></div>
            <SettingRow label="存量曲库修复" hint="修复歌名、歌手、语种、演唱形式、年代和主题"><router-link class="btn ghost small" :to="{name:'admin-ktv-library'}">前往 KTV 曲库</router-link></SettingRow>
            <SettingRow label="用户心愿单" hint="来自手机点歌端的缺歌反馈">
              <div class="wish-row-actions">
                <span class="metric-value">{{ wishes.length }}<small>条</small></span>
                <button type="button" class="btn ghost small" @click="openWishesModal">查看详情 / 导出</button>
              </div>
            </SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>系统信息</strong><span>当前部署版本</span></div>
            <SettingRow label="应用版本"><span class="readonly">{{ releaseLabel(releaseInfo) }}</span></SettingRow>
            <SettingRow label="使用范围"><span class="readonly">家庭局域网自用</span></SettingRow>
            <SettingRow label="系统诊断包" hint="一键下载脱敏运行日志与挂载诊断包"><button type="button" class="btn ghost small" :disabled="downloadingDiag" @click="downloadDiag">{{ downloadingDiag ? '打包中…' : '下载诊断日志包' }}</button></SettingRow>
          </div>
          <div class="setting-group">
            <div class="group-head"><strong>运行状态透视</strong><span>Docker 容器内存资源与曲库存储保护</span></div>
            <SettingRow label="JVM 堆内存看板" hint="服务端最大分配内存 2048 MB，保障海量曲库流畅常驻">
              <div class="memory-board" v-if="memoryDiag">
                <div class="memory-bar-wrap">
                  <div class="memory-bar-fill" :style="{ width: memoryUsedPercent + '%' }" :class="{ warning: memoryUsedPercent > 80 }"></div>
                </div>
                <div class="memory-meta">
                  <span>已用 <strong>{{ formatBytes(memoryDiag.heapUsedBytes) }}</strong> / 分配 {{ formatBytes(memoryDiag.heapCommittedBytes) }} (上限 {{ formatBytes(memoryDiag.heapMaxBytes) }})</span>
                  <span class="memory-percent">{{ memoryUsedPercent }}%</span>
                </div>
              </div>
              <span v-else class="readonly">正在读取…</span>
            </SettingRow>
            <SettingRow label="曲库存储保护" hint="NAS 源曲库严格只读挂载与老旧格式内存实时转码（pipe:1），绝不写磁盘缓存">
              <span v-if="libraryMode === 'EXTERNAL_READ_ONLY'" class="readonly status-badge ok">外部曲库只读保护生效中 (EXTERNAL_READ_ONLY) · 0 磁盘缓存红线</span>
              <span v-else-if="libraryMode === 'MANAGED'" class="readonly status-badge ok">本地曲库托管运行中 (MANAGED) · 0 磁盘缓存红线</span>
              <span v-else class="readonly status-badge ok">0 磁盘缓存红线生效 · 内存管道实时流</span>
            </SettingRow>
          </div>
        </section>
        </div>
      </div>
      <div v-if="dirty" class="save-bar"><span><AlertCircle :size="16" />有未保存的修改</span><button class="btn ghost" :disabled="saving || restoring" @click="resetChanges"><RotateCcw :size="14" />放弃修改</button><button class="btn" :disabled="saving || restoring" @click="saveAll"><Save :size="14" />{{ saving ? '保存中…' : '保存设置' }}</button></div>
    </div>
    <div v-if="wishesModalOpen" class="mask" @click.self="wishesModalOpen = false"><div class="modal wish-modal">
      <div class="match-head">
        <div><h2>缺歌心愿单</h2><p>共 {{ wishes.length }} 条用户反馈记录</p></div>
        <div class="wish-head-actions">
          <button type="button" class="btn ghost small" :disabled="exportingWishes || !wishes.length" @click="exportWishesCsv"><Download :size="14" />{{ exportingWishes ? '导出中…' : '导出 CSV' }}</button>
          <button type="button" class="icon-button" title="关闭" @click="wishesModalOpen = false"><X :size="17" /></button>
        </div>
      </div>
      <div class="wish-list">
        <div v-for="w in wishes" :key="w.id" class="wish-item">
          <div class="wish-content">
            <strong>{{ w.keyword }}</strong>
            <small>提交时间：{{ formatTime(w.createdAt) }} · 用户 ID: {{ w.createdBy || '游客' }}</small>
          </div>
          <button type="button" class="link danger-text" title="删除记录" @click="deleteWish(w)"><Trash2 :size="14" />删除</button>
        </div>
        <div v-if="!wishes.length" class="empty">暂无心愿记录</div>
      </div>
    </div></div>
  </AdminLayout>
</template>

<script setup>
import { computed, h, onBeforeUnmount, onMounted, reactive, ref, watch, nextTick } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import {
  AlertCircle, Bot, ChevronDown, ChevronRight, Database, Download, RotateCcw, Save, Search,
  SlidersHorizontal, TestTube2, Trash2, Tv, Wrench, Music2, X
} from 'lucide-vue-next'
import api from '../../api/client'
import AdminLayout from './AdminLayout.vue'
import { alertDialog, confirmDialog } from '../../composables/useDialog'
import { canonicalizeSettings, loadSettingsSections, releaseLabel, runSettingsAction, saveDirtySections, editableSettingsPayload, isAiConfigured, normalizeStandbySongIds, exceedsStandbySongLimit, describeSaveFailures, MAX_STANDBY_SONGS, TRANSCODE_SETTING_KEYS, mergeSettingsSection, canStartSettingsSave, failedSettingsSections, reconcileSettingsDraft } from './settingsState'

const route = useRoute(); const router = useRouter()
const categories = [
  { key: 'basic', label: '基础配置', description: '路径与访问', icon: SlidersHorizontal },
  { key: 'ai', label: 'AI 模型', description: '服务与能力', icon: Bot },
  { key: 'metadata', label: '音乐元数据', description: '在线平台与缓存', icon: Music2 },
  { key: 'transcode', label: '入库与转码', description: '格式与源文件', icon: Database },
  { key: 'tv', label: 'TV 显示', description: '待机与播放', icon: Tv },
  { key: 'maintenance', label: '数据维护', description: '修复与清理', icon: Wrench }
]
const search = ref(''); const section = ref(route.query.section && categories.some(x => x.key === route.query.section) ? route.query.section : 'basic')
const form = reactive({ library_watch_enabled:false, library_filename_metadata_preferred:false, discovery_enabled:true, discovery_name:'家庭KTV', display_address:'', external_default_audio_layout:'NORMAL_STEREO', delete_source_after_transcode:false, tv_video_scale_mode:'zoom', standby_carousel:true, standby_source:'mixed', standby_song_ids:[], standby_logo_configured:false, anti_burn:true, mini_qr:true, standby_welcome:'今晚开唱', standby_subtitle:'手机点歌，电视欢唱\n一家人的客厅 KTV', standby_interval_sec:8, direct_copy_containers:['mp4','m4v','mkv'], direct_copy_video_codecs:['h264','hevc'], direct_copy_audio_codecs:['aac','mp3'], transcode_audio_only:false, transcode_output_container:'mkv', transcode_video_codec:'h264', transcode_audio_codec:'aac', transcode_hardware_acceleration:false })
const ai = reactive({ enabled:false, apiKeyConfigured:false, apiKeySuffix:null, sources:{}, capabilities:{}, lastTestAt:null })
const aiForm = reactive({ enabled:false, baseUrl:'', apiKey:'', bulkModel:'', reasoningModel:'', timeoutSeconds:60, identityThreshold:.97, classificationThreshold:.92, jsonMode:'AUTO', bulkConcurrency:2, reasoningConcurrency:1, allowPrivateNetwork:false })
const musicForm = reactive({enabled:false,providers:[],fallbackProviders:[],resultLimit:20,timeoutSeconds:5,searchCacheHours:6,concurrencyLimit:1,requestIntervalMs:2500,autoApplyThreshold:.95,dailyLimit:3000,fallbackDailyLimit:2000})
const memoryDiag = ref(null)
const memoryUsedPercent = computed(() => {
  if (!memoryDiag.value || !memoryDiag.value.heapMaxBytes) return 0
  return Math.min(100, Math.round((memoryDiag.value.heapUsedBytes / memoryDiag.value.heapMaxBytes) * 100))
})
function formatBytes(bytes) {
  if (!bytes || bytes <= 0) return '0 MB'
  const mb = Math.round(bytes / (1024 * 1024))
  if (mb >= 1024) return (mb / 1024).toFixed(1) + ' GB'
  return mb + ' MB'
}
const musicStatus = ref([]); const fallbackStatus = ref([]); const musicProviderOptions=[{value:'NETEASE',label:'网易云音乐'},{value:'QQ',label:'QQ 音乐'},{value:'KUGOU',label:'酷狗音乐'},{value:'KUWO',label:'酷我音乐'},{value:'ITUNES',label:'iTunes / Apple Music'}]; const fallbackProviderOptions=[{value:'BAIDU_BAIKE',label:'百度百科'},{value:'BING_IMAGES',label:'Bing 图片'},{value:'BAIDU_IMAGES',label:'百度图片'},{value:'DEEZER',label:'Deezer (海外)'},{value:'WIKIPEDIA_ZH',label:'中文维基 (海外)'},{value:'WIKIPEDIA_EN',label:'英文维基 (海外)'}]
const original = ref(''); const aiOriginal = ref(''); const musicOriginal = ref(''); const dirty = ref(false); const loading = ref(true); const saving=ref(false); const testing = ref(false); const testingMusic=ref(false); const restoring=ref(false); const testMessage = ref(''); const musicTestMessage=ref(''); const models = ref([]); const modelTarget = ref('bulk'); const wishes = ref([]); const clearKey = ref(false)
const hardware = reactive({ available:false, reason:'尚未检测' })
const releaseInfo = reactive({ version:'' })
const libraryMode = ref(null)
const sectionState = reactive({ general: 'loading', ai: 'loading', music: 'loading' })
const sectionErrors = reactive({})
const presets = [{name:'DeepSeek',baseUrl:'https://api.deepseek.com/v1'},{name:'OpenAI',baseUrl:'https://api.openai.com/v1'},{name:'Ollama / 本地模型',baseUrl:''},{name:'自定义',baseUrl:''}]
const containerOptions=['mp4','m4v','mkv','mov','ts','m2ts','mts','mpg','mpeg','vob','avi','webm','wmv','asf','flv','f4v','3gp','3g2','rm','rmvb'].map(value=>({value,label:value.toUpperCase()}))
const videoOptions=['h264','hevc','mpeg2video','mpeg4','vp8','vp9','av1','vc1','wmv3','wmv2','theora','prores','dnxhd','mjpeg','dvvideo','h263','rawvideo'].map(value=>({value,label:value.toUpperCase()}))
const audioOptions=['aac','mp3','mp2','ac3','eac3','dts','truehd','flac','alac','opus','vorbis','ape','wmav1','wmav2','pcm_s16le','pcm_s24le','pcm_s32le','pcm_f32le'].map(value=>({value,label:value.toUpperCase()}))
const SectionHead = { props:['title','description'], setup(props,{slots}) { return () => h('div',{class:'section-head'},[h('div',{class:'section-heading'},[h('span',{class:'section-icon'},slots.default?.()),h('div',[h('h2',props.title),h('p',props.description)])]),slots.aside?h('div',{class:'section-aside'},slots.aside()):null]) } }
const SettingRow = { props:['id','label','hint'], setup(props,{slots}) { return () => h('div',{id:props.id,class:'setting-row'},[h('div',{class:'setting-label'},[h('strong',props.label),props.hint?h('small',props.hint):null]),h('div',{class:'setting-value'},slots.default?.())]) } }
const Toggle = { props:['modelValue'], emits:['update:modelValue'], setup(props,{emit}) { return () => h('button',{type:'button',class:['switch',props.modelValue?'on':''],onClick:()=>emit('update:modelValue',!props.modelValue),'aria-label':props.modelValue?'已开启':'已关闭'},[h('span')]) } }
const Checks = { props:['modelValue','options'], emits:['update:modelValue'], setup(props,{emit}) { const toggle=item=>emit('update:modelValue',props.modelValue.includes(item.value)?props.modelValue.filter(v=>v!==item.value):[...props.modelValue,item.value]); return () => h('div',{class:'checks'},props.options.map(item=>{const selected=props.modelValue.includes(item.value);return h('button',{type:'button',key:item.value,class:['check-chip',selected?'selected':''],onClick:()=>toggle(item),'aria-pressed':selected},[h('span',{class:'check-mark'},selected?'✓':''),item.label])})) } }
const searchCatalog = {
  basic: [
    { key:'library_watch_enabled', label:'源目录自动扫描', keywords:'监听 扫描 文件' },
    { key:'library_filename_metadata_preferred', label:'规范文件名元数据优先', keywords:'四段式 歌手 歌名 语种 曲风 规范' },
    { key:'discovery_name', label:'设备与房间名称', keywords:'房间名 主动发现 设备名 电视' },
    { key:'discovery_enabled', label:'局域网主动发现广播', keywords:'广播 UDP 发现 局域网' },
    { key:'display_address', label:'二维码展示地址', keywords:'局域网 手机 点歌 IP' },
    { key:'external_default_audio_layout', label:'外部曲库默认 AudioLayout', keywords:'NAS 外部 只读 原唱 伴唱 声道 音轨' }
  ],
  ai: [
    { key:'ai_enabled', label:'启用 AI', keywords:'模型 智能识别' },
    { key:'ai_base_url', label:'API Base URL', keywords:'接口 地址 OpenAI compatible' },
    { key:'ai_api_key', label:'API Key', keywords:'密钥 鉴权 token' },
    { key:'ai_bulk_model', label:'批量模型 ID', keywords:'模型列表 批量' },
    { key:'ai_reasoning_model', label:'增强模型 ID', keywords:'推理 复核 歧义' },
    { key:'ai_allow_private_network', label:'允许局域网私网模型', keywords:'私网 本地模型 内网 ollama localai' },
    { key:'ai_json_mode', label:'JSON 模式', keywords:'response format 输出' },
    { key:'ai_timeout', label:'请求超时', keywords:'秒 timeout' },
    { key:'ai_threshold', label:'自动应用阈值', keywords:'置信度 审核 并发' }
  ],
  metadata: [
    { key:'music_sources_enabled', label:'启用在线刮削', keywords:'KTV 曲库 标签 聚合 头像' },
    { key:'music_sources_providers', label:'音乐平台（主源）', keywords:'网易云 QQ 酷狗 酷我 iTunes 多选' },
    { key:'music_sources_fallback_providers', label:'网页 / 图库兜底源', keywords:'百度百科 Bing 百度图片 Deezer 维基 兜底' },
    { key:'music_sources_limit', label:'每个平台搜索数量', keywords:'结果 条数 limit' },
    { key:'music_sources_timeout', label:'请求超时', keywords:'平台 timeout 秒' },
    { key:'music_sources_cache', label:'搜索缓存', keywords:'小时 缓存 刷新' },
    { key:'music_sources_threshold', label:'自动写入阈值', keywords:'置信度 自动应用 人工审核' },
    { key:'music_sources_concurrency', label:'单平台并发上限', keywords:'限流 并发 速度' },
    { key:'music_sources_interval', label:'同平台请求间隔', keywords:'限速 频率 毫秒' },
    { key:'music_sources_daily_limit', label:'单平台每日请求上限', keywords:'限额 每日 上限 配额 次数' },
    { key:'music_sources_fallback_daily_limit', label:'兜底图源每日总上限', keywords:'兜底 配额 每日 上限' }
  ],
  transcode: [
    { key:'delete_source_after_transcode', label:'转码成功后删除源文件', keywords:'删源 清理 自动删除' },
    { key:'section-transcode', label:'视频直拷与转码输出', keywords:'容器 编码 白名单 硬件加速' }
  ],
  tv: [
    { key:'tv_video_scale_mode', label:'视频画面模式', keywords:'比例 铺满 原画 拉伸' },
    { key:'standby_source', label:'待机内容来源', keywords:'热门 新歌 轮播' },
    { key:'standby_song_ids', label:'指定待机歌曲', keywords:'歌曲 ID' },
    { key:'standby_logo', label:'待机 Logo', keywords:'品牌 上传图片 欢迎语' }
  ],
  maintenance: [{ key:'section-maintenance', label:'存量曲库修复', keywords:'歌名 歌手 语种 心愿 数据维护' }]
}
const searchItems = computed(() => categories.flatMap(c => (searchCatalog[c.key] || []).map(item => ({...item,category:c.label,section:c.key,description:c.description}))))
const searchResults = computed(() => { const q=search.value.trim().toLowerCase(); return q?searchItems.value.filter(x=>(x.label+' '+x.description+' '+x.key+' '+x.keywords).toLowerCase().includes(q)):[] })
const hardwareStatusText = computed(() => hardware.available ? '硬件编码可用' : (hardware.reason || '未检测到硬件编码器'))
function snapshot(v){ return JSON.stringify(v) }
const generalDirty = computed(() => snapshot(form) !== original.value)
const aiDirty = computed(() => snapshot(aiForm) !== aiOriginal.value)
const musicDirty = computed(() => snapshot(musicForm) !== musicOriginal.value)
const hasLoadErrors = computed(() => Object.values(sectionState).some(value => value === 'error'))
function sectionStateFor(value) { return value === 'ai' ? sectionState.ai : value === 'metadata' ? sectionState.music : sectionState.general }
function resetLoadState(names = Object.keys(sectionState)) { for (const name of names) { sectionState[name] = 'loading'; delete sectionErrors[name] } }
function selectSection(value){ section.value=value; router.replace({query:{...route.query,section:value}}) }
function jump(item){ selectSection(item.section); nextTick(()=>document.getElementById(item.key)?.scrollIntoView({behavior:'smooth',block:'center'})) }
function sourceLabel(value){ return value==='DATABASE'?'管理后台':value==='ENVIRONMENT'?'环境变量':value==='NONE'?'未配置':'默认值' }
function formatTime(value){ return value ? new Date(value).toLocaleString('zh-CN',{hour12:false}) : '—' }
function isCooling(item){ return Boolean(item?.cooldownUntil && Date.parse(item.cooldownUntil) > Date.now()) }
function applyPreset(p){ if(p.baseUrl) aiForm.baseUrl=p.baseUrl }
async function load(failedOnly=false){
  const loaders={
    general: () => api.adminGetSettings(),
    ai: () => api.adminAiConfig(),
    music: () => api.adminMusicSourceConfig(),
    hardware: () => api.adminTranscodeHardware(),
    wishes: () => api.adminWishes(),
    mode: () => api.adminSourceLibrary({page:0,size:1}),
    release: () => api.releaseInfo(),
    memory: () => api.adminMemoryDiagnostics().catch(() => null)
  }
  const names=failedOnly?failedSettingsSections(sectionState):Object.keys(loaders)
  if(!names.length)return
  loading.value=true
  resetLoadState(failedOnly?names:Object.keys(sectionState))
  const selectedLoaders=Object.fromEntries(names.map(name=>[name,loaders[name]]))
  const result = await loadSettingsSections(selectedLoaders)
  for(const name of Object.keys(sectionState)) if(result.states[name]) sectionState[name]=result.states[name]
  Object.assign(sectionErrors, result.errors)
  const settings = result.values.general
  const config = result.values.ai
  const music = result.values.music
  if (settings) {
    const incoming={...form,...canonicalizeSettings(settings)}
    const merged=reconcileSettingsDraft(form,original.value,incoming)
    Object.assign(form,merged.value)
    original.value=snapshot(merged.baseline)
  }
  if (config) {
    Object.assign(ai, config)
    const incoming={ enabled:config.enabled, baseUrl:config.baseUrl, apiKey:'', bulkModel:config.bulkModel, reasoningModel:config.reasoningModel, timeoutSeconds:config.timeoutSeconds, identityThreshold:config.identityThreshold, classificationThreshold:config.classificationThreshold, jsonMode:config.jsonMode||'AUTO', bulkConcurrency:config.bulkConcurrency||2, reasoningConcurrency:config.reasoningConcurrency||1, allowPrivateNetwork:Boolean(config.allowPrivateNetwork) }
    const merged=reconcileSettingsDraft(aiForm,aiOriginal.value,incoming)
    Object.assign(aiForm,merged.value)
    aiOriginal.value=snapshot(merged.baseline)
  }
  if (music) {
    const incoming={ enabled:music.enabled||false, providers:music.providers||[], fallbackProviders:music.fallbackProviders||[], resultLimit:music.resultLimit||20, timeoutSeconds:music.timeoutSeconds||5, searchCacheHours:music.searchCacheHours||6, concurrencyLimit:music.concurrencyLimit||1, requestIntervalMs:music.requestIntervalMs||2500, autoApplyThreshold:music.autoApplyThreshold??.95, dailyLimit:music.dailyLimit||3000, fallbackDailyLimit:music.fallbackDailyLimit||2000 }
    const merged=reconcileSettingsDraft(musicForm,musicOriginal.value,incoming)
    Object.assign(musicForm,merged.value)
    musicOriginal.value=snapshot(merged.baseline)
    musicStatus.value=music.providerStatus||[]
    fallbackStatus.value=music.fallbackStatus||[]
  }
  if (result.values.hardware) Object.assign(hardware, result.values.hardware)
  if (result.values.wishes) wishes.value=result.values.wishes
  if (result.values.mode) libraryMode.value=result.values.mode.libraryMode||null
  if (result.values.release) Object.assign(releaseInfo,result.values.release)
  if (result.values.memory) memoryDiag.value=result.values.memory
  if (!original.value) original.value=snapshot(form)
  if (!aiOriginal.value) aiOriginal.value=snapshot(aiForm)
  if (!musicOriginal.value) musicOriginal.value=snapshot(musicForm)
  loading.value=false
}
async function retryFailedSections(){await load(true)}
let formDirty = false
let aiFormDirty = false
let musicFormDirty = false
function syncCombinedDirty() {
  dirty.value = formDirty || aiFormDirty || musicFormDirty
}
watch(form, () => {
  if (loading.value) return
  formDirty = snapshot(form) !== original.value
  syncCombinedDirty()
}, { deep: true })
watch(aiForm, () => {
  if (loading.value) return
  aiFormDirty = snapshot(aiForm) !== aiOriginal.value
  syncCombinedDirty()
}, { deep: true })
watch(musicForm, () => {
  if (loading.value) return
  musicFormDirty = snapshot(musicForm) !== musicOriginal.value
  syncCombinedDirty()
}, { deep: true })
async function saveAll(){
  if(!canStartSettingsSave(saving.value) || restoring.value)return
  if(standbySongsTruncated.value){await alertDialog(standbySongsHint.value,{title:'待机歌曲数量超限',tone:'warning'});return}
  saving.value=true
  const initial={general:snapshot(form),ai:snapshot(aiForm),music:snapshot(musicForm)}
  const initialClearKey=clearKey.value
  let result
  try{
    result=await saveDirtySections([
      {name:'基础设置',dirty:generalDirty.value,state:sectionState.general,save:async()=>{
        const updated=await api.adminPutSettings(editableSettingsPayload(JSON.parse(initial.general)))
        if(snapshot(form)===initial.general)Object.assign(form,canonicalizeSettings(updated))
        return updated
      }},
      {name:'AI 设置',dirty:aiDirty.value,state:sectionState.ai,save:async()=>{
        const initialForm=JSON.parse(initial.ai)
        const config=await api.adminAiPutConfig({...initialForm,apiKey:initialForm.apiKey||null,clearApiKey:initialClearKey})
        if(snapshot(aiForm)===initial.ai && clearKey.value===initialClearKey){Object.assign(ai,config);aiForm.apiKey='';clearKey.value=false}
        return config
      }},
      {name:'音乐元数据设置',dirty:musicDirty.value,state:sectionState.music,save:async()=>{
        const music=await api.adminPutMusicSourceConfig({...JSON.parse(initial.music)})
        if(snapshot(musicForm)===initial.music){Object.assign(musicForm,{enabled:music.enabled,providers:music.providers,fallbackProviders:music.fallbackProviders||[],resultLimit:music.resultLimit,timeoutSeconds:music.timeoutSeconds,searchCacheHours:music.searchCacheHours,concurrencyLimit:music.concurrencyLimit,requestIntervalMs:music.requestIntervalMs,autoApplyThreshold:music.autoApplyThreshold,dailyLimit:music.dailyLimit||3000,fallbackDailyLimit:music.fallbackDailyLimit||2000});musicStatus.value=music.providerStatus||[];fallbackStatus.value=music.fallbackStatus||[]}
        return music
      }}
    ])
    for(const item of result.successes){
      if(item.name==='基础设置' && snapshot(form)===initial.general)original.value=snapshot(form)
      if(item.name==='AI 设置' && snapshot(aiForm)===initial.ai)aiOriginal.value=snapshot(aiForm)
      if(item.name==='音乐元数据设置' && snapshot(musicForm)===initial.music)musicOriginal.value=snapshot(musicForm)
    }
    dirty.value=generalDirty.value||aiDirty.value||musicDirty.value
    if(result.failures.length){const saved=result.successes.map(item=>item.name).join('、')||'无';const failed=describeSaveFailures(result.failures);await alertDialog(`已保存：${saved}。保存失败：${failed}。失败部分仍保留为未保存状态。`,{title:'设置保存不完整',tone:'warning'})}
  }finally{saving.value=false}
}
function resetChanges(){ Object.assign(form,JSON.parse(original.value)); Object.assign(aiForm,JSON.parse(aiOriginal.value)); Object.assign(musicForm,JSON.parse(musicOriginal.value)); dirty.value=false }
function chooseModel(model){ if(modelTarget.value==='reasoning') aiForm.reasoningModel=model; else aiForm.bulkModel=model }
async function loadModels(target='bulk'){ modelTarget.value=target; try { models.value=(await api.adminAiModels()).models||[] } catch(e){ await alertDialog(e.message||'模型列表获取失败') } }
async function testAi(){ testing.value=true; try { const result=await api.adminAiTestConfig(); testMessage.value=`连接成功，已检测 ${Object.keys(result.testedModels||{}).length} 个模型`; Object.assign(ai,await api.adminAiConfig()) } catch(e){ testMessage.value=e.message||'连接测试失败' } finally { testing.value=false } }
async function testMusic(providers){testingMusic.value=true;try{const result=await api.adminTestMusicSources(providers);musicStatus.value=result.providerStatus||musicStatus.value;const success=(result.results||[]).filter(item=>item.healthy).length;const total=(result.results||[]).length;const failed=(result.results||[]).filter(item=>!item.healthy&&item.error);if(failed.length>0){const details=failed.map(item=>`${item.displayName||item.provider}: ${item.error}`).join('；');musicTestMessage.value=`${success}/${total} 个平台连接成功（${details}）`}else{musicTestMessage.value=`${success}/${total} 个平台连接成功`}}catch(e){musicTestMessage.value=e.message||'平台连接测试失败'}finally{testingMusic.value=false}}
async function testFallback(providers){testingMusic.value=true;try{const result=await api.adminTestFallbackSources?.(providers);fallbackStatus.value=result?.fallbackStatus||fallbackStatus.value;const success=(result?.results||[]).filter(item=>item.healthy).length;const total=(result?.results||[]).length;const failed=(result?.results||[]).filter(item=>!item.healthy&&item.error);if(failed.length>0){const details=failed.map(item=>`${item.displayName||item.provider}: ${item.error}`).join('；');musicTestMessage.value=`兜底源测试 ${success}/${total} 通过（${details}）`}else{musicTestMessage.value=`兜底源测试 ${success}/${total} 通过`}}catch(e){musicTestMessage.value=e.message||'兜底图源测试失败'}finally{testingMusic.value=false}}
async function resetMusicCooldowns(){testingMusic.value=true;try{const result=await api.adminResetMusicSourceCooldowns?.();musicStatus.value=result?.providerStatus||musicStatus.value;fallbackStatus.value=result?.fallbackStatus||fallbackStatus.value;musicTestMessage.value='已清除平台冷却与兜底熔断并重新唤醒队列'}catch(e){musicTestMessage.value=e.message||'重置冷却失败'}finally{testingMusic.value=false}}
async function restoreTranscodeDefaults(){
  if(saving.value)return
  if(!await confirmDialog('恢复转码默认规则？',{title:'恢复默认'}))return
  restoring.value=true
  try{
    const result=await runSettingsAction(()=>api.adminResetTranscodeDefaults())
    if(result.ok) {
      const settings=canonicalizeSettings(result.value)
      Object.assign(form, mergeSettingsSection(form, settings, TRANSCODE_SETTING_KEYS))
      const baseline=original.value ? JSON.parse(original.value) : {}
      original.value=JSON.stringify(mergeSettingsSection(baseline, form, TRANSCODE_SETTING_KEYS))
    }
    else await alertDialog(result.error?.message||'恢复默认设置失败')
  }finally{restoring.value=false}
}
const standbySongsTruncated = ref(false)
const standbySongsHint = computed(() => standbySongsTruncated.value
  ? `已超过上限，仅保留前 ${MAX_STANDBY_SONGS} 首（后端最多接受 ${MAX_STANDBY_SONGS} 首）`
  : `用逗号分隔多个歌曲 ID，最多 ${MAX_STANDBY_SONGS} 首`)
function setStandbySongIds(value){ standbySongsTruncated.value=exceedsStandbySongLimit(value); form.standby_song_ids=normalizeStandbySongIds(value) }
const resettingLogo = ref(false)
async function uploadStandbyLogo(event){ const file=event.target.files?.[0]; if(!file)return; try{const uploaded=await api.adminUploadStandbyLogo(file); const baseline=original.value?JSON.parse(original.value):{...form}; const configured=Boolean(uploaded?.logoUrl); form.standby_logo_configured=configured; baseline.standby_logo_configured=configured; original.value=snapshot(baseline)}catch(e){await alertDialog(e.message||'Logo 上传失败')}finally{event.target.value=''} }
async function resetStandbyLogo(){
  if(!await confirmDialog('确定清除自定义待机 Logo 并恢复为默认系统 Logo？', { title: '恢复默认 Logo' })) return
  resettingLogo.value = true
  try {
    await api.adminResetStandbyLogo()
    form.standby_logo_configured = false
    const baseline = original.value ? JSON.parse(original.value) : { ...form }
    baseline.standby_logo_configured = false
    original.value = snapshot(baseline)
  } catch(e) {
    await alertDialog(e.message || '恢复默认 Logo 失败')
  } finally {
    resettingLogo.value = false
  }
}

const wishesModalOpen = ref(false)
const exportingWishes = ref(false)
const downloadingDiag = ref(false)

function openWishesModal() {
  wishesModalOpen.value = true
}

async function deleteWish(w) {
  if (!await confirmDialog(`确定删除心愿记录“${w.keyword}”？`, { title: '删除心愿', tone: 'warning' })) return
  try {
    await api.adminDeleteWish(w.id)
    wishes.value = wishes.value.filter(item => item.id !== w.id)
  } catch (err) {
    await alertDialog(err.message || '删除失败')
  }
}

async function exportWishesCsv() {
  if (exportingWishes.value) return
  exportingWishes.value = true
  try {
    const blob = await api.adminExportWishesCsv()
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = 'ktv-wishes.csv'
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
  } catch (err) {
    await alertDialog(err.message || '导出失败')
  } finally {
    exportingWishes.value = false
  }
}

async function downloadDiag() {
  if (downloadingDiag.value) return
  downloadingDiag.value = true
  try {
    const blob = await api.adminDownloadDiagnostics()
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = 'home-ktv-diagnostics.zip'
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
  } catch (err) {
    await alertDialog(err.message || '下载诊断包失败')
  } finally {
    downloadingDiag.value = false
  }
}

onMounted(load)
function beforeUnload(e){ if(dirty.value){e.preventDefault();e.returnValue=''} }
onMounted(()=>window.addEventListener('beforeunload',beforeUnload)); onBeforeUnmount(()=>window.removeEventListener('beforeunload',beforeUnload))
onBeforeRouteLeave(async()=>{ if(!dirty.value)return true; return await confirmDialog('有未保存的设置，确定离开吗？',{title:'未保存修改',tone:'warning'}) })
</script>

<style scoped>
.settings-page{width:100%;padding-bottom:84px;color:#172033}
.page-head{display:flex;align-items:flex-end;justify-content:space-between;gap:24px;margin-bottom:20px}
.page-head h1{font-size:24px;line-height:1.25;color:#172033}
.page-head p{margin-top:6px;color:#64748b;font-size:13px;line-height:1.5}
.page-context{flex:none;margin-bottom:1px;padding:6px 11px;border:1px solid #dbe3ee;border-radius:6px;background:#fff;color:#64748b;font-size:12px}
.settings-shell{display:grid;grid-template-columns:260px minmax(0,1fr);gap:20px;align-items:start}
.settings-nav{position:sticky;top:18px;min-width:0;padding:12px;background:#fff;border:1px solid #dfe6ef;border-radius:8px;box-shadow:0 1px 2px rgba(15,23,42,.03)}
.search-wrap{position:relative}
.search-wrap>svg{position:absolute;left:11px;top:50%;transform:translateY(-50%);color:#94a3b8;pointer-events:none}
.search{width:100%;height:38px;padding:0 10px 0 34px;border:1px solid #cbd5e1;border-radius:6px;background:#fff;color:#172033;font-size:13px}
.search:focus,.input:focus{border-color:#60a5fa;box-shadow:0 0 0 3px rgba(37,99,235,.1);outline:0}
.category-nav,.search-results{display:flex;flex-direction:column;gap:4px;margin-top:10px}
.category-button{display:grid;grid-template-columns:34px minmax(0,1fr) 16px;align-items:center;gap:10px;width:100%;min-height:60px;padding:9px;border:1px solid transparent;border-radius:6px;text-align:left;color:#475569}
.category-button:hover,.search-results button:hover{background:#f8fafc;color:#1e293b}
.category-button.active{border-color:#bfdbfe;background:#eff6ff;color:#1d4ed8}
.category-icon{display:grid;place-items:center;width:34px;height:34px;border-radius:6px;background:#f1f5f9;color:#64748b}
.category-button.active .category-icon{background:#dbeafe;color:#2563eb}
.category-copy{display:block;min-width:0}
.category-copy strong,.category-copy small{display:block;letter-spacing:0}
.category-copy strong{font-size:14px;line-height:1.4}
.category-copy small{margin-top:3px;color:var(--admin-muted);font-size:12px;line-height:1.35}
.category-button.active .category-copy small{color:#1d4ed8}
.chevron{color:#94a3b8}
.search-results button{display:flex;align-items:center;justify-content:space-between;gap:8px;width:100%;padding:10px;border-radius:6px;text-align:left;color:#475569}
.search-results button span,.search-results strong,.search-results small{display:block}
.search-results strong{font-size:13px}.search-results small{margin-top:3px;color:var(--admin-muted);font-size:12px}
.empty{display:block;padding:18px 10px;text-align:center;color:var(--admin-muted);font-size:13px}
.settings-content{min-width:0}
.section{overflow:hidden;min-height:460px;background:#fff;border:1px solid #dfe6ef;border-radius:8px;box-shadow:0 1px 2px rgba(15,23,42,.03)}
.section-head{display:flex;align-items:flex-start;justify-content:space-between;gap:18px;padding:20px 24px;border-bottom:1px solid #e8edf3;background:#fbfcfe}
.section-head :deep(.section-heading){display:flex;align-items:center;gap:12px;min-width:0}
.section-head :deep(.section-icon){display:grid;place-items:center;width:38px;height:38px;flex:none;border-radius:7px;background:#eaf2ff;color:#2563eb}
.section-head :deep(h2){font-size:18px;line-height:1.35;color:#172033}
.section-head :deep(p){margin-top:4px;color:#64748b;font-size:13px;line-height:1.5}
.section-head :deep(.section-aside){display:flex;align-items:center;min-height:38px;flex:none}
.source-pill{display:inline-flex;align-items:center;gap:6px;padding:5px 11px;border:1px solid #e2e8f0;border-radius:999px;background:#f8fafc;color:#64748b;font-size:12px;white-space:nowrap}
.source-pill i{width:6px;height:6px;border-radius:50%;background:#94a3b8}
.source-pill.ok{border-color:#bbf7d0;background:#f0fdf4;color:#166534}.source-pill.ok i{background:#16a34a}
.ai-status{display:grid;grid-template-columns:repeat(3,1fr);margin:18px 24px 0;border:1px solid #e2e8f0;border-radius:7px;background:#f8fafc}
.ai-status>div{min-width:0;padding:12px 14px;border-right:1px solid #e2e8f0}.ai-status>div:last-child{border-right:0}
.ai-status span,.ai-status strong{display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ai-status span{color:var(--admin-muted);font-size:12px}.ai-status strong{margin-top:4px;color:#334155;font-size:13px}
.setting-group{margin:20px 24px 0}
.setting-group:last-child{margin-bottom:24px}
.group-head{display:flex;align-items:flex-end;justify-content:space-between;gap:18px;padding:0 0 10px;border-bottom:1px solid #dfe6ef}
.group-head>div{min-width:0}.group-head strong,.group-head span{display:block}
.group-head strong{color:#1e293b;font-size:14px}.group-head span{margin-top:4px;color:var(--admin-muted);font-size:12px;line-height:1.45}
.warning-group .group-head{border-bottom-color:#fed7aa}.warning-group .group-head strong{color:#9a3412}
.setting-row{display:grid;grid-template-columns:minmax(220px,300px) minmax(0,1fr);align-items:center;gap:28px;min-height:66px;padding:12px 0;border-bottom:1px solid #eef2f7}
.setting-group .setting-row:last-child{border-bottom:0}
.setting-row :deep(.setting-label){min-width:0}.setting-row :deep(.setting-label strong),.setting-row :deep(.setting-label small){display:block;letter-spacing:0}
.setting-row :deep(.setting-label strong){color:#334155;font-size:13px;line-height:1.45}
.setting-row :deep(.setting-label small){max-width:300px;margin-top:4px;color:var(--admin-muted);font-size:12px;line-height:1.5}
.setting-row :deep(.setting-value){display:flex;align-items:center;justify-content:flex-start;gap:10px;min-width:0}
.select-control{position:relative;display:block;width:min(280px,100%)}
.select-control svg{position:absolute;right:10px;top:50%;color:#64748b;pointer-events:none;transform:translateY(-50%)}
.select-control select.input{width:100%;padding-right:34px;-webkit-appearance:none;-moz-appearance:none;appearance:none;background-image:none;cursor:pointer}
.select-control select.input::-ms-expand{display:none}
.input{width:min(280px,100%);height:38px;padding:0 11px;border:1px solid #cbd5e1;border-radius:6px;background:#fff;color:#172033;font-size:13px;line-height:1.4;box-shadow:0 1px 2px rgba(15,23,42,.03)}
textarea.input{height:auto;min-height:62px;padding:9px 11px;resize:vertical}
.input.wide{width:min(520px,100%)}.input.short{width:84px;flex:none}
.ai-section .input.wide{width:min(620px,100%)}
.readonly{color:#64748b;font-size:12px}.path-value{padding:6px 10px;border-radius:5px;background:#f1f5f9;color:#475569;font-family:ui-monospace,SFMono-Regular,Menlo,monospace}
.memory-board{display:flex;flex-direction:column;gap:6px;width:100%;max-width:440px}
.memory-bar-wrap{width:100%;height:10px;border-radius:999px;background:#e2e8f0;overflow:hidden}
.memory-bar-fill{height:100%;border-radius:999px;background:#2563eb;transition:width .3s}
.memory-bar-fill.warning{background:#ea580c}
.memory-meta{display:flex;justify-content:space-between;align-items:center;font-size:12px;color:#64748b}
.memory-meta strong{color:#1e293b}
.memory-percent{font-weight:600;color:#2563eb}
.status-badge{display:inline-flex;align-items:center;padding:5px 10px;border-radius:5px;font-size:12px;font-weight:500}
.status-badge.ok{background:#f0fdf4;color:#166534;border:1px solid #bbf7d0}
.metric-value{color:#1d4ed8;font-size:20px;font-weight:700}.metric-value small{margin-left:4px;color:#64748b;font-size:12px;font-weight:500}
.switch{position:relative;width:44px;height:24px;flex:none;border-radius:999px;background:#cbd5e1;transition:background .18s}
.switch :deep(span){position:absolute;top:3px;left:3px;width:18px;height:18px;border-radius:50%;background:#fff;box-shadow:0 1px 3px rgba(15,23,42,.22);transition:transform .18s}
.switch.on{background:#2563eb}.switch.on :deep(span){transform:translateX(20px)}
.key-control{display:grid;grid-template-columns:minmax(0,620px);justify-items:start;width:100%}
.key-control .input{width:100%}
.key-meta{display:flex;align-items:center;justify-content:flex-start;gap:10px;margin-top:7px}.key-tail{color:#15803d;font-size:12px}
.model-control{display:flex;align-items:center;justify-content:flex-start;gap:8px;width:100%;max-width:620px}.model-control .input{width:auto;min-width:0;flex:1}
.presets,.thresholds{display:flex;align-items:center;justify-content:flex-start;gap:8px;flex-wrap:wrap}
.thresholds label{display:flex;align-items:center;gap:6px;color:#64748b;font-size:12px}.thresholds label span{white-space:nowrap}
.unit-input{display:flex;align-items:center;gap:8px;color:#64748b;font-size:12px}
.btn{display:inline-flex;align-items:center;justify-content:center;gap:6px;min-height:38px;padding:0 15px;border-radius:6px;background:#2563eb;color:#fff;box-shadow:none;font-size:13px;font-weight:600;white-space:nowrap}
.btn:hover:not(:disabled){background:#1d4ed8}.btn:disabled{cursor:not-allowed;opacity:.5}
.btn.ghost{background:#fff;color:#475569;border:1px solid #cbd5e1}.btn.ghost:hover:not(:disabled){background:#f8fafc;color:#172033;border-color:#94a3b8}
.btn.small{min-height:34px;padding:0 12px;font-size:12px}
.text-btn{flex:none;color:#2563eb;font-size:12px;font-weight:600}.text-btn:hover{color:#1d4ed8}.text-btn.danger{color:#b91c1c}
.preset,.model-list button{min-height:32px;padding:0 11px;border:1px solid #cbd5e1;border-radius:5px;background:#fff;color:#475569;font-size:12px}
.preset:hover,.model-list button:hover{border-color:#60a5fa;background:#eff6ff;color:#1d4ed8}
.model-list{display:flex;flex-wrap:wrap;justify-content:flex-start;gap:6px;margin-left:328px;padding:0 0 10px}.model-list-label{width:100%;color:var(--admin-muted);font-size:12px;line-height:1.4;text-align:left}
.checks{display:flex;flex-wrap:wrap;justify-content:flex-start;gap:8px;max-width:600px}
.checks :deep(.check-chip){display:inline-flex;align-items:center;gap:6px;min-height:32px;padding:0 10px;border:1px solid #dbe3ee;border-radius:5px;background:#fff;color:#64748b;font-size:12px}
.checks :deep(.check-chip:hover){border-color:#93c5fd;color:#1d4ed8}.checks :deep(.check-chip.selected){border-color:#93c5fd;background:#eff6ff;color:#1d4ed8;font-weight:600}
.checks :deep(.check-mark){display:grid;place-items:center;width:14px;height:14px;border:1px solid #cbd5e1;border-radius:3px;background:#fff;color:#fff;font-size:10px;line-height:1}
.checks :deep(.check-chip.selected .check-mark){border-color:#2563eb;background:#2563eb}
.section-actions{display:flex;align-items:center;gap:12px;margin:20px 24px 24px;padding-top:16px;border-top:1px solid #dfe6ef}.test-message{color:#15803d;font-size:13px}
.provider-health{display:grid;grid-template-columns:10px minmax(0,1fr) auto;align-items:center;gap:12px;min-height:58px;border-bottom:1px solid #eef2f7}.provider-health:last-child{border-bottom:0}.provider-health strong,.provider-health small{display:block}.provider-health strong{font-size:13px;color:#334155}.provider-role{display:inline-block;margin-left:6px;padding:2px 7px;border-radius:4px;background:#f1f5f9;color:#475569;font-style:normal;font-size:11px;font-weight:500}.provider-role.overseas{background:#fef3c7;color:#92400e}.provider-health small{margin-top:3px;color:var(--admin-muted);font-size:12px}.health-dot{width:8px;height:8px;border-radius:50%;background:#cbd5e1}.health-dot.ok{background:#16a34a}
.upload-btn{display:inline-flex;align-items:center;min-height:36px;padding:0 13px;border:1px solid #cbd5e1;border-radius:6px;background:#fff;color:#2563eb;font-size:12px;font-weight:600;cursor:pointer}.upload-btn:hover{background:#f8fafc}.upload-btn input{display:none}
.settings-load-alert,.settings-error{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 16px;margin-bottom:16px;border:1px solid #fed7aa;border-radius:8px;background:#fff7ed;color:#9a3412;font-size:13px}.settings-error{display:block;border-color:#fecaca;background:#fef2f2;color:#b91c1c}.settings-load-alert .text-btn{flex:none}.save-bar{position:fixed;left:calc(236px + (100vw - 236px) / 2);transform:translateX(-50%);bottom:18px;z-index:50;display:flex;align-items:center;justify-content:flex-end;gap:10px;width:min(820px,calc(100vw - 292px));padding:11px 14px;border:1px solid #334155;border-radius:8px;background:#172033;color:#fff;box-shadow:0 10px 30px rgba(15,23,42,.24)}
.save-bar>span{display:flex;align-items:center;gap:8px;margin-right:auto;font-size:13px}.save-bar .btn{min-height:36px}.save-bar .btn.ghost{background:transparent;border-color:#64748b;color:#e2e8f0}.save-bar .btn.ghost:hover{background:#334155;color:#fff}
.wish-row-actions{display:flex;align-items:center;gap:12px}
.mask{position:fixed;inset:0;background:rgba(15,23,42,.45);display:grid;place-items:center;z-index:100}
.modal{width:min(560px,calc(100vw - 32px));background:#fff;border-radius:8px;padding:22px;box-shadow:0 18px 50px rgba(15,23,42,.18)}
.match-head{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;padding-bottom:14px;border-bottom:1px solid #e2e8f0}
.match-head h2{margin:0;font-size:17px}.match-head p{margin-top:5px;color:#64748b;font-size:11px}
.wish-head-actions{display:flex;align-items:center;gap:8px}
.icon-button{display:grid;place-items:center;width:32px;height:32px;border:1px solid #cbd5e1;border-radius:6px;color:#475569;background:#fff;cursor:pointer}
.icon-button:hover{background:#f8fafc}
.wish-list{max-height:420px;overflow-y:auto;margin-top:14px;border:1px solid #e2e8f0;border-radius:7px}
.wish-item{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 14px;border-bottom:1px solid #eef2f7}
.wish-item:last-child{border-bottom:0}
.wish-content strong{display:block;color:#1e293b;font-size:13px}
.wish-content small{display:block;color:var(--admin-muted);font-size:11px;margin-top:3px}
.link{display:inline-flex;align-items:center;justify-content:center;gap:4px;height:28px;padding:0 8px;border:1px solid #dbe3ee;border-radius:6px;background:#fff;font-size:11px;font-weight:600;white-space:nowrap;cursor:pointer}
.danger-text{color:#b91c1c}.danger-text:hover{border-color:#fecaca;background:#fef2f2}
.empty{text-align:center;padding:36px;color:var(--admin-muted);font-size:12px}
@media(max-width:1040px){
  .settings-shell{grid-template-columns:218px minmax(0,1fr);gap:14px}
  .setting-row{grid-template-columns:minmax(160px,210px) minmax(0,1fr);gap:18px}
  .model-list{margin-left:228px}
}
@media(max-width:900px){
  .settings-shell{grid-template-columns:1fr}
  .settings-nav{position:static}
  .category-nav{display:grid;grid-template-columns:repeat(6,minmax(112px,1fr));overflow-x:auto;padding-bottom:2px}
  .category-button{grid-template-columns:28px minmax(0,1fr);min-height:50px}.category-icon{width:28px;height:28px}.category-button .chevron,.category-copy small{display:none}
  .setting-row{grid-template-columns:1fr;gap:8px;padding:13px 0}
  .setting-row :deep(.setting-label small){max-width:none}
  .setting-row :deep(.setting-value),.model-control,.presets,.thresholds,.checks{width:100%;justify-content:flex-start}
  .input.wide{width:min(560px,100%)}
  .model-list{margin-left:0}
}
@media(max-width:620px){
  .page-head{align-items:flex-start}.page-context{display:none}
  .settings-nav{padding:9px}.category-nav{grid-template-columns:repeat(6,118px)}
  .section-head{padding:16px}.section-head :deep(p){max-width:245px}.section-head :deep(.section-icon){width:34px;height:34px}
  .ai-status{grid-template-columns:1fr;margin:13px 16px 0}.ai-status>div{border-right:0;border-bottom:1px solid #e2e8f0}.ai-status>div:last-child{border-bottom:0}
  .setting-group{margin:16px 16px 0}
  .group-head{align-items:flex-start;flex-direction:column;gap:7px}
  .input,.input.wide{width:100%}.model-control{align-items:stretch;flex-direction:column}.model-control .btn{align-self:flex-start}
  .key-control{grid-template-columns:1fr}.key-meta{justify-content:space-between;width:100%}
  .model-list{justify-content:flex-start}.model-list-label{text-align:left}
  .checks{max-width:none}.checks :deep(.check-chip){min-height:30px}
  .section-actions{align-items:flex-start;flex-direction:column;margin:16px}.save-bar{left:10px;right:10px;transform:none;bottom:8px;width:auto;flex-wrap:wrap}.save-bar>span{width:100%;margin-bottom:2px}.save-bar .btn{flex:1}
}
.logo-actions{display:inline-flex;align-items:center;gap:8px}
</style>
