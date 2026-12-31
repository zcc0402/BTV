## BTV v5.70.0 更新日志

### 直播播放稳定性与流畅度优化
- **直播高规格硬解异常自动降级画质（`LivePlayerActivity` / `BiliLiveApi`）**：当电视盒子播放 4K / 杜比 / HDR 等高规格直播流触发硬解异常（含 `ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES` 与 `ERROR_CODE_DECODING_FORMAT_UNSUPPORTED`）时，不再在同画质下死循环切线路重试，改为自动阶梯降级至下一档可用画质（如 杜比 → 4K → 原画 → 蓝光）平滑续播，并补充降级逻辑单元测试。
- **修复直播暂停/后台时弹幕反复唤醒 VSYNC 卡顿（`LivePlayerActivity`）**：在直播暂停或页面切入后台期间不再向 `DanmakuOverlayView` 推送新弹幕，消除 `pushLiveDanmaku()` 强行拉起 60/120Hz 渲染循环与 250ms 定时暂停互相打架造成的暂停画面弹幕抽搐及后台无谓位图分配。
