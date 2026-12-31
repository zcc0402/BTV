## BTV v5.73.0 更新日志

### 直播交互稳定性、弹窗生命周期与播放器评论竞态修复
- **修复直播间抽屉画质直调、关注竞态与断流重连体验（`LivePlayerActivity`）**：左右键快速调节「直播画质」时立即更新目标清晰度并重置硬解回退计数，解决连续切画质时回显旧值与重复请求同一画质的问题；为「关注主播」补充并发互斥锁防止连按触发重复请求；当直播间未开播或拉流失败时按确定键自动触发重新拉流，不再误提示「已回到直播最新画面」。
- **消除专栏阅读与大图预览弹窗窗口泄漏（`ArticleReaderDialog`、`ImagePreviewDialog`）**：为两个全屏弹窗绑定宿主 `LifecycleOwner` 的 `DefaultLifecycleObserver`，宿主页面销毁时自动关闭弹窗并清理 `TvToast` 浮层引用，避免 `WindowLeaked` 与浮层指针残留。
- **修复播放器评论侧边栏跨视频切换竞态（`PlayerOverlays`）**：`loadPlayerSidebarComments()` 改用 `partSessionGen` + `bvid` 会话代次校验，防止旧视频 `ensureAid()` 返回空值或延迟回调污染并关闭新视频的评论侧边栏。
