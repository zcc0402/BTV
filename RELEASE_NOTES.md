## BTV v5.74.0 更新日志

### 语音功能 Phase 0：电视/遥控器拾音与按键诊断工具
- **新增「语音拾音测试 (Phase 0)」独立诊断页**：入口位于 `设置 -> 账号与安全 -> 语音拾音测试 (Phase 0)`，完全隔离于主流程，不影响扫码登录、4K/8K 硬解及现有遥控器焦点逻辑。
- **权限、设备与 ABI 全景诊断**：支持运行时申请 `RECORD_AUDIO` 权限、枚举 `AudioManager.GET_DEVICES_INPUTS` 全部音频输入设备、切换 `VOICE_RECOGNITION` / `MIC` 音源，并展示设备型号、Android 版本、当前进程 32/64 位架构与 `SUPPORTED_ABIS`。
- **三姿势 8 秒拾音对比与 WAV 导出**：提供「① 仅 App 内录音」「② 仅按遥控器语音键（按键拦截监测）」「③ App 录音 + 按住遥控器语音键」三种测试姿势，实时展示 RMS / 峰值 / dBFS 电平并自动判定是否录到有效人声，自动保存 16kHz 单声道 WAV 与汇总诊断报告至 App 外部文件目录 `voice_phase0`。
- **遥控器按键事件实时记录**：实时捕获并高亮展示 `VOICE_ASSIST` / `ASSIST` / `SEARCH` 等语音相关键值与扫描码，快速验证 HyperOS 系统是否拦截遥控器语音键。
