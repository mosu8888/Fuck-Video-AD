---
name: shanghua-app
description: 「上滑」安卓短视频聚合 App（仓库 mosu8888/Fuck-Video-AD，包名 com.sanhe.sv）的开发接手手册：项目结构、构建出包、界面规格与用户偏好、日志上传链路、当前进度与待办、已知坑。任何模型/开发者接手这个项目前先读完本文件。
---

# 上滑 App 开发接手手册（SKILL）

> 仓库：https://github.com/mosu8888/Fuck-Video-AD （public，分支 `main`）
> 包名：`com.sanhe.sv` ｜ 当前版本：**v6.3**（versionCode 58）｜ 最近提交：`d7c0119`（2026-12-31 00:57）
> 本文件是项目的「长期记忆」：需求口径以这里为准，改代码前先核对「用户偏好与界面规格」和「不要做的事」。

---

## 1. 项目是什么

一个安卓竖屏短视频聚合 App（纯 Java + Android 框架 View，无 Gradle、无 AndroidX、无第三方依赖）。
打开就是全屏视频，**上下滑换下一条**；底部一排平台图标切换来源。

- 平台（`MainActivity.PLATFORMS`）：`dy` 抖音（小抖）、`ks` 快手（小快）、`bv` B站（小B）、`wb` 微博（小博）、`x` X（小X）；`xhs` 小红书（小红）由 `Cookies.SHOW_XHS` 开关控制，**当前为 false（默认隐藏，入口已关闭）**。打开时顺序 dy, ks, bv, xhs, wb, x。
- 底部图标**显示顺序**与 PLATFORMS 下标无关（`MainActivity.ORDER`）：v6.3 起为 **bv, ks, dy, wb, x(, xhs)** —— 用户要求把抖音图标和 B 站图标对调，其它不动。
- 能力：推荐流、上下滑（跟手 + 回弹 + 预取）、循环播放、点按暂停、沉浸式横竖屏自适应、双指缩放 1x~5x、横屏上下模糊倒影、作者作品页、喜欢列表、评论、很赞/垃圾（只存本机，用于调推荐口味）、下载到系统「下载」文件夹（MediaStore）、直播（抖音/快手/B站）、抖音搜索（先列表后播放）、B站搜索、清晰度切换菜单、响度归一、日志上传。
- 账号：默认游客；各平台可在「我的 → Cookie 登录」（`SettingsActivity`）里用 WebView 网页登录并保存 Cookie（只存本机 SharedPreferences，也在 sherror 留一份排查副本）。微博/X 目前需要登录才能刷推荐流。
- `AndroidManifest.xml`：minSdk 24，targetSdk 34，`usesCleartextTraffic=true`，`requestLegacyExternalStorage=true`。

### 源码结构（`src/com/sanhe/sv/`）

| 路径 | 职责 |
| --- | --- |
| `SvApp.java` | Application 入口，初始化 Diag / 日志上传 |
| `ui/MainActivity.java` | 主界面：底部平台图标行（46dp 图标 / 66dp 格 / 58dp 栏高 / 选中环外扩 4dp / 未选中 alpha 0.5 / 距底 8dp）、启动页、剪贴板链接近来即播、切前后台 |
| `ui/FeedPage.java`（~3900 行，核心） | 单个平台页签的全部界面与播放逻辑：左右按钮列、头像胶囊、标题框、进度条、清晰度菜单、倒影、续播、移动网络询问、很赞/垃圾、评论入口、下载、直播切换 |
| `ui/SettingsActivity.java` | 「Cookie 登录」页（各平台登录/重新登录/清除）+「调试日志」开关 +「立即上传日志」按钮 +「待上传 N 份」状态 |
| `ui/WebLoginActivity.java` | 各平台网页登录 WebView，登录成功后自动抓 Cookie 保存；X 的白屏提示条 / 重试 / 检测登录 / 粘贴 Cookie |
| `ui/SearchActivity.java` / `ui/BvSearchList.java` | 搜索页；B站、抖音搜索结果列表（先列表后播放） |
| `ui/AuthorActivity.java` / `ui/WorksList.java` | 作者主页与作品列表（点头像进入） |
| `ui/LikedActivity.java` | 本地「喜欢」列表与回放 |
| `ui/CommentsDialog.java` | 评论面板 |
| `ui/CropVideoView.java` | 视频渲染层：等比完整显示、缩放、每帧回调（驱动倒影） |
| `ui/VideoReflectionView.java` | 横屏视频上下对称的模糊倒影（逐帧实时刷新） |
| `ui/IconView.java` / `CircleImageView.java` / `ImageLoader.java` | 自绘图标、圆形头像、图片加载 |
| `ui/SwipeForward.java` / `BurstView.java` / `SpinnerView.java` / `SplashView.java` / `Orientation.java` / `Awake.java` / `PlayDialog.java` | 滑动手势、点赞爆点、加载动画、启动页、方向、常亮、剪贴板播放弹窗 |
| `feed/FeedManager.java` | 单个页签的队列、预取节奏、上下滑状态 |
| `data/Prefetcher.java` / `GuestCache.java` / `LocalStream.java` / `Downloader.java` / `Store.java` | 预取、游客缓存、本地代理流、下载、本机记录（SharedPreferences，含 Cookie 存储与计数） |
| `net/DouyinApi.java` `DouyinLiveApi.java` `DouyinWebFeed.java` | 抖音视频/直播/网页推荐流 |
| `net/KsApi.java` `KuaishouLiveApi.java` | 快手视频/直播 |
| `net/BiliApi.java` `BiliLiveApi.java` | B站视频（WBI 签名等）/直播 |
| `net/XhsApi.java` `XhsWebFeed.java` | 小红书接口 / 隐藏 WebView 推荐流（含 hook、`__INITIAL_STATE__` 读取、电脑 Chrome UA） |
| `net/WeiboApi.java` `WeiboWebFeed.java` | 微博 `m.weibo.cn/api/container/getIndex` 与隐藏 WebView 截流 |
| `net/XApi.java` | X（x.com）GraphQL 接口，桌面 UA + Bearer |
| `net/Http.java` `NetState.java` `Quality.java` `MediaUrls.java` `UrlRefresh.java` `ClipLink.java` `FeedError.java` | HTTP、网络状态（移动网络判断）、清晰度模型、候选线路、直链刷新、剪贴板链接、错误文案 |
| `auth/Cookies.java` `DyLogin.java` | 平台登录地址/主键字段、Cookie 采集与保存、`login_fail_*` 与 `cookie_*` 日志；抖音真实登录检测 |
| `diag/Diag.java` | sherror 目录选择、crash/anr/error/boot/debug 日志、频道日志 `dlog()`、版本标记 `verTag()` |
| `diag/LogUploader.java` | v6.3 重写的日志上传器（见第 5 节） |
| `media/LoudnessProbe.java` | 响度归一：解码前几秒 PCM 算 RMS/峰值，用 LoudnessEnhancer 给增益（上限 +12 dB，峰值不超过 -1 dBFS） |
| `sign/ABogus.java` `SM3.java` | 抖音 a_bogus、SM3 等签名 |
| `model/*` | 视频/评论/UP主数据模型 |

资源在 `res/`（底部图标 `ic_tab_*.xml`、评论/图标 drawable、`values/strings.xml` 应用名「上滑」）。

---

## 2. 构建环境与出包流程

工程**不用 Gradle**，用 Android SDK 命令行工具直编（`build.sh`）：

1. `aapt2 compile` 资源 → `aapt2 link` 生成 `base.apk` 与 `R.java`
2. `ecj`（Eclipse 编译器，`-8`）编译 `src` + 生成的 `R.java`
3. `d8 --release --min-api 24` 生成 `classes.dex`，zip 进 APK
4. `zipalign -p 4` → `apksigner sign` 签名

### 环境（当前工作机上实际路径）

| 项 | 路径 |
| --- | --- |
| JDK | `/tmp/tools/jre`（Temurin OpenJDK 17，`build.sh` 把它加进 PATH） |
| Android SDK | `/tmp/tools/sdk`（`platforms/android-34/android.jar`、`build-tools/android-14/` 含 aapt2/d8/zipalign/apksigner/keytool） |
| ECJ | `/tmp/dl/ecj.jar` |
| 源码工作副本 | `/tmp/app`（`build.sh` 里写死了 `cd /tmp/app`，仓库根目录同步一份） |
| 构建产物 | `/tmp/build/{res.zip,base.apk,unsigned.apk,aligned.apk,final.apk}` |
| 签名 keystore | `/tmp/build/debug.keystore`（不存在时脚本自动生成；**绝不提交**） |

> 换机器/换模型接手时：这些 `/tmp/tools`、`/tmp/dl/ecj.jar`、`/tmp/app` 是临时环境，不会跟着仓库走。需要自备 JDK 17+、Android SDK cmdline-tools（装 platform 34 与 build-tools 34）、下载一份 `ecj.jar`，或者改 `build.sh` 里的路径变量（建议改成相对脚本目录，便于别人直接用）。
> 标准 `build.sh` 用法：`ANDROID_HOME=... ECJ_JAR=... ./build.sh`（仓库根目录的脚本为当前工作机版本，路径写死为 `/tmp` 下）。

### 出包步骤（每次发版照做）

1. 改 `AndroidManifest.xml`：`versionName` 小版本 +0.1（当前 `6.3`），`versionCode` **+1**（当前 `58`；规律是 5.7=52、5.8=53、5.9=54、6.0=55、6.1=56、6.2=57、6.3=58）。
2. 把最新源码同步到 `/tmp/app`（`AndroidManifest.xml`、`build.sh`、`res/`、`src/`，不带 `.git`），执行 `bash build.sh`，确认输出 `final.apk` 且构建无报错。
3. 用 `aapt2 dump badging` / `apksigner verify` 核对包名、versionCode、versionName、签名。
4. 重命名为 **纯数字时间戳 + `v` + 版本号** 的 APK 文件名：时间戳取本机时间 `yyyyMMddHHmm`，版本号取 versionName 去掉小数点（`6.3` → `v63`）。例：`202612310057v63.apk`（2026-12-31 00:57 出的 v6.3）。
5. 计算 `sha256sum`，交付时把文件名、大小、SHA-256 一起告诉用户。
6. 同步到用户电脑 `C:\Users\zhiwen\Downloads\`：**先列一遍 Downloads 目录**，确认没有同名文件再拷；只拷 APK。
7. 源码提交并 push 到 `main`（见第 3 节）。
8. **自动安装到用户手机**（用户 2026-12-31 要求：「有新的 apk 自动帮我安装到手机里面」）：手机连在用户电脑上时，用电脑端 adb 装最新包：
   `C:\Android\adb.exe -s 3B65BT012R200000 install -r "C:\Users\zhiwen\Downloads\<最新>.apk"`（先 `adb devices` 确认在线；`Success` 后再用 `dumpsys package com.sanhe.sv` 核对 versionName/versionCode/lastUpdateTime）。
   装失败要如实回报原因（掉线、未授权、签名不一致等）；用户手机不在线时说明「已放 Downloads，未安装」。

---

## 3. 每次出包的约定（用户明确要求，别违反）

- **只交付 APK**：不再输出 / 附带 README 等 txt 说明文件，也不要把任何说明文档同步到用户电脑 Downloads（2026-12-30：「txt 后面就不用输出了」）。
- **每次出新版 APK，必须同时把最新源码提交并推送 GitHub**（`main` 分支）。**不推** APK、keystore、`key.properties`、任何 cookie/token 值、本地配置（`.gitignore` 已覆盖 `*.apk`、`*.keystore`、`*.jks`、`build/`、`out/`、`local.properties` 等）。
- **仓库保持 public，名字 `Fuck-Video-AD`**（之前叫 shua-shipin-buyao-guanggao，2026-12-31 用户要求改名并保持公开）。
- **token/额度只剩约 1% 时**：先把最新代码提交推送，然后立即停止，不再开始新改动。
- **commit 规范**：单行中文，`v6.3: 摘要`（v6.3 这种形式，后接本次改动，分号分隔要点）。历史示例：
  - `v6.3: 日志上传器重写(全前缀扫描 sherror, 分批串行, 分片, 回执后删本地, 指数退避)+设置页立即上传/待上传N份/进度; 续播修复; 抖音/B站底部图标对调; 清晰度去重+线路切换; X 登录 WebView 修复`
  - `v6.2: 直播失败明确原因+重试(不再无限转圈, channel live)、点搜索框全选弹键盘、微博/X 接入`
- 调研/排查结论**直接在聊天里说要点**，不生成 HTML 报告（用户：「后面不用发报告给我了」）。
- 没有真机、没有 adb：任何“真机运行效果”都不要说成已验证，要明确说「未验证，需装机后看日志/反馈」。

---

## 4. 用户偏好与界面规格（接手必读，改 UI 前逐条对照）

### 布局总览（竖屏）

- **底部平台图标行**（`MainActivity`）：居中一排。规格：图标 46dp、格子 66dp（46+10×2）、栏高 58dp（46+6×2）、选中高亮环画在图标外 4dp、未选中图标 alpha 0.5 不缩小、整条距底部 Home 条 8dp；窄屏时整条等比收缩，和左右列至少留 12dp。选中图标滑动切换（280ms 动画），点击/左右滑都能切页签。
- **右侧列（`likeBar` + `fixedBar`）**：从上到下 **很赞、评论、垃圾**，整体带细线框；随视频滑动的只有「很赞/评论」的副本，真实按钮固定在根层不动（左右列上也能上下滑切视频）。**「垃圾」点击后 toast「不再推荐」**（v5.3 改的，别写成别的词）。评论按钮目前只在小抖（dy）显示（小快只有 很赞/垃圾/我的/下载）。
- **左侧列（`leftBar`）**：从上到下 **清晰度「切换」**（仅直播且多档时出现，紧贴「看直播/看视频」正上方，同款圆角框/图标/字号）→ **看直播 / 看视频**（小抖/小快/小B 有，点击互换文案与队列）→ **我的** → **下载**。左侧列只在竖屏显示。
- **头像胶囊（灵动岛）**：中间偏下的全圆角黑底胶囊，高 34dp，左侧 24dp 圆形头像 + 7dp 间距 + 作者名，左右内边距各 5dp；**点击作者头像/胶囊进入作者作品列表**（`AuthorActivity` / `WorksList`），作品页里点头像返回作品列表。
- **进度条**：画在头像胶囊内部底边，两端各内缩 13dp；**视频真正画出第一帧后**才 250ms 渐显（加载中/黑屏不显示）；横向拖动画面可拖进度。直播不显示进度条。
- **标题框**：在胶囊下方，宽度与底部图标行外框一致；默认折叠到几行，点一下展开全文（可上下拖滚动），再点收起；长按只复制标题。长按作者名只复制作者名，提示「文字已复制」+ 轻微震动。
- **横屏**：视频等比完整显示不裁切；视频**上方和下方各一面高斯模糊倒影**（`VideoReflectionView`，对称、逐帧刷新），左右列与标题让位。
- **评论区**（`CommentsDialog`）：标题 `评论(N)` 居中、**没有关闭按钮**（点外部/返回关闭）；每条评论左侧圆形头像（无头像用首字色块）；面板为圆角卡片。

### 清晰度（直播 & 点播）

- 点「切换」**弹菜单**，不再直接循环；菜单标题「清晰度」，**当前档位高亮**，点某项才切换并关菜单，点外部/返回 = 取消不切。
- **按线路分组**：多条播放线路时，菜单顶部出现「线路一 / 线路二 …」切换行（当前线路高亮，单线路不显示线路行）；每个清晰度档位只出现一次（组内按分辨率去重）。
- 切线路时尽量保持同名清晰度（新线路没有同名档就取它最高一档）；直播直接换流，点播保留播放进度。
- 「切换」按钮只在直播、且不止一个清晰度时显示（点播不走这个菜单）。
- 直播默认起播档：v6.1 起「秒播」——取第一条线路里**最低码率档**先起播（列表由高到低，取最后一档；只有两档时就等于第二档），高清档留在后面进房后可在菜单切。更早的 v5.0 规则（「第一档挪到末尾、第二档成 index 0」）已被 v6.1 取代，别回退。
- 加载失败自动尝试其余候选线路；8~10 秒不出首帧换下一候选/刷新链接；直播 7 秒 watchdog 不出画面跳下一间。

### 其它行为规则

- **移动网络弹窗**：检测到当前是移动网络（非 WiFi）时，播放前弹窗问「目前是移动网络是否继续播放」；**15 秒不回答按不同意处理**；拒绝后画面显示「移动网络下未播放\n点这里继续」，点它重新询问。
- **续播**（v6.3 修复，未真机验证）：从登录页/设置页/后台切回前台时，只要不是用户手动点暂停，就自动续播并回到原进度；`resumePending` + `resumeCheck` 看门狗反复确认同一视频真的在播。
- **音量归一**（v6.0）：`LoudnessProbe` 量前几秒音频 RMS/峰值，偏小声用 `LoudnessEnhancer` 给正增益（≤+12 dB 且峰值 ≤ -1 dBFS），偏大声给负增益；同一视频只算一次。
- **点击作者头像 → 作品列表**；**抖音搜索**：先出结果列表（封面/标题/作者/点赞数），点一条才进播放，退出滑回列表（B站搜索同样先列表后播）。
- **日志**：统一写设备存储根目录 `sherror/`（写不了退 `Download/sherror/`，再退应用外部/内部目录）；单文件 ≤ 2MB，`debug_*.txt` 最多保留最近 5 份；`cookie_*` 文件含真实 Cookie，**永不上传**；上传前 sanitize 打码 token/cookie 片段。
- **设置页**（`SettingsActivity`，「Cookie 登录」）：各平台登录状态卡片（已登录/未登录·请重新登录/未登录·游客，Cookie 项数、关键字段、刷新时间、日志文件名；登录/重新登录/清除；小红书入口由 `SHOW_XHS=false` 隐藏）；「调试日志」开关（**默认关**，开启后才写 `debug_*` 并自动上传）；「**立即上传日志**」按钮；状态行「已开启 · **待上传 N 份** · 最近上传：MM-dd HH:mm:ss / 尚无上传」+ 进度 + 失败原因，每秒刷新。

---

## 5. 日志与调试

### 目录与命名（`diag/Diag.java`）

- 目录优先级：`/storage/emulated/0/sherror/` → `Download/sherror/`（MediaStore）→ `Android/data/com.sanhe.sv/files/sherror/` → 内部 `files/sherror/`。
- 文件：
  - `crash_yyyyMMdd_HHmmss.txt` / `anr_yyyyMMdd_HHmmss.txt` / `error_vNN_yyyyMMdd_HHmmss.txt`（出错/卡死；含堆栈与最近日志）
  - `boot_vNN_yyyyMMdd_HHmmss.txt`（启动耗时阶段）
  - `debug_<频道>_vNN_yyyyMMdd_HHmmss.txt`（调试频道日志，默认开关关闭时不写；单文件 2MB 上限，sherror 里最多保留 5 个 debug 文件）
  - `login_fail_<平台>_vNN_yyyyMMdd_HHmmss.txt`（登录失败：URL + cookie 名，不含值）
  - `cookie_<平台>_v48_yyyyMMdd_HHmmss.txt`（Cookie 排查副本，**含真实值，只留本机，上传器明确排除**）
- 频道名（`Diag.dlog(channel, tag, msg)`）：`dy`、`ks`、`bv`、`xhs`、`wb`、`x`、`live`（直播）、`net`（网络状态/移动网络询问）、`play`（播放/续播/看门狗）、`app`、`audio`、`login`（登录流程 tag）。看一眼日志文件名/前缀就知道哪个环节出问题。

### 上传链路（`diag/LogUploader.java`，v6.6 改为单步直传）

App 没有 Today 账号令牌，不能直接写 Today Space，所以走 ntfy 中继：

1. v6.6 起**不再用 paste.rs**（真机日志显示大量「paste.rs 无响应或失败」，而 ntfy 本身能通）。App 把留一段日志正文直接塞进一条 ntfy 消息：
   `SLIDELOG2 ver=66 dev=机型 ch=频道 file=文件名[__partKofN] bytes=字节数 sha=sha256前24位\n<日志正文>`；
2. 频道在 `LogUploader.TOPIC` 常量里——**属于私有信道，不要写进文档/issue/提交信息**；
3. 助手侧：`curl https://ntfy.sh/<频道>/json?poll=1&since=all` 拉消息，筛 `SLIDELOG2`（旧版是 `SLIDELOG1 … url=https://paste.rs/…`，仍需抓链接），按分片 `file` 名合回整份 → `SpaceAction ingestBatch`（每批 ≤ 40 条、按 sha256 去重）转存进 Today 私有 Space「**上滑调试日志**」。

v6.6 规则：
- 待上传 = `sherror/` 下**所有 `.txt`**（排除 `cookie_*`），按修改时间旧→新，逐个串行，一轮最多 4 个；
- 正在写的 `debug_` 文件：空闲 10 秒或已达 48KB 才传快照，传完换新文件；
- 按行边界按 **UTF-8 字节**切片（每片 ≤ 3200 字节，ntfy 单条上限 4096 字节），片名 `<原名>__partKofN`；
- **只有 ntfy 返回带 `id` 的回执才算成功 → 删本地文件**；失败保留文件并指数退避（8s → 120s 封顶）；
- 失败原因写进设置页：`ntfy HTTP <码> 响应：<body 前120字>` 或 `ntfy 异常 <异常类名>: <消息>`；
- 设置页「立即上传日志」清掉退避立刻重扫（需先开「调试日志」开关）；上传前 sanitize 打码候选 token/cookie 片段；
- 频道从文件名猜：`debug_dy_v62_…` → `dy`；`login_fail_*` → `login_fail`；其它取第一个 `_` 前的前缀。

给接手的模型：查用户反馈时，先看 Today Space「上滑调试日志」最新入库的文件，或者让用户开调试日志后复现；**不要把 cookie_ 文件内容贴到聊天/仓库/提交里**。

---

## 6. 当前进度（截至 2026-12-31 00:57，v6.3 / commit d7c0119）

### 已完成（在源码里，v6.3 已出包 `202612310057v63.apk`）

- 多平台：抖音、快手、B站、微博（需登录）、X（需登录）；小红书入口默认隐藏（`SHOW_XHS=false`）。
- 底部平台图标行：**抖音与 B 站图标位置已对调**（显示顺序 bv, ks, dy, wb, x）。
- 日志上传器重写（全前缀扫描 sherror、分批串行、分片、回执后删本地、指数退避）；设置页「立即上传日志」按钮 +「待上传 N 份」+ 进度/失败原因。
- 从登录页/设置页返回前台自动续播（`resumeCheck` 看门狗）。
- 直播清晰度菜单：按线路分组、组内按分辨率去重、当前档高亮、顶部「线路一/线路二」切换（单线路不显示）、切线路保持同名清晰度、直播换流/点播保留进度。
- X 登录 WebView：拦截 `intent://` / `twitter://` 等 deeplink、多时间点重查 `auth_token`、加载失败提示条 + 重试 + 「检测登录」+「粘贴 Cookie」兜底。
- 历史已做（v5.x~v6.2）：作者作品页、抖音搜索先列表后播、评论区改版、横屏上下模糊倒影、清晰度改菜单、左右列可上下滑、响度归一、调试日志开关、直播秒播 + 失败明确原因 + channel live、直播失败重试、微博/X 接入、启动耗时 boot 日志、剪贴板链接直达播放等。

### 尚未做 / 未验证（下一版优先）

1. **小红书游客恢复**（未写进代码）：`SHOW_XHS` 仍为 false。目标：不登录也能刷/播——用**桌面 Chrome UA** 打开笔记页直接读 `<video>` 地址（`XhsApi/HtmlResult` 已有雏形），或**纯 HTTP 解析页面 `__INITIAL_STATE__`**；登录弹窗可自动关闭后继续播放；推荐流用游客身份单独取；请求带 Referer，媒体走 `xhscdn.com`。之前登录账号已被 300011 风控，别再用登录账号接口。
2. **微博游客网页直取**（未写进代码）：`WeiboWebFeed` 目前依赖已保存的登录 Cookie；用户确认 `https://m.weibo.cn/` **未登录也能播视频**。目标：游客身份打开 m.weibo.cn，从页面 SSR 数据或拦截它自己发出的接口响应取流（`WeiboApi` 直连未登录返回 `ok:-100`）。视频直链形如 `https://f.video.weibocdn.com/o0/xxx.mp4?label=mp4_hd&template=...&Expires=...&ssig=...`，**带 Expires/ssig 会过期，播放必须带 Referer（`https://m.weibo.cn/`）和 UA**，过期需重新解析。
3. **X 登录仍可能白屏**（v6.3 已加修复但**真机未验证**）：用户反馈输入安全码后白屏、`auth_token` 未拿到；需装 v6.3 后用 `debug_x_*` / `login_fail_x_*` 日志确认 deeplink 拦截与延时检测是否生效；X 必须开 VPN，且「使用 Google/Apple 登录」在 WebView 里会被拦，只能用账号+密码+安全码，或浏览器登录后「粘贴 Cookie」。
4. **日志上传器 v6.3 真机未验证**：仍需用户装新包后确认 Today Space「上滑调试日志」能收到 v63 的全部前缀文件并入库。
5. **续播修复真机未验证**：从登录页/设置页切回来是否不再卡帧，需要日志 `play` 频道的 `resumeCheck` 确认。

### 不要做的事（用户已明确否决）

- **不要加弹幕**（用户：「不加了」）。
- **不要做 6vdy / xb6v 两个站点的解析**（用户叫停）。
- **不要生成 HTML 调研报告/报告文件**，结论直接聊天说要点。
- 不要推送 APK / keystore / cookie / token；不要输出额外 txt/README 交付文件。

---

## 7. 已知坑

- **小红书登录账号 300011 风控**：接口返回账号异常，网页还会弹登录框；换号登录要先清 App 与 WebView 的旧 Cookie（v6.1 有「重新登录=清 Cookie」），但更稳的是走游客网页路线（见上）。
- **微博游客 API `ok:-100`**：`getIndex?containerid=102803` 未登录被拒；用户实测 m.weibo.cn 网页未登录能播，所以要走网页 SSR/截流，别死磕接口。
- **X 必须 VPN**：App 内 WebView 第三方登录（Google/Apple）受限；登录完成跳 `intent://`/`twitter://` 曾导致白屏；安全码提交后 `auth_token`/`ct0` 是异步写入的，要延时多次检查。
- **环境没有真机、没有 adb**：不能实机安装、抓 logcat、截屏验证；所有 UI/播放/上传改动只能编译+静态核对，交付时如实标注「未验证」。
- **快手**：搜索和评论经常触发滑块验证码，游客不可用。
- **抖音**：未登录时搜索不可用（`DyLogin.isReady` 判断，已登录且检测通过才有放大镜）；推荐流游客可刷。
- **B站**：接口有 WBI 签名/风控（`BiliApi`），游客可搜；播放地址有时效，过期靠 `UrlRefresh`。
- **直播清晰度**候选与 URL 必须一一对应才能切（B站多 CDN 同画质时不提供切换菜单）。
- **构建**：`build.sh` 路径写死 `/tmp`；源码改动后要手动同步到 `/tmp/app` 再编；`git status` 里别把构建产物带进去。
- **公开仓库**：仓库是 public，任何写入的文档、提交信息、代码注释都不能出现真实 Cookie / token / 私有频道名 / 手机号等敏感值。

---

## 8. 用户沟通偏好

- 中文、短句、直接说结论和下一步；不要客套和长篇报告。
- **耗时任务先给时间预估**，过程中持续汇报进度或卡住的原因（用户对长时间没产出会直接不满）。
- 做不到或卡住要**如实说**，例如「这一版没做进去，暂时没有新包」，不要假装完成；没在真机上验证的要说「未验证」。
- 发版时告诉用户：APK 文件名、大小、SHA-256、这一版改了什么、哪些还没验证、GitHub commit、**以及是否已自动 adb install 成功**。
- 用户会直接发日志截图/链接/机型信息，回复要具体到「哪个环节、为什么、下一步怎么改」。
- 额外规则（来自长期记忆）：不输出 txt/README 附件；调研不发 HTML 报告；额度剩约 1% 先推 GitHub 再停工；每次出新 APK 同时推源码到 `main`；每次出新 APK 同步 Downloads 后自动 adb install -r 装到用户手机并回报安装结果（2026-12-31 起）。
