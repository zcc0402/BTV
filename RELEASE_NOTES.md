## BTV v5.76.0 更新日志

### 全应用通用弹窗生命周期防泄漏与核心接口协程取消传播修复
- **统一修复全应用通用深色弹窗的窗口泄漏与回调遗漏（`TvDarkModal`）**：在 `safeShow()` 统一绑定宿主 `LifecycleOwner` 的 `DefaultLifecycleObserver`，宿主 Activity 销毁时自动关闭弹窗、清理 `TvToast` 浮层窗口引用并执行 `onDismiss` 资源回收（如诊断日志端口关闭）；同时在 `showMessage()` / `showTextInput()` 中校验展示结果后再请求焦点。
- **修复推荐流、热词、搜索联想与热门评论的协程取消吞异常问题（`BiliFeedApi`、`BiliSocialApi`）**：在 `fetchWebRecommendations`、`fetchHotSearchWords`、`fetchSearchSuggest`、`searchVideos` 和 `fetchHotComments` 的 WBI 签名回退与 `runCatching` 中显式透传 `CancellationException`，避免快速切 Tab、连打搜索词或退出页面时已取消任务继续发起冗余无签名网络请求。
