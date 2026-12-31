## v5.78.0 (versionCode 127)
- **详情页互动状态与收藏弹窗防重入修复**：修复 `DetailActivity` 从播放器返回刷新互动态时覆盖“稍后再看”选中状态的问题；为收藏夹弹窗请求补充防重入互斥锁，避免遥控器连按确定键叠出多层弹窗，并补齐详情异步回调与评论弹窗的生命周期护栏。
- **点播辅助接口协程取消传播**：为 `BiliVideoApi` 中标签、相关推荐、点赞/投币/三连、播放心跳、XML 弹幕、缩略图、字幕/章节元数据、在线人数与云端弹幕屏蔽词等 12 处 `runCatching` 补齐 `CancellationException` 透传，避免快速切集或退出页面时吞掉协程取消。

## BTV v5.77.0 更新日志

### 全局 Toast 内存泄漏根治与直播接口协程取消修复
- **根治 `TvToast` 引起的全局 Activity 内存泄漏（`TvToast`）**：修复 `WeakHashMap<Window, ToastHolder>` 中 Value 持有的 `TextView` 通过 `DecorView/Activity` 反向强引用 Key 导致 Activity 视图树永远无法被 GC 回收的问题；新增 `OnAttachStateChangeListener` 在窗口分离时自动清理 `holders` 条目、取消延迟隐藏回调与动画。
- **修复直播分区、弹幕握手与开播状态接口吞掉协程取消的问题（`BiliLiveApi`）**：在 `fetchLiveAreaTabs`、`aggregatePopularAreas`、`fetchLiveDanmuInfo`、`fetchLiveStreamInfo` 房间元信息拉取与 `fetchUpLiveStatus` 中统一透传 `CancellationException`，避免快速切台、切换直播分区或退出页面时已取消请求滞留后台。
