# AGENTS

接手本仓库（「上滑」安卓 App，`com.sanhe.sv`）前，**先完整阅读 [SKILL.md](SKILL.md)**。那里有项目结构、构建出包流程、界面规格与用户偏好、日志上传链路、当前进度/待办和已知坑。

必须遵守的几条硬规则（完整版见 SKILL.md 第 3、4、6、8 节）：

- 每次出 APK 新版本：只交付 APK（不附带 txt/README），并同时把源码提交推送到 `main`；**不推** APK、keystore、cookie/token 值。
- 每次出 APK 新版本：放好电脑 Downloads 后自动 `C:\Android\adb.exe -s 3B65BT012R200000 install -r` 装到用户手机，回报安装结果（失败如实说明原因）。
- 仓库保持 public，名字 `Fuck-Video-AD`；提交信息用 `vX.Y: 中文摘要`。
- 不加弹幕；不做 6vdy / xb6v 站点解析；不发 HTML 调研报告。
- 「垃圾」按钮 toast 必须是「不再推荐」；清晰度菜单按线路分组去重、点「切换」弹菜单当前档高亮、单线路不显示线路行。
- 日志写 `sherror/`，`cookie_*` 永不上传；频道 `dy/ks/bv/xhs/wb/x/live/net/play`。
- 当前版本 v6.3（versionCode 58，commit `d7c0119`）；下一版优先做：小红书游客恢复、微博游客网页直取、验证 X 登录修复 / 日志上传器 / 续播。
- 用户要中文短句；耗时任务先给时间预估并报进度；做不到、没验证的如实说。
