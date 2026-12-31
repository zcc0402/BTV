## BTV v5.75.0 更新日志

### 更新弹窗生命周期、分段弹幕容错与搜索页局域网启动优化
- **消除应用内更新弹窗窗口泄漏与单例残留（`UpdateProgressDialog`）**：为更新弹窗绑定宿主 `LifecycleOwner` 的 `DefaultLifecycleObserver`，宿主页面销毁时自动取消下载协程、关闭弹窗并清理 `TvToast` 浮层引用，避免下载中页面销毁触发 `WindowLeaked` 或锁死后续更新弹窗。
- **修复分段弹幕请求异常/取消后永久锁死分段的问题（`PlayerDanmakuCoordinator`）**：拆分 `inFlightSegs` 与 `loadedSegs` 状态集合，仅在分段拉取成功后才写入 `loadedSegs`，并在 `catch` / `finally` 中安全释放进行中标记，消除网络抖动或协程取消导致该 6 分钟弹幕分段永久无法重试的缺陷。
- **优化搜索页局域网扫码搜片启动与弹窗防连点（`SearchActivity`）**：将 `LanSearchServer.start()` 与初始二维码渲染移至后台 IO 线程并在取消/页面销毁时即时释放端口，消除进入搜索页时的主线程端口绑定阻塞；为 `openPhoneQrModal()` 补充 `phoneQrJob` 取消防重入，避免连续点击重复弹出扫码窗。
