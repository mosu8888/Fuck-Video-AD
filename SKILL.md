---
name: shanghua-app
description: 「上滑」安卓短视频聚合 App（仓库 mosu8888/Fuck-Video-AD，包名 com.sanhe.sv）的开发接手手册：项目结构、构建出包、界面规格与用户偏好、日志上传链路、当前进度与待办、已知坑。任何模型/开发者接手这个项目前先读完本文件。
---

# 上滑 App 开发接手手册（SKILL）

> 仓库：https://github.com/mosu8888/Fuck-Video-AD （public，分支 `main`）
> 包名：`com.sanhe.sv` ｜ 当前版本：**v17.791**（versionCode 269；六个视频源入口：抖音/快手/B站/腾讯视频/微博/星光4K，小红书入口图标去掉但分享解析保留，看直播入口已移除；底栏当前源图标居中、点击打开视频源面板，清屏按钮在源图标右侧，分类按钮已删除并永久隐藏；自动滑与清屏记住开关；长按画面 2.5 倍速；抖音/小红书视频与图文优先无水印下载，B站优先 DASH 1080P 合成下载；剪贴板可解析抖音/快手/B站/小红书/微信视频号链接（插入视频不被 ready-race 跳走、超时 12s；小红书多图按图文、播放压缩流优先下载原片优先），图文全屏浏览（三页回收跟手滑、预加载不闪、Matrix 缩放、下载纯图标）；腾讯广告卡片过滤；远程日志自动保留最新 20 个；响度目标 -14 LUFS + 实时压缩器；Wi-Fi 预取提前 8 条、4 并行，大文件预取头部 8MB；在线日志走用户配置的 GitHub 私有仓库，`cookie_*` 永不上传；改完代码先出菜单问是否出包，代码等用户说上传再推并连 `skills/` 一起上传）｜ 最近远程提交：`67f9ead`（2027-01-01，Asia/Shanghai）
> 本文件是项目的「长期记忆」：需求口径以这里为准，改代码前先核对「用户偏好与界面规格」和「不要做的事」。

---

## 1. 项目是什么

一个安卓竖屏短视频聚合 App（纯 Java + Android 框架 View，无 Gradle、无 AndroidX、无第三方依赖）。
打开就是全屏视频，**上下滑换下一条**；底部当前源图标打开视频源面板切换来源。

- 平台（`MainActivity.PLATFORMS`）：`dy` 抖音、`ks` 快手、`bv` B站、`xhs` 小红书、`tx` 腾讯视频、`wb` 微博；`xhs` 入口图标已去掉（`Cookies.SHOW_XHS=false`），分享链接解析保留。X 源已从底栏移除，相关旧代码不代表当前入口。
- 底部形态：只显示当前源图标居中，点击打开视频源面板，面板按 B站、快手、抖音、小红书、腾讯视频、微博顺序显示其他源；清屏按钮在当前源图标右侧。分类按钮代码仍在但永久隐藏，不要恢复。
- 能力：五源推荐流入口（小红书只保留分享链接解析；腾讯广告过滤、会员内容只播服务端试看片段并提示）、上下滑跟手回弹与预取、自动滑、清屏、长按 2.5 倍速、点按暂停、进度拖动、双指缩放、手动横屏与模糊倒影、作者主页、喜欢列表、抖音评论、B站/抖音搜索、图文全屏浏览、剪贴板链接解析（抖音/快手/B站/小红书/视频号）、下载（抖音/小红书优先无水印，B站优先 DASH 1080P 合成）、响度均衡、崩溃/卡死/调试日志。
- 账号：默认游客；各平台可在「我的 → Cookie 登录」（`SettingsActivity`）里用 WebView 网页登录并保存 Cookie（只存本机 SharedPreferences，也在 sherror 留一份排查副本）。微博走游客网页推荐流但可能受风控影响；小红书游客推荐流受登录限制，分享链接解析更稳定。
- `AndroidManifest.xml`：minSdk 24，targetSdk 34，`usesCleartextTraffic=true`，`requestLegacyExternalStorage=true`。

### 源码结构（`src/com/sanhe/sv/`）

| 路径 | 职责 |
| --- | --- |
| `SvApp.java` | Application 入口，初始化 Diag / 日志上传 |
| `ui/MainActivity.java` | 主界面：底部平台图标行（v8.6：一排 6 源图标直接点击切换，46dp 图标 / 52dp 格 / 总宽 312dp / 栏高 72dp / 当前源放大 1.28x 且 alpha 1、其余 alpha 0.5 / 无白框无选中环 / 加载圈与暂停标记跟随当前格 / 距底 8dp）、启动页、剪贴板链接近来即播、切前后台 |
| `ui/FeedPage.java`（~4560 行，核心） | 单个平台页签的全部界面与播放逻辑：左右按钮列、头像胶囊、标题框、进度条、清晰度菜单、倒影、续播、移动网络询问、很赞/垃圾、评论入口、下载、直播切换 |
| `ui/SettingsActivity.java` | 「Cookie 登录」页（各平台登录/重新登录/清除，v7.5 起未登录卡片排最上面、已登录往下排，登录/清除后回来自动重排）+「调试日志」开关；v6.9 起已删「立即上传日志」按钮/待上传状态等日志上传入口（上传仍由 `Diag` 自动触发，见第 5 节） |
| `ui/WebLoginActivity.java` | 各平台网页登录 WebView，登录成功后自动抓 Cookie 保存；X 为 App 内 WebView（v7.3：桌面 Chrome UA、第三方 Cookie、混合内容、拦截第三方登录后跳回 x.com、控制台+按钮诊断日志、只认 `auth_token`、无浏览器登录按钮、粘贴 Cookie 作兜底） |
| `ui/SearchActivity.java` / `ui/BvSearchList.java` | 搜索页；B站、抖音搜索结果列表（先列表后播放） |
| `ui/AuthorActivity.java` / `ui/WorksList.java` | 作者主页与作品列表（点头像进入） |
| `ui/LikedActivity.java` | 本地「喜欢」列表与回放 |
| `ui/CommentsDialog.java` | 评论面板（v7.8：底部滑入滑出动画 + 遮罩渐显渐隐 + 下拉手势关闭；点头像/用户名进作者页） |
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
| `diag/LogUploader.java` | 日志上传器（v6.6 改单步直传 ntfy 正文，见第 5 节；设置页手动入口 v6.9 已删，靠调试开关自动触发） |
| `media/LoudnessProbe.java` | 响度均衡：K 加权综合响度 LUFS（目标 -16 LUFS，增益上限 +6 dB、下限 -20 dB）；v8.4 起 ≤30s 单段采样短片按 400ms 窗生成动态响度包络（相邻节点差 ≤3dB），长片/多段走整条增益 |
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

> **2026-12-31 新环境（已实测编出 v8.6 APK）**：原 `/tmp/tools` 环境已不存在，`sdkmanager` 过不了代理，改直下组件包。持久路径：JDK 17 在 `~/workspace/tools/jdk`，SDK 在 `~/workspace/tools/sdk`（platforms/android-34、build-tools/34.0.0、platform-tools），ECJ 在 `~/workspace/tools/dl/ecj.jar`，构建脚本 `~/workspace/tools/build-fva.sh`（等价于 `build.sh` 但路径指向新环境，产物 `~/workspace/tools/build/final.apk`）。
"> **编码铁律（2026-12-31 踩坑）**：ecj 必须带 `-encoding UTF-8`，否则在非 UTF-8 locale 下源码中文全变乱码（v8.6 新签名包实测左右列标签全是 �，v8.7 已修复并验证 dex 无替换字符）。
> **签名警告（2026-12-31 已核实）**：旧 keystore 找不回——`C:\Users\zhiwen\.android\` 只有 adbkey、没有 debug.keystore，`C:\Android`、桌面、Downloads、文档、D:\software 均无 .keystore/.jks，旧云端沙箱 `/tmp/build/debug.keystore` 已清空。新包签名与手机已装 v8.6 不一致（旧包 `202612311139v86.apk` 证书 SHA256 `f8911bc6…f3d`），**不能覆盖安装**。
> **根治（已落地）**：固定 keystore `shanghua.keystore`（证书 SHA256 `fbcb6519…0fe`），VM 副本 `~/workspace/tools/shanghua.keystore` + 用户电脑备份 `C:\Users\zhiwen\.android\shanghua.keystore`，**不提交 Git**；构建脚本强制使用它，缺失直接报错，绝不自动生成新钥匙。
> **安装铁律**：安装前先比对手机已装版本与新 APK 的签名指纹，不一致就停下报告，**绝不自动卸载**。
> **换签名兜底（用户 2026-12-31 定）**：已装的是 debug 包，可 `adb shell run-as com.sanhe.sv` 把 `shared_prefs` 里的 Cookie/点赞数据备份出来，卸载装新包后再写回去，损失远小于从头来。执行前先确认手机连通与备份完整，再卸载。

> 换机器/换模型接手时：这些 `/tmp/tools`、`/tmp/dl/ecj.jar`、`/tmp/app` 是临时环境，不会跟着仓库走。需要自备 JDK 17+、Android SDK cmdline-tools（装 platform 34 与 build-tools 34）、下载一份 `ecj.jar`，或者改 `build.sh` 里的路径变量（建议改成相对脚本目录，便于别人直接用）。
> 标准 `build.sh` 用法：`ANDROID_HOME=... ECJ_JAR=... ./build.sh`（仓库根目录的脚本为当前工作机版本，路径写死为 `/tmp` 下）。

### 出包步骤（每次发版照做）

1. 改 `AndroidManifest.xml`：`versionName` 小版本 +0.1（当前 `10.0`，下一版 `10.1`），`versionCode` **+1**（当前 `99`，下一版 `100`；注意历史上有跳号，如 7.1 有 66/68 两次、7.5=72 直接跳 7.8=76，不要用公式推算，以 manifest 现值为准 +1）。
2. 把最新源码同步到 `/tmp/app`（`AndroidManifest.xml`、`build.sh`、`res/`、`src/`，不带 `.git`），执行 `bash build.sh`，确认输出 `final.apk` 且构建无报错。
3. 用 `aapt2 dump badging` / `apksigner verify` 核对包名、versionCode、versionName、签名。
4. 重命名为 **纯数字时间戳 + `v` + 版本号** 的 APK 文件名：时间戳取本机时间 `yyyyMMddHHmm`，版本号取 versionName 去掉小数点（`8.6` → `v86`）。例：`202612310337v86.apk`。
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
- **commit 规范**：单行中文，`v8.6: 摘要`（后接本次改动，分号分隔要点）。历史示例：
  - `v8.6: 删掉底栏文件夹按钮，底栏改回一排全部源图标(6格)直接点击切换，当前源放大变亮、其余半透明；加载圈/暂停标记跟随当前格；versionCode 178 / 8.6`
  - `v8.2: 上滑即播(下一条预取完成即预热播放器、未下完用本地回环流边下边播、当前条下载最高优先级、并发降为2)、上滑→首帧耗时日志、切换横屏按钮移到点赞正上方纯图标、底栏去白框只留居中图标、左列看直播/我的/下载合框; versionCode 178 / 8.2`
- 调研/排查结论**直接在聊天里说要点**，不生成 HTML 报告（用户：「后面不用发报告给我了」）。
- 没有真机、没有 adb：任何“真机运行效果”都不要说成已验证，要明确说「未验证，需装机后看日志/反馈」。

---

## 4. 用户偏好与界面规格（接手必读，改 UI 前逐条对照）

### 布局总览（竖屏）

- **底部平台图标行**（`MainActivity`，v8.8 现行）：**只留抖音图标居中**（46dp、放大 1.28x、栏高 72dp、距底 8dp、无白框无选中环），其余源图标收进文件夹：点抖音图标弹出面板（全部 6 源横排、当前源高亮边框、背景模糊），点面板图标切换源，点面板外/返回取消并续播。加载圈/暂停标记贴居中抖音图标。历史形态（一排 6 图标直切等）已废弃。
- **右侧列（`likeBar` + `fixedBar`）**：从上到下 **很赞、评论、垃圾**，整体带细线框；随视频滑动的只有「很赞/评论」的副本，真实按钮固定在根层不动（左右列上也能上下滑切视频）。**「垃圾」点击后提示「不推荐」**（v7.8 用户要求改的，应用内小气泡显示在点赞图标正上方，和「赞啦」同款；旧文案「不再推荐」已废弃）。评论按钮目前只在小抖（dy）显示（小快只有 很赞/垃圾/我的/下载）。
- **左侧列（`leftBar`）**：从上到下 **清晰度「切换」**（仅直播且多档时出现，紧贴「看直播/看视频」正上方，同款圆角框/图标/字号）→ （看直播入口 v17.63 已移除）**我的** → **下载**（v8.2 起「我的/下载」回到左列与「看直播」合框，底栏不再放这两个按钮）。左侧列只在竖屏显示。左右两列按钮底边与底栏底线对齐（v7.3）。
- **头像胶囊（灵动岛）**：中间偏下的全圆角黑底胶囊，高 34dp，左侧 24dp 圆形头像 + 7dp 间距 + 作者名，左右内边距各 5dp；**点击作者头像/胶囊进入作者作品列表**（`AuthorActivity` / `WorksList`），作品页里点头像返回作品列表。
- **进度条**：画在头像胶囊内部底边，两端各内缩 13dp；**视频真正画出第一帧后**才 250ms 渐显（加载中/黑屏不显示）；横向拖动画面可拖进度。直播不显示进度条。
- **标题框**：在胶囊下方；默认折叠**最多 3 行**（超出省略号，v7.4；预滑 peek 页同步），点一下展开全文（可上下拖滚动），再点收起；长按只复制标题。长按作者名只复制作者名，提示「文字已复制」+ 轻微震动。
- **横屏**：**手动切换**（v8.0 取消自动旋转）：只有横屏画幅视频才在点赞正上方显示纯图标「切换横屏」圆按钮（v8.1/v8.2），竖屏视频隐藏且自动回竖屏；横屏时按钮挪到屏幕最左侧居中。切换有过渡动画（v8.4）。视频等比完整显示不裁切；视频**上方和下方各一面高斯模糊倒影**（`VideoReflectionView`，对称、逐帧刷新；v7.8 倒影区加高为 0.55 倍画面高/92% 留白，v8.0 加宽；v7.9 双指放大时淡出并停掉倒影，点「还原」或缩回 1x 后淡入恢复），左右列与标题让位。
- **评论区**（`CommentsDialog`）：标题 `评论(N)` 居中、**没有关闭按钮**（点外部/返回/下拉手势关闭，v7.8 底部滑入滑出 + 遮罩渐显渐隐）；每条评论左侧圆形头像（无头像用首字色块），点头像/用户名打开作者主页；面板为圆角卡片。打开评论暂停、关闭续播（v8.0）。

### 清晰度（直播 & 点播）

- 点「切换」**弹菜单**，不再直接循环；菜单标题「清晰度」，**当前档位高亮**，点某项才切换并关菜单，点外部/返回 = 取消不切。
- **按线路分组**：多条播放线路时，菜单顶部出现「线路一 / 线路二 …」切换行（当前线路高亮，单线路不显示线路行）；每个清晰度档位只出现一次（组内按分辨率去重）。
- 切线路时尽量保持同名清晰度（新线路没有同名档就取它最高一档）；直播直接换流，点播保留播放进度。
- 「切换」按钮只在直播、且不止一个清晰度时显示（点播不走这个菜单）。
- 直播默认起播档：v6.1 起「秒播」——取第一条线路里**最低码率档**先起播（列表由高到低，取最后一档；只有两档时就等于第二档），高清档留在后面进房后可在菜单切。更早的 v5.0 规则（「第一档挪到末尾、第二档成 index 0」）已被 v6.1 取代，别回退。
- 加载失败自动尝试其余候选线路；未缓存直连首档 3.5 秒不出首帧即换下一档（v8.3，原 10 秒）；直播每档 3.3 秒、最多换 3 档、watchdog 12.5 秒不出画面跳下一间（v8.5），并记首帧耗时日志。

### B站最高清晰度（v17.4）

- 游客态 `platform=html5` 只给 720P 单文件（`accept_quality=[64,16]`）。**播放**用这条：自带音轨，MediaPlayer 直接可播。
- `platform=pc&fnval=4048&fourk=1&try_look=1` 返回 DASH，视频轨可到 **1080P**（id 80 / H.264 codecid=7），音频轨是一条独立 AAC。
- `net/BiliApi.hiQuality()` 解析出最高清视频轨 + 最高码率音频轨；`data/DashMux.java` 负责下载两条轨并用 `MediaMuxer` 合成一个普通 mp4（**无水印**）。
- 预取器（`data/Prefetcher.fetchBiliDash`）与下载（`data/Downloader.saveBiliBest`）都走这条；合成失败自动回退单文件 720P。
- 剪贴板 B 站链接解析（`net/ClipLink.resolveBv`）与链接刷新（`net/UrlRefresh`）也按最高清取值。

### 其它行为规则

- **移动网络弹窗**：检测到当前是移动网络（非 WiFi）时，播放前弹窗问「目前是移动网络是否继续播放」；**15 秒不回答按不同意处理**；拒绝后画面显示「移动网络下未播放\n点这里继续」，点它重新询问。
- **续播**：从登录页/设置页/后台切回前台、切平台回来时，只要不是用户手动点暂停，就自动续播并回到原进度（v6.8 修切平台+后台返回续播，`onHide` 仅对可见页重算 `bgWasPlaying`）；`resumePending` + `resumeCheck` 看门狗反复确认同一视频真的在播。打开评论暂停、关闭续播（v8.0）。
- **响度均衡**（v6.0 起，v8.4 动态化）：`LoudnessProbe` 算 K 加权综合响度 LUFS（目标 -16 LUFS，增益 +6/-20 dB 限幅）；≤30s 短片按 400ms 窗生成动态包络随播放进度调整，长片走整条增益；音频探测失败记明细日志。同一视频只算一次。
- **长按倍速**：长按画面 2.5x，提示「2.5x 倍速播放中」必须可见（v8.4）；倍速期间上下滑不响应，松手恢复；合成 `ACTION_CANCEL` 不能当松手（v8.5 修复）。
- **上滑即播与起播日志**（v8.2/v8.3）：下一条预取完成即预热播放器，未下完用本地回环流边下边播，当前条下载最高优先级、预取并发降为 2；记上滑→首帧耗时，首帧 >1.5s 记 `SLOW firstFrame` 到 `debug_<platform>`（含路径/换档/原因），后台回来接播不误记；播放卡顿记 `[stall]` 到 `debug_app`（v8.4）。
- **点击作者头像 → 作品列表**；**抖音搜索**：先出结果列表（封面/标题/作者/点赞数），点一条才进播放，退出滑回列表（B站搜索同样先列表后播）。
- **日志**：统一写设备存储根目录 `sherror/`（写不了退 `Download/sherror/`，再退应用外部/内部目录）；单文件 ≤ 2MB，`debug_*.txt` 最多保留最近 5 份；`cookie_*` 文件含真实 Cookie，**永不上传**；上传前 sanitize 打码 token/cookie 片段。
- **设置页**（`SettingsActivity`，「Cookie 登录」）：各平台登录状态卡片（已登录/未登录·请重新登录/未登录·游客，Cookie 项数、关键字段、刷新时间、日志文件名；登录/重新登录/清除；小红书入口已打开；**未登录卡片排最上面、已登录往下排**，v7.5）；「调试日志」开关（**默认关**，开启后才写 `debug_*` 并由 `Diag` 自动触发上传）。**v6.9 起设置页已删日志上传入口**（无「立即上传日志」按钮、无待上传状态行），不要再加回来；注意设置页文案写「不会上传到任何地方」，但代码里开调试日志仍会自动上传，两处口径不一致，改动前先和用户确认。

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
- 失败原因记录为：`ntfy HTTP <码> 响应：<body 前120字>` 或 `ntfy 异常 <异常类名>: <消息>`（v6.9 后设置页不再展示上传状态，只能看日志）；
- 设置页手动入口已删（v6.9），上传只靠开「调试日志」开关后自动触发；上传前 sanitize 打码候选 token/cookie 片段；
- 频道从文件名猜：`debug_dy_v62_…` → `dy`；`login_fail_*` → `login_fail`；其它取第一个 `_` 前的前缀。

给接手的模型：查用户反馈时，先看 Today Space「上滑调试日志」最新入库的文件，或者让用户开调试日志后复现；**不要把 cookie_ 文件内容贴到聊天/仓库/提交里**。

---

## 6. 当前进度与历史记录（当前公开版本 v17.4 / commit 67f9ead；以下含历史版本记录，冲突时以本文件顶部、README 与源码为准）

### 已完成（v6.4 ~ v8.6，源码为准）

- **底栏形态（当前）**：只显示当前源图标居中，点击打开视频源面板切换，清屏按钮在源图标右侧；v8.6 的一排 6 源图标直切等旧形态均为历史记录，不要回退。
- **小红书入口已恢复**（v6.6，`SHOW_XHS=true`，底栏 6 格，桌面 UA 升 Chrome/131，游客 + Cookie 都走 `XhsApi`）。
- **小红书视频流现状（v16.19 实测，2027-01-01）——入口能用，但游客拿不到视频**：
  - 底栏切到「小红」正常：`sourceMenu -> xhs`、`create page xhs`、`load want=6 platform=xhs` 都出现，说明入口和页面都通。
  - **失败点在取流**，日志固定三行：`[guest] imported guest cookie accepted (a1+webId)` → `[fetch] redirect 302 -> /login` → `[guest] state feed refused (...)`。原因是 `requireLogin()` 里 v10.6 加的「有 `a1=` + `webId=` 就放行」让游客 Cookie 走进了 SSR 分支，而 `/explore` 对游客 302 回 `/login`，SSR 里没有 `noteCard` / `masterUrl`，`parseState()` 必然 0 条 → 抛 `XhsError("小红书要求重新登录")`。
  - **实测结论（HTTP 直连，游客态）**：`/explore` → 302 → `/`；`/` 首页 200 但 `__INITIAL_STATE__` 只有 `global.appSettings`，无 `noteId`/`xsecToken`/`masterUrl`；`/search_result` → 200 但 state 同样只有配置（笔记是客户端异步拉的）。带 `a1+webId` 与不带结果一致。**游客已经拿不到 SSR 视频数据，纯 HTTP 无解。**
  - **Web 签名已跑通（供后续参考）**：`a1` 是前端 JS 造的（`hex(ts)+30位随机+"50"+"000"+crc32` 截 52 位，`webId=md5(a1)`），服务器只下发 `acw_tc`/`abRequestId`；自己造 `a1` 后 `X_S.py` 能生成合法 `x-s`（364 字符）/`x-s-common`（1324 字符，需 80 个指纹字段）+`x-t`。带正确签名请求 `/api/sns/web/v1/feed`、`/v1/homefeed` → **200 + `{"code":-101,"msg":"无登录信息或登录信息为空"}`**；签名错误才 406（`{"code":-1}`）。**即签名这道关能过，卡在登录态：`web_session` 必须登录才能拿到，游客无解。**
  - **仍未验证的方向**：只能靠隐藏 WebView 里页面自己的 JS 发 `/feed`（页面会带签好的 `x-s`），我们截响应。已加代码：`__xhsSignReady()` 轮询 `window.mnsv2`（新版签名函数，老的 `_webmsxyw` 已不存在）、`__xhsOpenNote()` 让 state 有笔记时点进第一条详情触发 `/feed`、`stateHasNotes()` 替代永远不命中的 `stateHasVideo()`、`want()`/`onResponse` 放宽接 `items`/`masterUrl`、`parseText` 加 `toItemFromDetail()` 解 `data.items[].note`。**但日志里从未跑到过这一段**（`signready`/`captured kind`/`guest webview` 三个新日志全 0 次），因为上面那条 Cookie 放行逻辑把流程挡在了前面。下一步：去掉/修正「游客 Cookie 直接放行」，让 `tryGuestWeb()` 有机会执行，再看 `signready` 是否为 `ok`。
  - **v16.19 改动（本次）**：①
equireLogin() 删掉「有 a1+webId 就放行」分支 —— 那条放行让游客 Cookie 直接进 SSR 分支，SSR 拿不到东西就抛登录错，	ryGuestWeb() 永远执行不到；现在统一抛「无登录态」，由 eed() catch 走 	ryGuestWeb()。② 游客模式 WebView 起始 URL 从 /（无笔记）改成 /search_result?keyword=...&source=web_search_result_notes（游客 200 且无登录墙，会异步拉笔记）。③ 触发点从「state 里有笔记」改成「DOM 里出现 section.note-item / .note-item / .cover 卡片」，每 2.5s 探测一次，出现即调 __xhsOpenNote() 点详情触发带签名的 /api/sns/web/v1/feed。④ 	ryGuestWeb() 解析同时试 data.items（/feed 详情）与 data.feeds（/homefeed）。**验收日志看三行**：[guest] no login state -> try guest webview first、[Diag] domcards N + [Diag] openNote clicked N/M、[Diag] signready ok + captured kind=feed。
- **剪贴板分享链接（v16.19 实测，2027-01-01）——小红书/抖音链接直接播放，图文走图片展示**：
  - **小红书游客态唯一可用入口：Android UA 走分享页 SSR。** 桌面 UA 开 discovery/item/<id>?xsec_token=... 会 302 到 /login；换成 Android UA 同一个 URL 直接 200，__INITIAL_STATE__ 里带完整 
oteData（
oteData.data.noteData：	ype/imageList/ideo.media.stream.h264[0].masterUrl/user/interactInfo）。这条链纯 HTTP，不需要 WebView/签名/登录。
  - **必须带 xsec_token**：从 xhslink.com 短链 302 的 Location 里取（短链本身 302 到 login 但 redirectPath 带 note id + token；或长链里的 xsec_token=）。没有 token 时页面 404 error_code=300031 当前笔记暂时无法浏览。
  - **state 不是标准 JSON**：含 undefined/
ew Set(，解析前要清洗（同 XhsApi.parseState 的 replace 串）；顶层是 
oteData 不是 
ote。
  - **视频笔记的 imageList 是封面帧**（10 张），不是图文；只有 	ype != "video" 才当图文笔记，否则会误判成图文。
  - **图文展示** ui/ImageNoteDialog.java（v16.19 新增）：全屏看图，上一张/下一张/下载/关闭，顶部计数。
  - **下载规则**：单张直接下；多张弹「下载当前图」/「下载全部图」。Downloader.downloadImage(ctx, it, url, name, cb) + uildImageName(it, index, total)；图片名 平台_作者_时间_N.jpg。
  - **抖音图文**：DouyinApi.parseAweme 之前遇到 images 直接返回 null（跳过），v16.19 改为 parseImageAweme 解析成 Item.images（playUrl 留空）。
  - **Item 新增 field**：List<String> images、int imageIndex、isImageNote()；	oJson/fromJson 已带上。
  - **播放入口**：MainActivity.checkClipboard 里 it.isImageNote() → ImageNoteDialog.show，否则走 PlayDialog.show（已放开 xhs）。
  - **已知未验证方向**：推荐流（/explore、/homefeed、/search/notes）游客全部 -101 无登录信息，签名合法也过不去；只有分享链接这条路能走。
- **日志上传改单步直传 ntfy**（v6.6，SLIDELOG2，见第 5 节）；**设置页删日志上传入口**（v6.9，只留调试日志开关，上传自动触发）。
- **X 登录改回 App 内 WebView**（v7.3，桌面 Chrome UA/第三方 Cookie/混合内容/拦截第三方登录跳回 x.com/只认 `auth_token`/粘贴 Cookie 兜底；v6.5 的屏蔽第三方登录与「推荐粘贴 Cookie」选择页已被取代）。
- **登录页**：底栏提示在上、按钮在下（v6.4）；平台卡片未登录排最上面（v7.5）。
- **作者页**：头部重做、分类筛选（v6.7/v6.8）、头像圆形修复（v7.0）、去掉「喜欢」tab 只留居中「作品」（v7.8）；评论点头像/用户名进作者页（v6.8 修复）。
- **评论**：分隔线、底部滑入滑出 + 下拉关闭（v7.8）、打开暂停关闭续播（v8.0）；切平台/后台返回自动续播（v6.8）。
- **播放**：6 条并行预加载先 ready 先播（v8.0）、上滑即播 + 预热 + 回环流边下边播 + 并发降为 2（v8.2）、慢起播 `SLOW firstFrame` 日志与首档 3.5s 换档（v8.3）、`[stall]` 卡顿日志走 `debug_app`（v8.4）、长按 2.5x 提示可见与 `ACTION_CANCEL` 修复（v8.4/v8.5）、暂停/播放按钮缩放动效（v8.5）。
- **横竖屏**：取消自动旋转，手动「切换横屏」纯图标按钮在点赞正上方，仅横屏画幅视频显示（v8.0~v8.2），切换过渡动画（v8.4）；倒影加高加宽、放大时淡出（v7.8~v8.0）；双指缩放改视图属性变换（v7.8）。
- **响度**：动态响度均衡（v8.4，LUFS 目标 -16，短片 400ms 窗包络）。
- **直播**：每档 3.3s、最多换 3 档、watchdog 12.5s、首帧耗时日志（v8.5）；清晰度菜单按线路分组去重（v6.3）。
- **其它**：标题折叠最多 3 行（v7.4）、「赞啦」/「不推荐」应用内气泡（v7.8）、左右列与底栏底线对齐（v7.3）、抖音图标换发光音符、水母图标（v8.4/v8.5）。

### 尚未做 / 未验证（下一版优先）

1. **v8.4~v8.6 真机效果未在本文档确认**：底栏 6 格直切、直播换档节奏、长按倍速修复、动态响度、横竖屏过渡，都需装机后看用户反馈和 `debug_*` 日志（`SLOW firstFrame`、`[stall]`、直播首帧耗时）再下结论，不要说成已验证。
2. **微博游客网页直取**（仍未写进代码）：`WeiboWebFeed` 目前依赖已保存的登录 Cookie；用户确认 `https://m.weibo.cn/` **未登录也能播视频**。目标：游客身份打开 m.weibo.cn，从页面 SSR 数据或拦截它自己发出的接口响应取流（`WeiboApi` 直连未登录返回 `ok:-100`）。视频直链带 `Expires/ssig` 会过期，播放必须带 Referer（`https://m.weibo.cn/`）和 UA，过期需重新解析。
3. **X 登录真机验证**：v7.3 改回 App 内 WebView 后是否还白屏、`auth_token` 能否稳定拿到，需 `debug_x_*` / `login_fail_x_*` 日志确认；X 必须开 VPN，第三方登录（Google/Apple）在 WebView 里会被拦，只能账号+密码+安全码，或「粘贴 Cookie」兜底。
4. **小红书游客稳定性**：入口已开，但游客推荐流/播放是否长期可用、会不会触发风控，未确认；之前登录账号已被 300011 风控，别再用登录账号接口硬刷。
5. **日志上传口径不一致**：设置页文案写调试日志「不会上传到任何地方」，但开开关后 `Diag` 仍自动触发 ntfy 上传。改文案或改行为前先和用户确认，不要擅自二选一。
6. **死代码清理**（可选）：`MainActivity.showSourceMenu()` 及相关字段、`srcBtn` 已无调用方；清理属于重构，先确认底栏形态不再回退再动手，并单独出一个版本验证。

### 不要做的事（用户已明确否决）

- **不要加弹幕**（用户：「不加了」）。
- **不要做 6vdy / xb6v 两个站点的解析**（用户叫停）。
- **不要生成 HTML 调研报告/报告文件**，结论直接聊天说要点。
- 不要推送 APK / keystore / cookie / token；不要输出额外 txt/README 交付文件。

---

## 7. 已知坑

- **小红书登录账号 300011 风控**：接口返回账号异常，网页还会弹登录框；换号登录要先清 App 与 WebView 的旧 Cookie（v6.1 有「重新登录=清 Cookie」）。入口 v6.6 已恢复（游客 + Cookie 走 `XhsApi`），游客稳定性未确认。
- **微博游客 API `ok:-100`**：`getIndex?containerid=102803` 未登录被拒；用户实测 m.weibo.cn 网页未登录能播，所以要走网页 SSR/截流，别死磕接口。
- **X 必须 VPN**：v7.3 起 App 内 WebView 登录（桌面 UA/第三方 Cookie/只认 `auth_token`），第三方登录（Google/Apple）会被拦并跳回 x.com；安全码提交后 `auth_token` 是异步写入的，要延时多次检查；白屏问题真机未确认解决。
- **环境没有真机、没有 adb**：不能实机安装、抓 logcat、截屏验证；所有 UI/播放/上传改动只能编译+静态核对，交付时如实标注「未验证」。
- **快手**：搜索和评论经常触发滑块验证码，游客不可用。
- **抖音**：未登录时搜索不可用（`DyLogin.isReady` 判断，已登录且检测通过才有放大镜）；推荐流游客可刷。
- **B站**：接口有 WBI 签名/风控（`BiliApi`），游客可搜；播放地址有时效，过期靠 `UrlRefresh`。
- **直播清晰度**候选与 URL 必须一一对应才能切（B站多 CDN 同画质时不提供切换菜单）。
- **构建**：`build.sh` 路径写死 `/tmp`；源码改动后要手动同步到 `/tmp/app` 再编；`git status` 里别把构建产物带进去。
- **公开仓库**：仓库是 public，任何写入的文档、提交信息、代码注释都不能出现真实 Cookie / token / 私有频道名 / 手机号等敏感值。

---

### 腾讯视频 getinfo 响应格式（v17.5 修复）

- `https://vv.video.qq.com/getinfo?...&otype=json` 返回的是 **`QZOutputJson={...};`**，带 JS 变量前缀和结尾分号。
- 直接 `new JSONObject(body)` 会抛异常 → `resolvePlay` 返回 null → 界面表现为「没拿到视频」。
- 修复：`net/TxApi.stripQZ()` 剥掉前缀/分号后再解析。
- 会员内容 `preview` 字段给出试看秒数（如 30 / 180），`td` 是整片时长；`preview > 0 && preview < td - 1` 判为试看片段，界面提示并自动下滑。非会员短片 `preview == td`（如 38/38）不算试看。

### v17.601 修复集（用户反馈）

- **腾讯广告过滤**：`TxApi.collect` 里带 `ad_action`/`ad_title`/`advertiser_name`/`ad_type`/`advertiser_url`/`third_click_urls` 的卡片全部丢弃；`ad_list` 整块跳过；`pc_carousel` 只取 `children_list.list`（正常内容），不再整卡丢。另加 `looksLikeAd()` 标题关键词兔底（打金/传奇/元宝/爆率/千倍/手游 等）。
- **B 站下载 403**：`DashMux.fetch` 补上 `Cookie`（`BiliApi.fullCookie()`）+ `Origin` + `Accept-Language` + `Accept-Encoding: identity`；`Downloader.saveBiliBest` 与 `Prefetcher.fetchBiliDash` 调用时传 Cookie（旧签名保留兼容）。
- **小红书图标**：`Cookies.SHOW_XHS = false`（底栏图标不显示）；分享链接解析 `ClipLink` 不受该开关影响，粘贴链接照常解析。
- **点赞/垃圾气泡**：`FeedPage` 里 `showLikeToastAboveIcon("赞啦")` 与 `showLikeToastAboveIcon("不推荐")` 两处调用去掉。
- **抖音「播着播着从头播」**：
  - 根因：`startReadyRace` 竞速会扫描后面 6 条已缓存条目并直接 `mgr.index = best` 跳过去，再回来时 `bind()` 把 `lastPosMs`/`resumeMs` 清 0 → 从头播。
  - 修：竞速改为只能跳紧邻下一条；已经播超 1 秒（`lastPosMs>1000` 或 `video.getPositionMs()>1000`）就取消竞速；`bind()` 开头判断是否同一条重新 bind，是则保留 `keepPos` 不清零。
- **版本号规则**：用户要求以后每次发版版本号 **+0.001**（`17.6 → 17.601`），versionCode 仍 +1。

### v17.791 新增星光4K源（xg4k）

- **平台 key**：`xg4k`，`XgApi`（`net/XgApi.java`），追加在 `MainActivity.PLATFORMS` 末尾（不动原有下标/默认 tab），图标 `res/drawable/ic_tab_xg4k.xml`（深色圆角方底 + 金星 + 4K 描边）。
- **接口**：`https://xkykmovie.com/api/maccms?ac=list&pg=N`，免签名、游客可用，分类有电影/电视剧/动漫/综艺，页大小约 20。**不要带 `ac=detail&pg=`（服务端会挂起超时）**，只用 `?ac=list&pg=N`。
- **坑 1（断连截断）**：服务端分块响应偶发提前断开，返回半截 JSON。请求必须带 `Connection: close` + `Accept-Encoding: identity`，且拿到响应后用 `JSONObject` + `list` 数组做完整性校验，失败重试（最多 3 次，总耗时超 9s 放弃）。
- **坑 2（网盘 push 链接）**：`vod_play_url` 里大量是 `push://https://pan.quark.cn/...` 或 `push://https://drive.uc.cn/...`（占一半以上），MediaPlayer 播不了，必须过滤掉，只留 `http(s)` 且含 `m3u8` 的直链。
- **验流**：入队前对候选 m3u8 并发 GET（读到 `#EXTM3U` 立即返回，`invokeAll` 整体上限 7s），通过才放进 `Item.playUrl`。
- **播放链路适配**：纯 m3u8 在线播 —— `Prefetcher.disabled` 加入 `xg4k`（避免把 m3u8 文本当 mp4 预取/回环播放）；`videoHeaders()` 用桌面 UA + `https://xkykmovie.com/` Referer（实测分片裸 UA 也能 200/206）；`videoMgr.verbatim = true` 且不计入 `markWatched`/`isWatched`/`pruneWatchedAhead`（片池小，避免被已看过滤清空）；到底 `mgr.ended` 时用 `retryFeed()` 调 `mgr.reset()` 重洗片池；下载点击提示暂不支持 m3u8 下载，博主主页点击提示无主页。
- **版本号规则更新**：用户要求「每次版本号 +0.001」是相对当前版本加，例如 `17.6 → 17.601`、本次 `17.79 → 17.791`，versionCode 仍 +1。

### v17.792 星光4K改为片库网格 + 修复播放失败

- **播放失败根因（实网复现）**：① `videoHeaders()` 带了 `Referer: https://xkykmovie.com/`，部分 CDN（如 `setup.ffzy-ting.com`）对该 Referer 拒连超时，去掉 Referer 仅 UA 即恢复 200/206；② v17.791 只验了 master m3u8（96B），没验内层 variant 和 `.ts` 分片，且纳入了 `:999` 端口的 AES-128 加密流。
- **改为片库浏览**：`ui/XgCatalogView.java`（顶部标题 + 搜索框 `wd=` + 分类胶囊 `t=` + 双列海报封面网格 `GridView`，滚到底自动加载下一页，点卡片回调 `FeedPage.playXgFromCatalog`）。搜索和分类都是服务端参数（`?ac=list&pg=N&t=T&wd=KW`，注意 `wd` 里空格把 `URLEncoder` 的 `+` 换成 `%20`）。列表阶段不做慢速验流，封面标题秒出。
- **点开深度验流**：`XgApi.resolvePlayable` 在外层 m3u8 → 第一个 variant m3u8 → 首个视频分片（`Range: bytes=0-1023`，只读前 512B 就 `disconnect()`，不 close 输入流避免排空大分片）逐层实测；先找非 AES-128 流，再退回允许 AES-128（加密流同时验 `enc.key` 可取到 16B）。全程只带 `User-Agent` 不带 `Referer`。`videoHeaders()` 与 `coverHeaders()` 对 `xg4k` 也只发 UA。
- **播放态与片库切换**：在 `FeedPage` 里用 `xgCatalog`（盖在最上层，`MainActivity` 底栏图标在其上方仍可随时切源）+ `xgBackBtn`（右上角「‹ 返回片库」）。`MainActivity.onBackPressed()` 先问 `pages[cur].onHostBackPressed()`。队列 `mgr.items` 只放选中这一条、`mgr.ended = true` 且 `xg4k` 的 `src` 返回空列表，禁止自动拉未验流片源。`isFirstScreenReady()` 对 `xg4k` 恒 true（不卡启动页）。播放失败/超时错误页点击返回片库（`giveUpClip` 分支），不再连环跳片；看完循环播放。回到片库后右上角有「继续播放」接着上次进度。
## 8. 用户沟通偏好

- 中文、短句、直接说结论和下一步；不要客套和长篇报告。
- **耗时任务先给时间预估**，过程中持续汇报进度或卡住的原因（用户对长时间没产出会直接不满）。
- 做不到或卡住要**如实说**，例如「这一版没做进去，暂时没有新包」，不要假装完成；没在真机上验证的要说「未验证」。
- 发版时告诉用户：APK 文件名、大小、SHA-256、这一版改了什么、哪些还没验证、GitHub commit、**以及是否已自动 adb install 成功**。
- 用户会直接发日志截图/链接/机型信息，回复要具体到「哪个环节、为什么、下一步怎么改」。
- 额外规则（来自长期记忆）：不输出 txt/README 附件；调研不发 HTML 报告；额度剩约 1% 先推 GitHub 再停工；每次出新 APK 同时推源码到 `main`；每次出新 APK 同步 Downloads 后自动 adb install -r 装到用户手机并回报安装结果（2026-12-31 起）。
