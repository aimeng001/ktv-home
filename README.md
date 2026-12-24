# Home KTV

**中文** | [English](README_EN.md)

> 当前基线：`v1.0.83`。面向可信家庭局域网的 NAS 点歌系统——请勿直接暴露到公网。

| 主界面 | MV 播放页面 |
| --- | --- |
| ![主界面](docs/images/main-screen.png) | ![MV 播放页面](docs/images/mv-playback.png) |

由一个 **Spring Boot + PostgreSQL + FFmpeg/FFprobe + WebSocket** 服务端驱动两个终端：
- **Web H5（`Vue 3`）**：检测到 TV 在线时切为手机遥控台，无 TV 时直接作为完整网页 KTV 播放端，并内置管理后台。
- **Android TV（`Media3/ExoPlayer`）**：锁定横屏的大屏点歌与播放终端，1:1 复刻商用点歌机 IKTV 50.0.4（API 26+）。

---

## 核心能力

- **0 磁盘缓存实时转码与秒级 Seek**：主流格式（含兼容单音轨 MKV）直走 HTTP Range 快路径；RM/RMVB 等老旧格式或解码失败走 FFmpeg `pipe:1` 内存管道实时转码为 H.264/AAC fMP4，支持 Intel N5105 无 HuC 依赖的 VAAPI CQP 硬编（失败自动回退 CPU 软编）、`?start={seconds}` 秒级定位与断连/切歌强杀子进程。
- **20 万曲库检索与机械盘休眠**：Top-N 热路径索引、`WsBroadcaster` 零双份序列化及即点即探（`SongProbeService`）降低大曲库开销；默认关闭启动扫描与定时巡检（`KTV_SCAN_ON_STARTUP=false`、`KTV_SCAN_SCHEDULE_MINUTES=0`），便于 NAS 机械盘休眠。
- **原伴唱保真与双模播放**：双音轨动态保留全部音轨、双声道强制 `-ac 2` 防串音；支持原/伴唱无中断切换、升降调、Web Audio 声道分离、16:9 画中画小窗、现场音效、收藏/榜单/主题歌单与多人队列实时同步。
- **经典 KTV 双行歌词与轻量对齐**：新增无硬字幕 MV 可按单曲联网刮削逐字歌词（酷狗/网易云/QQ），仅落盘 `/data/lyrics/`（零写 NAS 源盘，不影响既有硬字幕老曲库）。内置 **`0.86 MB` 纯 NumPy `FSMN-VAD`** 音频对齐引擎（走 `ffmpeg ... pipe:1` 0 磁盘缓存），支持一键对齐、±0.1s/±0.5s 微调、拍点校准与三端标准 `[offset:±ms]` 解析（本机实测约 1.2s/首，N5105 待实测）。
- **歌手头像与人脸居中裁剪**：支持挂载 `/avatar-library:ro` 自动回填，以及 `NETEASE/QQ/KUGOU/KUWO/ITUNES` 5 平台合并刮削、默认 `4 GB` 缓存上限（满容前置熔断）与 OpenCV YuNet 人脸居中方形裁剪及无损重裁。
- **Android TV 大屏交互**：10 磁贴 Bento 首页、三栏 3×5 点歌台、5 模式遥控器软键盘、常驻 11 控件播控栏、MediaCodec 硬解、扫码点歌二维码与待机防烧屏轮播。
- **分层镜像与安全升级**：分离稳定底座镜像（`ktv-home-base`）与模型/依赖静态层，日常更新无需重复拉取重型依赖；Flyway 严格禁止 `DELETE FROM`/`TRUNCATE`/`DROP TABLE/COLUMN` 破坏性迁移；Android 源码未改动时自动复用上一版已签名 32/64 位 APK。

---

## 系统架构与入口

```text
手机浏览器 / 微信 ── H5 ──┐
                          ├─ HTTP + WebSocket ── Home KTV Server ── PostgreSQL
Android TV (Media3) ──────┘                          ├── /source-music (NAS 源盘)
                                                     ├── /music        (Managed 曲库)
                                                     └── /data         (数据/封面/歌词)
```

| 入口 | 默认地址 |
| --- | --- |
| 手机/网页点歌台 | `http://<主机IP>:8080/m` |
| 管理后台 | `http://<主机IP>:8080/m/admin` |
| 健康 / 就绪检查 | `http://<主机IP>:8080/api/health` · `/api/ready` |

---

## 快速开始

环境要求：Docker Compose（建议 ≥ 1 GB 可用内存，生产默认限制 4 GB / JVM 堆 2 GB），手机/TV/服务端同局域网。先复制配置并设置强密码：

```bash
cp .env.example .env
# 必填：KTV_SOURCE_MUSIC_DIR、KTV_DB_PASSWORD、KTV_ADMIN_PASSWORD（MANAGED 另填 KTV_MUSIC_DIR）
```

### 选择曲库模式

- **已有 NAS 曲库（推荐，`EXTERNAL_READ_ONLY`）**：使用 `docker-compose.nas.yml`，将 `/source-music` 以 `read_only: true` 只读挂载。服务端仅建立索引、FFprobe 和流式播放。
  > ⚠️ **安全红线**：外部只读模式下，请**不要复制、不要移动、不要重命名、不要删除**源曲库文件，系统也不会原地转码或自动清理。
- **托管导入整理（`MANAGED`）**：使用 `docker-compose.prebuilt.yml`（默认 `ghcr.io/aimeng001/ktv-home:latest`），确保 `KTV_SOURCE_MUSIC_DIR` 与 `KTV_MUSIC_DIR` 为不同目录。因源目录默认只读挂载，需导入并清理源文件时**必须在 `.env` 中显式设置 `KTV_SOURCE_MUSIC_READ_ONLY=false`**。

### 2. 启动服务

```bash
# EXTERNAL_READ_ONLY（已有只读 NAS 曲库）
docker compose -f docker-compose.nas.yml up -d --wait

# MANAGED（预编译镜像）
docker compose -f docker-compose.prebuilt.yml up -d --pull always --wait

# MANAGED（从源码构建）
docker compose up -d --build --wait
```

防火墙需放行 **`8080/tcp`**（HTTP/WS/流媒体，可经 `KTV_HTTP_PORT` 自定义）与 **`18888/udp`**（TV 自动发现，协议固定端口）。

### 3. 导入歌曲（仅 MANAGED 模式）

1. 将原始媒体放入 `KTV_SOURCE_MUSIC_DIR`，登录 `/m/admin` 点击「扫描源路径」（兼容文件自动直拷，不兼容文件待转码）。
2. 在「原始音乐管理」执行单首或批量转码（支持插队）。
3. **自动清理（仅适用于 `MANAGED` 模式）**：确认入库成功后可点击「自动清理」释放源盘空间；系统仅删除已成功入库且输出文件真实存在的源文件，转码中禁止清理，完成后需重新扫描。

### 4. 安装 Android TV 客户端

正式发布镜像内置同版本 32 位（`armeabi-v7a`）与 64 位（`arm64-v8a`）Release APK：

```text
http://<主机IP>:8080/api/release/tv/apk/armeabi-v7a
http://<主机IP>:8080/api/release/tv/apk/arm64-v8a
```

TV 连接服务端后自动检测 `GET /api/release` 中的 `versionCode` 并提示更新。默认公告会提示 Android TV APK 更新；升级后请重新扫描曲库（`EXTERNAL_READ_ONLY` 模式保持 NAS 源盘不变，`Managed` 模式按管理后台提示维护）。从旧 `.debug` 包切换至 Release 需先卸载一次 Debug 版。

---

## 媒体与歌词要点

- **文件命名**：推荐 4 段式 **`歌手-歌名-语种-分类.mkv`**（兼容旧 `歌手 - 歌名`）；同一首歌优先播放双音轨 KTV 视频。
- **双音轨约定**：推荐第 1 轨「原唱」、第 2 轨「伴奏」（语言标签 `zho`）；顺序相反可在手机遥控页一键纠正。简单声道相减可参考 `./scripts/make_ktv_mv.sh`。
- **歌词规范**：支持同名 `.lrc` 侧车文件及增强逐字 LRC（`<mm:ss.xx>字`）；`/api/lyric/{id}` 返回 `no-cache` 实时生效。无硬字幕新歌请通过管理后台「元数据刮削 → 单曲歌词」保存至 `/data/lyrics/`，不要写入 NAS 源盘。

---

## 常用配置速查

完整参数与默认值见 [`.env.example`](.env.example) 与对应 `docker-compose*.yml`。

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `KTV_SOURCE_MUSIC_DIR` | `./source-music` | 源曲库目录 |
| `KTV_MUSIC_DIR` | `./music` | `MANAGED` 模式可点播曲库目录 |
| `KTV_HTTP_PORT` | `8080` | Web / API / WebSocket / 媒体流端口 |
| `KTV_LIBRARY_MODE` | `MANAGED` | 曲库模式（NAS Compose 固定 `EXTERNAL_READ_ONLY`） |
| `KTV_SCAN_ON_STARTUP` | `false` | 启动全盘扫描（关闭以利机械盘休眠） |
| `KTV_SCAN_SCHEDULE_MINUTES` | `0` | 定时巡检间隔分钟（`0` 关闭） |
| `KTV_ARTIST_COVER_CACHE_MAX_MB` | `4096` | 歌手头像缓存上限 MB（`0` 不限） |
| `KTV_LIVE_TRANSCODE_HWACCEL` | `true` | 实时转码优先启用硬件编码（失败回退 CPU） |
| `KTV_ADMIN_PASSWORD` | 空 | 管理后台密码（建议必设） |
| `KTV_DB_PASSWORD` | 必填 | PostgreSQL 密码 |
| `KTV_RELEASE_IMAGE` | `ghcr.io/aimeng001/ktv-home:latest` | 预编译镜像地址（生产建议锁定版本标签） |

---

## 硬件转码与 AI 配置

- **硬件转码**：目前已在 **Intel 核显（`iHD`）** 验证 VAAPI H.264/HEVC；预编译 AMD64 镜像内置 `intel-media-driver`，配合 `/dev/dri` 透传即可启用无 HuC 依赖的 VAAPI CQP（失败自动回退 CPU 软编）。AMD VAAPI / Rockchip RK MPP 仅提供 Compose 透传文件（`docker-compose.hardware.yml` / `docker-compose.rockchip.yml`），尚未实机验证。
- **AI 模型（默认关闭）**：推荐在后台「系统设置 → AI 模型」配置任意 OpenAI-compatible 服务，或通过 `KTV_AI_*` 环境变量注入；API Key 经 AES-256-GCM 加密存储（切勿删除 `/data/secrets/config.key`）。访问局域网 HTTP AI 服务需设 `KTV_AI_ALLOW_PRIVATE_NETWORK=true`，且不可将容器内 `localhost` 当作宿主机地址。未配置时本地规则解析照常运行，主题歌单/性别推断等纯 AI 功能会提示先配置密钥。

---

## 常见问题与已知限制

**常见问题**
- **扫码打不开**：确认与服务端同局域网、TCP 端口放行，且管理后台「展示地址」未指向 `172.x` 容器 IP。
- **TV 找不到服务端**：检查 `18888/udp` 放行与路由器 AP 隔离，或手动输入 `<主机IP>:8080`。
- **原伴唱相反 / 歌词不生效**：遥控页可一键反转音轨；侧车 `.lrc` 需与媒体同名并重新扫描。

**已知限制**
- 仅适用于可信家庭局域网（普通点歌/遥控无账号体系，管理后台独立密码保护）。
- 声道相减伴奏可能残留人声；蓝牙麦克风延迟取决于电视盒子固件（优先有线/USB 麦）。
- Android TV 自启动与保活受厂商系统策略影响。

---

## 许可与责任

代码采用 [MIT License](LICENSE)。项目不提供或分发任何音视频资源，请仅导入你有权使用的媒体；提交问题前请脱敏 IP、密码与密钥。
