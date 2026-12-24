# BTV v3.0 (Apple TV 影院质感 × B 站 4 列高效流)

专为 **Android 14 / MT9653（如小米澎湃 HyperOS TV 3.0）及现代 4K HDR/杜比视界智能电视**深度优化的原生轻量化 B 站客户端。

## v3.0 终极融合版核心特性
- **Apple TV 视觉语言 × 4 列高效推荐流**：
  - 顶部居中磨砂玻璃胶囊导航（推荐 / 热门 / 动态 / 直播 / 追番 / 搜索 / 历史 / 收藏），**按返回键一键回顶切栏**
  - 4 列无边框大圆角 16:9 封面 + 纯白柔光聚焦浮起 + 封面底部平滑暗角遮罩 + UP 主圆形头像 + 顶部柔和氛围光晕
  - 全局自定义深色磨砂 TV 弹窗（彻底告别系统原生白框）
- **newBV 同款 Web 端推荐流**：WBI 签名 `/x/web-interface/wbi/index/top/feed/rcmd`，无限滚动分页
- **旗舰 4K HDR / 杜比视界播放体验**：
  - 默认优先 **4K + HEVC 10bit** 硬解（自动检测电视 `MediaCodecList` 硬解能力防黑屏）
  - 播放器内置**一键切换 CDN 线路**（自动提取全部 `backupUrl`）
  - **手写零依赖 Protobuf 分段弹幕引擎（`dm/web/seg.so`）**：长视频按 6 分钟分段动态拉取，全程弹幕不断档
  - **内置空降助手（BilibiliSponsorBlock）**：自动跳过广告/推广/片头/片尾
  - **单 P 播完自动连播相关推荐** + 多 P 自动连播 + 15 秒心跳同步进度
  - **右侧磨砂玻璃悬浮评论抽屉**：边看视频边刷热评、展开楼中楼、点赞、快捷发弹幕
- **Apple TV 双栏设置页**：默认支持“点击视频卡片直接秒播 / 先看详情页”自由切换、200MB 磁盘缓存上限与一键清理、多账号一键切换。

## 推送到 GitHub 自动打包（同时输出 Debug + 极简 Release APK）

```bash
git init
git add .
git commit -m "feat: BTV v3.0 Ultimate Apple TV Fusion"
git branch -M main
git remote add origin https://github.com/<你的用户名>/BTV.git
git push -u origin main
```

推送后打开仓库 **Actions → Build BTV v3.0 APK → Artifacts**，优先安装体积更小、运行更快的 `app-release.apk`（默认已签名可直接装）。
