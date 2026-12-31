## BTV v5.68.0 更新日志

### 直播弹幕治理与大屏菜单体验
- **直播防刷屏弹幕过滤（`LiveAntiSpamFilter`）**：直播右侧参数抽屉新增「防刷屏过滤」三档切换（关闭 / 标准 / 强力，默认标准），支持滑动窗口去重、长复读字符刷屏拦截、抽奖/打卡口令过滤及强力模式每秒限流。
- **弹幕列表选人屏蔽与管理**：`LiveDanmakuClient` 解析弹幕发送者 UID 与昵称，右侧菜单新增「弹幕列表 · 选人屏蔽」与「已屏蔽弹幕用户」管理，可从最近 60 条弹幕中直接选中某条弹幕永久屏蔽该用户或加入屏蔽词，并随时解除。
- **修复白底白字与窄侧栏提示条裁切**：修复 `LivePlayerActivity` 右侧参数菜单与 `item_hot_word.xml` 热搜词聚焦时的白底白字问题；`showLiveMenu()` 新增弹窗生命周期追踪防 `WindowLeaked`，并取消窄侧栏抢占 `TvToast` 叠加窗口。

### 稳定性、并发与遥控器焦点修复
- **构建与全链路协程取消修复**：修复 `BiliLiveApi.kt` 缺失 `kotlinx.coroutines.CancellationException` 导入（导致 `v5.67.0` Actions 编译失败），并补齐 `MainActivity`、`DetailActivity`、`PlayerActivity`、`LivePlayerActivity`、`SearchActivity`、`SpaceActivity`、`SettingsActivity` 及各网络层的协程取消透传与生命周期保护。
- **弹幕分段并发与直播渲染修复**：`PlayerDanmakuCoordinator` 引入合并互斥锁与线程安全任务集合，消除跨分段并发合并丢弹幕；`DanmakuOverlayView` 修复直播顶部/底部固定弹幕生成在屏幕外不可见及字号变更未重新居中的问题。
- **后台直播、随心看与账号原子化**：`LivePlayerActivity` 后台静默防泄漏；`TvChannelFeed.ensureSeeded()` 互斥双检防并发覆盖队列；`AuthStorage` 原子化多账号切换与登出 Cookie 缓存清理；`UpdateManager` 修复测速响应泄漏并支持已下载 APK 校验复用；`LanLogServer` 修复关闭竞态下的 Socket 泄漏；`SearchActivity` 防止扫码弹窗重复叠加。
- **遥控器方向键与焦点体验**：`TvDarkModal` 底部快捷栏/右侧抽屉/倍速胶囊不再抢占 `TvToast` 窗口，补齐空列表防崩溃、宽列表焦点居中滚动与放大防裁边；`TvGridLayoutManager` 防止非首行快速按上键飞回顶栏；`PlayerActivity` 恢复普通点播频道键（CH+/CH-）切集并修复合集倒计时封面；`SettingsActivity` 修复多账号横栏左键焦点陷阱；`CommentThreadDialog` 二维码生成移至后台线程。
