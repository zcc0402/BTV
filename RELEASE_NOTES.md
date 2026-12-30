## BTV v5.67.0 更新日志

### 稳定性与并发修复
- **全链路协程取消与生命周期保护**：补齐首页（`MainActivity`）、详情页（`DetailActivity`）、点播播放器（`PlayerActivity` / `PlayerMenus` / `PlayerOverlays`）、直播间（`LivePlayerActivity`）、UP 主空间（`SpaceActivity`）、设置页（`SettingsActivity`）及网络层（`BiliFeedApi` / `BiliLiveApi` / `BiliVideoApi` / `BiliSocialApi` / `BiliAuthApi`）的 `CancellationException` 透传、`runCatching` 防护与 Activity 销毁拦截，消除页面退出或快速切源后的竞态崩溃与异常弹窗。
- **后台直播静默防泄漏**：`LivePlayerActivity` 在 Activity 进入后台后不再继续拉起流播放，改为记录待恢复状态并在回到前台时自动恢复。
- **弹幕分段并发与直播渲染修复**：`PlayerDanmakuCoordinator` 引入合并互斥锁与线程安全任务集合，避免跨分段并发合并覆盖已有弹幕或引发并发修改异常；`DanmakuOverlayView` 修复直播间顶部/底部固定弹幕生成在屏幕外不可见及调整字号后未重新居中的问题。
- **随心看与账号 Cookie 原子化**：`TvChannelFeed.ensureSeeded()` 纳入互斥双检锁防止并发重复拉取覆盖队列；`AuthStorage` 合并多账号切换为单次原子写入并修复登出与并发请求间的 Cookie 缓存竞态。
- **更新下载与网络资源释放**：`UpdateManager` 修复竞速测流时未消费 OkHttp 响应/请求泄漏，并新增本地已下载 APK 的大小与 ZIP 魔数校验复用；`LanLogServer` 补齐关闭竞态下的客户端 Socket 释放。
- **图片列表复用防串图**：`VideoCardAdapter`、`CommentAdapter`、`MiniRelatedAdapter` 及 `ImagePreviewDialog` 补齐 `dispose()` 与索引/存活校验，消除快速滚动时旧封面或头像回写串图。

### 遥控器交互与视觉体验优化
- **多层悬浮控件与提示条防遮挡**：`TvDarkModal` 的底部快捷栏、右侧抽屉与倍速胶囊不再抢占 `TvToast` 叠加窗口，`TvToast` 同步增加小窗尺寸兜底与主线程清理保护，防止提示条被挤入悬浮小窗遮挡按钮或裁切。
- **遥控器方向键与焦点体验**：
  - `PlayerActivity` 移除冗余按键分支，恢复普通点播下遥控器频道键（CH+/CH-）切集功能；修复合集「下一集倒计时」封面取错问题。
  - `TvGridLayoutManager` 补齐非首行快速向上滚屏的 `FOCUS_UP` 拦截，防止焦点中途飞回顶栏。
  - `SettingsActivity` 修复已保存多账号横向列表内按左键直接跳出左侧栏的焦点陷阱。
  - `TvDarkModal` 修复底部快捷栏宽列表焦点居中滚屏、选项列表 `1.02×` 放大裁边及空列表焦点陷阱；`UpdateProgressDialog` 下载期间锁定主按钮焦点避免误触。
  - `LivePlayerActivity` 修正画面比例第 2 档标签与实际模式不一致的问题（改为「拉伸填充」）。
  - `CommentThreadDialog` 将 300×300 二维码生成移至 `Dispatchers.Default` 后台线程，消除弹窗打开卡顿。
