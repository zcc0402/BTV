## BTV v5.43.0 更新说明

### 1. 播放器相关推荐升级为 4 列纵向翻页大抽屉
- 将播放器底部狭窄的横向推荐条重构为宽敞的 **4 列 16:9 纵向翻页抽屉**，支持 `↑↓` 逐行翻页浏览「相关推荐 / 分P·合集选集 / UP 主更多视频」。
- 新增 **UP 主更多视频分页加载** 与 **播放历史栈返回（`↩ 上一个视频`）**；卡片补全播放量与 `H:MM:SS` 时长角标，优化遥控器行边界焦点捕获。

### 2. 播放器控制菜单视觉与排版精修
- 保留 `v5.42.0` 全部 `← / →` 直接调节能力与青色（`#22D3EE`）OLED 主题。
- 优化分组标题、分割线、行高（44dp/42dp）与圆角焦点缩放留白，消除裁切感与视觉散乱。

### 3. 视频切换与防死循环优化
- 新增会话级去重（`playedSessionBvids`）与统一的 `pickNextRelatedVideo()` 选片逻辑，避免自动连播与预加载出现 `A ↔ B` 死循环。
- 统一分 P 切换（`switchToPart()`），切集/切视频时立即 `stop()` 停止旧音轨并防抖 `STATE_ENDED` 重复触发。

### 4. 首页与 Tab 切换细节增强
- 账号切换/退出后自动清理 `tabCache`、收藏夹、动态 UP 列表与推荐缓存，杜绝跨账号残留数据。
- 从顶部栏按 `↓` 且列表仍在加载时自动排队落焦，刷新重载时记录并恢复网格焦点；支持 `CHANNEL/PAGE/L1/R1` 快捷切换顶部板块。

### 5. 核心稳定性与性能修复
- 修复 `AuthStorage.updateRecommendFreshCounters()` SharedPreferences 键名不一致 bug（`recommend_*` → `rcmd_*`）。
- 并行化 `BiliVideoApi.fetchVideoInteractState()` 4 个互动状态请求；修复 `PlayerDanmakuCoordinator` 并发分段弹幕覆盖竞态。
- 将 `CrashLogger` 硬件解码检测、设置页诊断日志/QR 生成、评论区链接 QR 生成全部移至后台线程；为 QR 绘制改为 `setPixels` 批量写入。
- 多处异步 `onFailure` 正确透传 `CancellationException`；为 `VideoCardAdapter`/`CommentAdapter`/`MiniRelatedAdapter` 补充回收时 Coil `dispose()` 与动画清理。
- CI 构建流程接入 `scripts/precheck.py` 与 `testDebugUnitTest` 自动化验证闭环。
