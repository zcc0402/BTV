## BTV v5.77.0 更新日志

### 全局 Toast 内存泄漏根治与直播接口协程取消修复
- **根治 `TvToast` 引起的全局 Activity 内存泄漏（`TvToast`）**：修复 `WeakHashMap<Window, ToastHolder>` 中 Value 持有的 `TextView` 通过 `DecorView/Activity` 反向强引用 Key 导致 Activity 视图树永远无法被 GC 回收的问题；新增 `OnAttachStateChangeListener` 在窗口分离时自动清理 `holders` 条目、取消延迟隐藏回调与动画。
- **修复直播分区、弹幕握手与开播状态接口吞掉协程取消的问题（`BiliLiveApi`）**：在 `fetchLiveAreaTabs`、`aggregatePopularAreas`、`fetchLiveDanmuInfo`、`fetchLiveStreamInfo` 房间元信息拉取与 `fetchUpLiveStatus` 中统一透传 `CancellationException`，避免快速切台、切换直播分区或退出页面时已取消请求滞留后台。
