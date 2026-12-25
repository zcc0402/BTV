# BTV — 客厅里的原生 4K 影院

> **纯粹、克制、零打扰。** 专为 Android 14 / MT9653（小米澎湃 HyperOS TV 3.0 及旗舰 4K HDR10+ / 杜比视界智能电视）打造的原生轻量化 B 站客户端。

---

## 设计哲学：让 UI 退隐，让 4K 画面成为唯一主角

- **OLED 纯净中性深黑体系**：摒弃传统电视端蓝灰发雾底色与满屏线框，采用 Apple iOS / tvOS 同源零色偏中性灰阶（`#000000` / `#1C1C1E` / `#8E8E93`），未聚焦元素以半透明材质退隐，聚焦态以纯白实心胶囊 + 弹性微放大（`OvershootInterpolator`）精准反馈。
- **零门槛遥控器直觉**：
  - 顶部极简磨砂胶囊导航 + 4 列无框内容卡片，按返回键一键回顶。
  - 播放器互动菜单与评论区用户操作全面升级为 **tvOS 底部悬浮毛玻璃胶囊条**：不遮挡上方 80% 视频画面，支持纯横向环形循环与返回键秒收起。
  - 评论区支持真实圆形用户头像独立聚焦，一键直达 TA 的主页、关注、点赞与展开回复。

## 影院级播放与工程内核（v5.7.0）

- **4K HDR10+ / 杜比视界硬解优先**：自动探测电视 `MediaCodecList` 硬件能力防黑屏；内置多路 CDN 实时切换与过期流自动刷新重连。
- **深度观影效率工具**：手写零依赖 Protobuf 分段弹幕引擎（`dm/web/seg.so`）、BilibiliSponsorBlock 自动跳过广告、A-B 片段循环（进度条青色高亮）、睡眠定时（定时/播完本集）、自定义快进步长（5/10/15/30s）、4 档 CC / AI 字幕字号。
- **全链路质量门禁**：内置 `scripts/precheck.py` 静态预检 + GitHub Actions 自动编译 Debug & R8 精简 Release APK（0 报错、0 Kotlin 警告、0 严重 Lint）。

## 构建与同步

```bash
# 本地静态预检
python3 scripts/precheck.py

# 构建 Debug 与 Release APK
gradle assembleDebug assembleRelease
```

推送至 GitHub 后，在仓库 **Actions → Build APK → Artifacts** 下载体积更小的 `app-release.apk` 安装到电视即可。
