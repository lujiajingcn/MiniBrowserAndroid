# MiniBrowser for Android

桌面版 [MiniBrowser](https://github.com/lujiajingcn/MiniBrowser)（Electron）的 Android 端移植版。
Kotlin + WebView 实现，把桌面版的浏览器内核与下载能力搬到手机上。

## 功能

- **浏览器内核**：WebView + 自定义 JS 桥，页面内视频自动探测（`VideoDetector`）
- **页面增强**：橡皮擦删除页面元素、去除粗体、黑白模式、纯文本视图、点读模式（菜单开关）
- **离线词典 / 划词**：选中文字弹出「查词 / 收藏」浮动条；内置 ECDICT 离线英汉词库（约 1.8 万词），支持音标、释义、词形还原、发音（TTS）与点读取词
- **文字收藏 / 已保存页面**：选中文字存 JSON 存档（列表/查看/复制/打开来源/删除）；离线存档 `.mhtml` 管理面板（列表/打开/删除）
- **阅读进度**：按 URL 记录滚动位置与累计阅读时长，重新打开自动恢复
- **书签 / 历史 / 设置**：树形书签分组、书签编辑（标题/地址）与站点 favicon、历史记录、站点设置、清除站点数据
- **下载面板**：应用内下载与视频下载统一在一个底部面板里展示进度与操作
- **下载位置**：支持「下载前询问保存位置」（系统文件选择器）与设置里指定下载目录（SAF）
- **视频下载**：HLS（`.m3u8`）与直链 mp4/webm，产物**统一为 MP4**，发布到公共 `Movies/MiniBrowser`（相册可见）；HLS 主播放列表支持选择清晰度
- **暂停 / 恢复 / 重试**：下载中可暂停，已下载内容保留；失败可从断点重试，不必从头再来
- **书签云同步**：设置里填写 WebDAV 地址/账号/应用密码后可开启，与桌面端 MiniBrowser 共用远端 `bookmarks.json` 双向同步书签（含删除、重命名、移动传播）
- **远程调试**：debuggable 包启用 WebView 远程调试（`chrome://inspect`）
- **应用内 PDF 阅读器**：内置 pdf.js，支持翻页 / 缩放 / 适应宽度 / 文档查找 / 原生目录、
  阅读进度恢复、**标注**（高亮 / 下划线 / 批注 / 书签）持久化与标注列表
- **常见文档转换**：EPUB / DOCX / XLSX / PPTX / RTF / CSV / MOBI(AZW) 转换为 HTML 在标签内渲染
- **整书索引**：PDF 打开后后台按页提取文本并落盘索引，供智能体 `search_book` /
  `read_book_pages` / `book_outline` 工具检索
- **AI 智能体**：OpenAI 兼容接口流式对话（API Key 经 Android Keystore 加密），工具循环支持
  页面读取 / 标签管理 / DOM 快照 / 截图 / 联网搜索 / 工作区文件读写 / 文字收藏 / 整书检索 /
  技能包（`list_skills` / `load_skill`）；支持执行产物面板与技能查看
- **视频下载增强**：DASH（`.mpd` 分轨下载并合并为 MP4）、Vimeo config 解析、页面请求媒体嗅探、
  代理设置（WebView + 应用内网络统一走 HTTP 代理）

## 技术栈

| 项 | 版本 |
|---|---|
| 语言 | Kotlin |
| Android Gradle Plugin | 8.5.0 |
| Gradle | 8.10 |
| compileSdk / targetSdk | 34 |
| minSdk | 24 |
| UI | Material3（DayNight） |
| WebView | AndroidX WebKit |
| 包名 | `com.minibrowser` |

## 模块结构

```
app/src/main/java/com/minibrowser/
├── web/          WebView 内核、视频探测、JS 桥
├── ui/           主界面、书签/历史/设置页、下载面板 DownloadsSheet
├── manager/      书签、历史、设置、应用内下载的持久化
├── model/        数据模型
└── download/     视频下载管线
```

## 视频下载管线

```
HLS  .m3u8 → 解析 master → 选最高码率 variant → 顺序下载分片
             → AES-128 解密 → 合并临时文件
直链        → Range 整段下载
                   ↓
        探测定去向（MediaExtractor 读轨道信息）
                   ↓
   ┌───────────────┴───────────────┐
   ↓                               ↓
转封装（≈ -c copy）          重编码（兜底）
MediaMuxer 无损              MediaCodec → H.264 + AAC
   └───────────────┬───────────────┘
                   ↓
        写入公共 Movies（相册可见）
```

端上没有 ffmpeg，所以转封装/重编码由 `MediaExtractor` / `MediaMuxer` / `MediaCodec` 承担。
其中两处是桌面端不需要、端上必须自己实现的：

1. **HLS 的分离音轨**（`#EXT-X-MEDIA:TYPE=AUDIO`）也得单独下回来——桌面端由 ffmpeg 的
   hls demuxer 自动挑音轨，端上不处理就会下出**无声的 MP4**（见 `downloadHls`）。
2. **落盘分两段**：先在应用私有 `Movies` 出成品（scoped storage 下免存储权限），
   再由 `VideoOutputStore` 发布到公共目录；发布失败就保留私有副本作为回退。

## 暂停 / 恢复 / 重试的断点

- **HLS**：记录已完整下载的分片下标，恢复时跳过前面的分片直接续下
- **直链**：记录已落盘字节数，恢复时发 `Range: bytes=<n>-` 接着写

两者都只在「数据完整落盘」这个安全边界上记断点。这一点很关键：传输链路可能出现
「中途丢 1 个字节、长度却看着正常」的坏数据，此时已收部分**不是合法前缀**，
拿它补尾只会把长度凑齐而内容依旧错位（详见 `HttpFetcher` 的注释）。

## 书签 WebDAV 同步

- 设置页「书签云同步（WebDAV）」填写地址（如坚果云 `https://dav.jianguoyun.com/dav/MiniBrowser`，目录需提前在云端创建）、用户名和应用密码，保存后点「立即同步」；或勾选开关开启。
- 配置存 `SharedPreferences("mb_webdav_sync")`，应用密码用 Android Keystore AES-GCM 加密；上次同步快照存 `filesDir/webdav-sync-base.json`。
- 远端文件与桌面端相同：`<WebDAV 目录>/bookmarks.json`（三路合并算法见 `manager/BookmarkMerge.kt`，与桌面 `webdav-core.js` 同口径）。
- 触发时机：应用启动后延迟一次、本地书签变更后去抖 1.5 秒、设置页手动同步。
- 只用标准 `GET/PUT/DELETE`（`HttpURLConnection` 不支持 PROPFIND/MKCOL），因此不列目录、不自动建目录。

## 构建

```bash
# 需要先在 local.properties 写入本机 Android SDK 路径（该文件不入库）
echo "sdk.dir=C:\\Users\\<你的用户名>\\AppData\\Local\\Android\\Sdk" > local.properties

gradle assembleDebug     # 产物：app/build/outputs/apk/debug/app-debug.apk
gradle lintDebug         # 静态检查
```

> 注：本仓库只提交了 `gradle/wrapper/gradle-wrapper.properties`，未包含 `gradlew` 脚本与
> `gradle-wrapper.jar`，因此上面用本机的 `gradle` 命令。若需要 `./gradlew`，请执行
> `gradle wrapper` 生成后一并提交。

## 与桌面版的关系

桌面版 `MiniBrowser/` 与本工程是**同一产品的两端**，视频下载的行为刻意对齐：
产物格式、断点续传语义、分片校验策略、失败后的降级路径都保持一致，
代码注释里也互相标注了对应关系，方便对照两边的实现。

桌面版的视频下载走 ffmpeg，暂停/恢复用「分段 + `-ss` 断点续传 + concat 拼接」实现；
端上没有 ffmpeg，改用自研管线，但对外行为（可暂停、可恢复、可重试、产物恒为 MP4）一致。
细节差异见两边的源码注释。