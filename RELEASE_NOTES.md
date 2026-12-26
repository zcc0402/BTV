## BTV v5.41.0 更新说明

### 1. 动态列表补全与默认展示修复
- **默认直达「全部动态」**：动态分区子标签顺序调整为 `["全部动态", "全部视频", "图文专栏"]`，进入动态即展示全部类型更新。
- **补齐丢失动态类型**：`BiliFeedApi` 新增解析转发动态（`orig`）、合集（`ugc_season`）、番剧更新（`pgc`）及直播开播动态（`live_rcmd`）。
- **首屏自动补拉**：`all` / `video` / `opus` 首屏不足 12 条时自动补拉最多 2 页，告别“动态里只有几个”。

### 2. 聚焦/选中按钮白底看不清全面修复
- 为播放器控制栏全部 **10 个**快捷按钮（`btnCtrlNextChannel` / `btnCtrlQuality` / `btnCtrlSpeed` / `btnCtrlDanmaku` / `btnCtrlSubtitle` / `btnCtrlEpisodes` / `btnCtrlInteract` / `btnCtrlComments` / `btnCtrlUpSpace` / `btnCtrlMore`）、详情页 `btnUpSpace` 以及设置页左侧 **4 个**分类按钮统一补齐 `android:drawableTint`，聚焦变纯白底时图标同步切纯黑，清晰醒目。

### 3. 全项目性能与动画跟手度清零优化
- **清零 CPU 圆形裁剪**：最后两处 `CircleCropTransformation`（`CommentThreadDialog`、`SettingsActivity`）改为 GPU 硬件椭圆裁剪 + `RGB_565` + 关闭逐帧 `crossfade`。
- **动画防叠加**：`MiniRelatedAdapter` 聚焦动画与 `PlayerOverlays` 控制栏/字幕避让动画补齐 `cancel()`，快按遥控器不再堆动画或半透明卡顿。

### 4. 热更新测速与真实速率计算优化
- 兜底测速采样降为 `16KB`、最长等待上限从 `5.5s` 砍至 `2.5s`（已有已探活线路仍零等待直连快启）。
- 下载速度改为从**收到首字节**开始计时（`firstByteMs`），不再把 DNS/TCP/TLS/302 握手耗时掺进分母里拉低平均速度。
