## v5.152.0
- **UP 主空间邻近标签与热门排序并行预取**：SpaceActivity 在首屏加载完成 350ms 后，通过 coroutineScope 并行预取邻近标签与次排序（如「最新发布」预取「动态 + 最多播放」、「动态」预取「专栏 + 最新发布」）写入 tabCache，遥控器切换空间标签与排序直接命中 0ms 缓存
- **评论列表滚动触底去重与首字无拷贝提取**：CommentAdapter 按列表长度对 onNearEnd 去重（避免最后 4 条区间重复触发 4 次分页回调），并消除每次 bind 对作者名的 String.trim() 拷贝

## v5.151.0
- **首页/搜索/空间网格滚动流畅度优化**：VideoCardAdapter 用线程局部 Calendar + StringBuilder 替代每张卡片 bind 时的 Date/SimpleDateFormat 分配，去除首字提取的 String.trim() 拷贝，改为 ViewHolder 初始化一次性绑定头像占位 Drawable 并按色值变化增量更新，非预览态短路 stopHoverPreview
- **分页触底回调去重**：onBindViewHolder 按列表长度对 onNearEnd 去重，避免快速滚到底部 6 张卡片区间时连续重复触发 6 次分页回调

## v5.150.0
- **搜索邻近分类 Tab 并行预取**：SearchActivity 在当前分类结果展示 350ms 后，通过 coroutineScope 并行预取左右邻近两个分类（如视频页预取专栏与直播，支持循环边界）写入 SearchResultCache，按方向键或 CH+/CH- 切分类直接命中 0ms 缓存

## v5.149.0
- **直播起播与换台在途请求合并**：BiliLiveApi.fetchLiveStreamInfo 按账号与 (roomId, targetQn) 复用共享在途任务；焦点预取或邻台预取尚未落盘即进房/换台时，直接衔接已有在途请求剩余耗时而非取消重发
- **直播元数据尾延迟封顶**：当 getRoomPlayInfo 已返回可用流地址与主播 UID 时，将 getInfoByRoom 元数据等待上限收紧至 120ms 并超时自动取消子任务，避免标题接口抖动拖慢直播首帧起播

## v5.148.0
- **起播与详情页在途请求合并**：BiliVideoApi 对并发的 fetchPlayStream 与 fetchVideoDetail 请求按账号与目标键合并到共享在途任务；焦点预取尚未返回时即按确认起播，播放器直接复用在途请求剩余耗时而非重发重复请求（硬解回退重试时自动绕过合并以确保拿到新编码流）
- **视频详情 60s 短期 LRU 缓存**：BiliVideoApi 为 fetchVideoDetail 增加按账号隔离的 32 条 60s 内存 LRU 缓存，消除「焦点预取 → 详情页 → 播放器」链路中重复的 /x/web-interface/view 网络往返

## v5.147.0 (196)
- 首页相邻分区并发预取：`MainActivity.scheduleNeighborTabPrefetch` 将最多 3 个相邻分区/子标签的预取由串行循环改为 `coroutineScope` 内 `async`/`awaitAll` 并行拉取，总预热耗时由 `3 × RTT` 降至 `1 × RTT`；登录态下在「推荐」页同时并行预取「热门 / 动态 / 直播」并补充单元测试。

## v5.146.0 (195)
- 直播相邻台并行预取与关注状态去重：`LivePlayerActivity.scheduleNextLiveRoomPrefetch` 将上一台与下一台直播流预取由串行改为 `coroutineScope` 并行拉取，缩短双相邻房间预热耗时；同主播切清晰度/刷新线路时跳过重复 `checkFollowing` 请求。
- UP 主空间排序切回焦点恢复与封面预取去重：`SpaceActivity` 在点击排序按钮或按菜单键切换排序前先保存当前列表与焦点位置，修复切排序再切回时焦点重置到第 1 项的问题；提取 `enqueueSpaceCoverPrefetch` 统一去重封面预取队列。

## v5.145.0 (194)
- 首页“我的 / 动态”切栏提速：`MainActivity` 将“我的”分页的 `fetchFavFolders` 与 `fetchCollectedFavFolders` 改为 `coroutineScope` 并行拉取，首访收藏夹加载 RTT 减半；同时为“我的”收藏夹列表与“动态”关注 UP 列表增加 5 分钟元数据 TTL 缓存（切换账号自动失效）并补充单元测试，消除频繁切栏时的冗余请求。
- 起播 CDN 选路统一与去重：`BiliVideoApi.fetchPlayStream` 的 `durl` 兜底路径统一改用三层国内官方镜像优先排序 `rankVodStreamUrls`，DASH 音轨直接复用已收集 URL 不再重复排序，且每条 URL 仅做一次小写归一化。

## v5.144.0 (193)
- 修复详情页播放流预取重复取消：`DetailActivity.prefetchDetailStream` 新增 `inFlightDetailStreamKey` 去重，避免带 `EXTRA_CID` 进入详情页后 `fetchVideoDetail` 返回时误杀并重启正在进行中的同目标 `fetchPlayStream` 请求，提升详情页点播放的缓存命中率。
- WBI 请求签名热路径零分配优化：`WbiSigner` 新增 `stripWbiChars` 与 ASCII `encodeUri` 零分配快路径、复用 `ThreadLocal` MD5 实例并用单 `StringBuilder` 拼接查询串，并补充单元测试。

## v5.143.0 (192)
- 随心看换台并行预取与并发去重：`TvChannelFeed.ensureBufferAndPrefetch` 将下一台/下下台流预取与推荐队列补充并行执行，消除推荐接口阻塞下一台预热；新增 `inFlightPrefetches` 防止连续快速换台重复拉流，并为预取缓存绑定目标清晰度 `qn` 及补充单元测试。
- 搜索发现页适配器减重绘：`SearchActivity` 中 `HotWordAdapter.submit` 列表未变时跳过全量 `notifyDataSetChanged` 防止无谓焦点跳动，预解析排名颜色并将 `HotWordAdapter` / `KeypadAdapter` 点击监听移至 `ViewHolder` 创建期一次绑定。

## v5.142.0 (191)
- 弹幕批量过滤与直播防刷屏减分配：`DanmakuFilter.filterAndMerge` 对已排序分段跳过重复 `sortedBy`，5 秒重复合并改用单个 `HashMap` + 原始 `IntArray` 延迟拼接 `×N`；`LiveAntiSpamFilter.normalizeForSpam` 移除每条弹幕的正则替换，改为单遍字符扫描并补充单元测试。
- 弹幕文本测量与绘制指标缓存：`DanmakuOverlayView` 新增 128 条 `textWidthCache` 减少高频重复弹幕的 `measureText` 调用，并在 `onDraw` 中直接复用缓存的行高、顶边距与描边状态。

## v5.141.0 (190)
- 弹幕轨道碰撞检测降至 O(1)/行：`DanmakuOverlayView` 在 `rebuildRowBusyMaps` 单次遍历中缓存每行最右滚动弹幕尾端与速度，将 `canFitScrollInRow` 由 `O(maxRows * active)` 降至 `O(maxRows)`，显著降低高弹幕密度下主线程开销。
- 长视频弹幕分段有序归并：`PlayerDanmakuCoordinator` 新增 `mergeSortedDanmaku` 顺序追加快路径与 `O(N+M)` 双指针归并并直接截断上限，消除每次切段或跳转时对最多 15,000 条弹幕的全量 `sortBy` 重排与二次拷贝，并补充单元测试。

## v5.140.0 (189)
- 直播弹幕热路径降载：`LiveDanmakuClient` 在构造 `JSONObject` 前先做 `isLikelyDanmuCommand` 预检直接跳过非弹幕大 JSON 指令包，包头改用无分配大端字节解析并预估 zlib 解压缓冲；`AuthStorage` 对弹幕与标题屏蔽词列表新增内存缓存，消除高人气直播间逐条弹幕过滤的重复分词分配，并补充单元测试。
- 首页环境光采样零冗余请求：`AmbientBackdropHelper` 复用首页卡片已预取的 `forCardCover` 封面缓存，新增 64 条封面主题色 `LruCache` 并复用渐变色数组，减少焦点浏览时的重复网络请求与逐帧分配。

## v5.139.0 (188)
- 下一集/自动连播流预取共享 `StreamPrefetchCache`：`PlayerActivity.scheduleNextStreamPrefetch` 预取前先查全局缓存去重，解析后同步写入 `StreamPrefetchCache`，消除 `cid==0` 自动连播时的二次详情请求并共享 CDN 预热；下拉推荐货架焦点流预取防抖由 `450ms` 缩短至 `260ms`。
- 播控时间格式化零 `Formatter` 分配：`PlayerActivity.formatMsFast` 改用 `StringBuilder` 整数拼接并补充边界单测。

## v5.138.0 (187)
- 直播起播首帧优先与换台提速（`LivePlayerActivity` 改为先拉流再延迟 `450ms` 连接弹幕 WebSocket，避免首帧带宽竞争与快速连按换台时的无效弹幕握手；相邻直播间预取延迟从 `1200ms` 缩短至 `1000ms`）
- 详情页与 UP 主个人空间焦点流预取统一提速（`DetailActivity` 相关视频与 `SpaceActivity` 投稿卡片防抖由 `450ms` 缩短至 `260ms`，分 P/合集选集由 `300ms` 缩短至 `200ms`）

## v5.137.0 (186)
- 自动连播相关推荐 0ms 瞬切 & 命中预取流（`PlayerActivity` 优先复用已加载的 `relatedVideos`，避免播完重复请求接口）
- 遥控快进消除重复 HUD 刷新与字幕动画重启（`PlayerActivity.stepScrub` / `PlayerOverlays.showCustomController`）
- 首页与搜索焦点流预取防抖缩短至 260ms（`MainActivity` / `SearchActivity` 提前约 190ms 预取点播与直播流）

## v5.136.0 (185)
- **弹幕 60/120Hz 逐帧渲染零迭代器分配（DanmakuOverlayView）**：`doFrame` 与 `configureStyle` 改用倒序索引遍历，消除每帧 `Iterator` 分配。
- **播控 HUD 与遥控快进零重复分配**：`PlayerOverlays.updatePlayerEndTime` 复用 `ThreadLocal<SimpleDateFormat>` 与 `Date`；`ChapterProgressBar.setSkipSegments` 增加引用/时长快路径并预解析 SponsorBlock 颜色常量。

## v5.135.0 (184)
- **点播弹幕 Protobuf 零装箱解析（ProtobufDanmakuParser）**：改用单次复用的 `Cursor` 替代每个 varint 的 `Pair<Long, Int>` 装箱分配，并原地按时间排序，消除起播与 6 分钟长视频弹幕分段加载时的数万次临时对象分配。
- **直播线路单次分区排序（BiliLiveApi）**：`rankLiveStreamUrls` 改为单次遍历直接分区 `officialHls` / `officialOther` / `pcdn`，`isLivePcdnUrl` 移除重复 `lowercase()` 字符串分配，加快直播起播与换台线路准备。

## v5.134.0 (183)
- **评论链接解析零正则快速路径（CommentLinkParser）**：对无 `jumpUrl`、无链接/BV/cv/冒号的普通评论直接零分配返回空列表，并按需触发对应正则，加快详情页与播放器侧栏评论翻页解析速度。
- **HTML 实体解码快速路径（BiliHtmlParser）**：`unescapeHtml()` 对不含 `&` 的普通标题与正文直接原串返回，且仅在含 `&#` 时执行数字/十六进制实体正则，减少搜索结果、动态与专栏解析分配。

## v5.133.0 (182)
- **播放器字幕轨缓存与零分配查找（SubtitleManager）**：新增 8 条 LRU 已解析字幕轨内存缓存，开关字幕或双语字幕切回 0ms 命中无需重复下载解析 JSON；`resolveCueAt()` 改为单/零字幕零 `ArrayList` 分配实现，降低 4K/8K 播放轮询 GC 压力。
- **冷启动首页磁盘快照编解码减分配（HomeFeedDiskCache）**：`escape()` 增加无转义字符快速返回，`decode()` 改用索引逐行扫描替代 `lineSequence().filter().toList()` 中间集合分配。

## v5.132.0 (181)
- **全链路 60 秒内存 DNS 缓存（IpPreferenceDns）**：为共享 `OkHttpClient`（API、Coil 图片、点播与直播 CDN）增加 64 条 / 60 秒内存 LRU DNS 缓存，同时保留 IPv4/IPv6 偏好设置实时生效，减少多图并发加载与起播/换台建连时的重复系统 DNS 查询开销。
- **直播预取流缓存扩容（LiveStreamPrefetchCache）**：LRU 缓存容量由 8 条扩至 16 条，提升直播分区浏览与连续换台时的预取命中率。

## v5.131.0 (180)
- **详情页封面 0ms 内存命中与大屏统计可读性优化（DetailActivity）**：详情页封面加载规格对齐首页卡片（`480x270` + `RGB_565` + 禁用淡入）并按 URL 去重，直接命中 Coil 内存缓存消除打开瞬间的封面空白闪烁；播放/弹幕/点赞数改为 `万`/`亿` 紧凑格式提升远距大屏可读性。
- **起播预取流缓存扩容（StreamPrefetchCache）**：LRU 预取流缓存容量由 8 条扩至 16 条，避免连续浏览多张卡片或分 P 时过早淘汰已预取的起播流地址。

## v5.130.0 (179)
- **冷启动 WBI 密钥并行预热与零分配签名（BiliApp / WbiSigner）**：在 `BiliApp.onCreate()` 后台并行触发 `wbiSigner.prewarm()`，使首次冷启动的 `/x/web-interface/nav` 密钥拉取（或回访磁盘加载）与首页布局渲染并行重叠；`WbiSigner.md5Hex` 改为查表零 `String.format` 分配实现。
- **搜索页热搜榜 0ms 缓存（SearchResultCache / SearchActivity）**：新增 10 分钟内存热搜词缓存，重复进入搜索页直接 0ms 渲染双列热搜榜，省去重复网络往返。

## v5.129.0 (178)
- **播放器关联列表滚动优化（MiniRelatedAdapter）**：用零 `String.format` 分配的 `formatDurationFast` 替代正则格式化，并在 `submit()` 增加空列表快速路径，避免首次打开关联列表时构造临时键集合。
- **首页/搜索卡片与图片 URL 零分配优化（VideoCardAdapter / ImageUrlOptimizer）**：`VideoCardAdapter` 复用单个圆角 `ViewOutlineProvider` 实例；`ImageUrlOptimizer.appendBiliResize` 移除每张封面与头像绑定时的 `lowercase()` 与多余 `trim()` 临时字符串分配。

## v5.128.0 (177)
- **标签栏焦点防抖与零分配绑定（ChipAdapter）**：当标签列表不变仅切换选中项时改为 `setSelected` 局部 payload 刷新，避免 `notifyDataSetChanged()` 引发遥控器焦点跳动；点击与焦点监听移至 ViewHolder 初始化一次性注册。
- **评论表情同步 LRU 缓存（CommentEmoteRenderer）**：新增 64 条表情 Drawable LRU 缓存，热门表情在单次 `SpannableStringBuilder` 渲染中同步命中，消除滚动评论时的文字跳图标闪烁与重复重排。
- **直播弹幕零分配关键词过滤（DanmakuFilter）**：优化 `shouldAllowLive` 为直接索引遍历本地与云端关键词列表，消除每条直播弹幕的列表合并分配。

## v5.127.0 (2027-01-02)
- **快进缩略图 3 页 LRU 缓存与 RGB_565 解码**：`VideoshotPreviewer` 由单页缓存升级为 3 页 LRU 缓存并使用 `Bitmap.Config.RGB_565` 解码雪碧图（单页内存减半），遥控器左右微调跨分片边界时 0ms 命中不再重复拉图/解码或闪烁空白。
- **评论列表零分配绑定与快切优化**：`CommentAdapter` 在切换排序或切换视频时跳过无重叠主线程 `DiffUtil`，将头像/配图/卡片点击监听一次性绑定到 ViewHolder 并消除每项绑定时的临时集合与 `String.format` 分配，提升详情页与播放器评论侧边栏滚动流畅度。

## v5.126.0 (2027-01-02)
- **首页焦点预取全链路 CDN 连接预热**：`MainActivity` 首页网格卡片（点播视频与直播间）焦点停留预取写入流缓存后，立即触发 `prewarmStreamConnections` / `prewarmMediaConnection` 提前完成 DNS + TCP + TLS 握手，缩短首页直达播放的首帧出画等待。
- **首页氛围光 LRU 色彩缓存与零分配渐变**：`AmbientBackdropHelper` 新增 128 条封面主色 LRU 缓存（回看已聚焦卡片 0ms 命中，跳过重复的 Coil 软解与磁盘读取），新增色差阈值跳过视觉无差异的 4K 全屏渐变动画重建，并复用 `ArgbEvaluator` 与颜色数组减少每帧堆分配。

## v5.125.0 (2027-01-02)
- **「随心看」双步前瞻预取与 CDN 预热**：`TvChannelFeed` 换台预取由单步扩展至 2 步前瞻（`peekPrefetchTargets(lookahead = 2)`），连续按频道键切台不再二次冷等；移除缓存满时的整表清空改为逐出最旧条目，并在预取写入后立即触发 `prewarmStreamConnections` 预热音视频 CDN 连接。
- **直播换台与空间/浮层起播全链路预热**：`LivePlayerActivity` 邻台预取延迟由 `2500ms` 缩短至 `1200ms` 并预热邻台直播 CDN 连接；同步补齐播放器底部推荐/选集浮层及 UP 主空间页（视频/直播）的 CDN 连接预热，缩短切台与点击起播的首帧等待。

## v5.124.0 (2027-01-01)
- **高密度弹幕零抖动位图池**：`DanmakuOverlayView` 离屏位图池容量由 16 提升至 48，新增最佳适配（best-fit）近似尺寸位图复用策略（`selectReusableBitmapIndex`）并消除每条弹幕生成时的 `Triple` / `FontMetrics` 临时对象分配，显著降低高密度弹幕场景下的位图反复销毁重建与 4K 播放掉帧风险。
- **详情页与搜索页全链路 CDN 连接预热**：详情页进页预取、分 P/合集选集聚焦预取、相关推荐聚焦预取以及搜索结果（视频/直播）聚焦预取在写入流地址缓存后立即触发 `prewarmStreamConnections` / `prewarmMediaConnection`，提前完成 DNS + TCP + TLS 握手，缩短从详情页/选集/搜索页点击起播的首帧出画等待。
  
## v5.123.0 (versionCode 172)

- **冷启动并发预加载优化（`BiliApp` / `MainActivity`）**：
  - 在 `BiliApp.onCreate()` 阶段将首页磁盘快照读取（`HomeFeedDiskCache.load`）与 Coil `ImageLoader` / 磁盘缓存初始化提前至后台 IO 线程并发执行，与 `MainActivity` 布局加载重叠，消除首屏主线程同步磁盘 I/O 阻塞；
  - 首页封面预取上限由 12 张扩展至 16 张，冷启动与切换标签时提前覆盖首屏下方 1 行卡片，减少滚屏露白。
- **长视频弹幕跨 6 分钟分段无缝预加载（`PlayerActivity`）**：
  - 新增 `danmakuLookaheadSegment()`，在每个 6 分钟弹幕分段结束前 30 秒自动预拉下一分段 Protobuf 弹幕，消除长视频播放到 06:00 / 12:00 / 18:00 等分界点时短暂无弹幕的空窗期。

## v5.122.0 (versionCode 171)

- **直播断流一键恢复与备用线路预热（`LivePlayerActivity`）**：
  - 修复直播流在 3 次重试耗尽或处于报错/空闲态时，按确定键仅对已过期旧地址重复 `prepare()` 导致无法恢复的问题；现检测到 `playerError != null` 或 `STATE_IDLE` 时按确定键直接重新拉取新流地址一键恢复；
  - 起播与切线时自动对下一条备用 CDN 线路做异步连接预热（`prewarmMediaConnection`），缩短左键手动切线或异常自动切线时的首帧耗时。
- **遥控操作降步与弹窗一致性优化（`SettingsActivity` / `TvDarkModal`）**：
  - 设置页「默认播放倍速」从旧版底部倍速胶囊统一改为与播放器一致的右侧抽屉（`TvDarkModal.showRightSheet`），消除弹出位置割裂；
  - 修复「发现页分区管理」切换单个分区显隐后焦点跳回第 1 项的问题，连续编辑多个分区时保持当前焦点行；
  - 带主操作的提示弹窗（如解析失败「重新加载」、主播未开播「进入主播空间」）默认聚焦主操作按钮而非「关闭」，减少 1 次方向键操作。

## v5.121.0 (versionCode 170)
- **首页 / 搜索 / UP 空间 / 详情推荐卡片滚屏流畅度优化（`VideoCardAdapter` 热路径零正则零重绑）**：
  - 将 `OnClickListener`、`OnLongClickListener`、`OnFocusChangeListener` 从 `bind()` 提至 `VideoViewHolder.init` 一次性绑定复用，消除快速方向键滚屏时每次卡片复用的闭包分配与监听器重建；
  - 将 `formatDuration` 与 `formatViews` 从每次构造 `Formatter` + 正则解析的 `String.format` 改为纯整数运算拼装，降低快速翻页时的主线程耗时与 GC 抖动。
- **修复搜索结果页切排序、切分类与返回时焦点丢失（`SearchActivity` 遥控交互 Bug）**：
  - 修复在搜索结果网格内按 `MENU` 切排序或按 `CHANNEL_UP / DOWN` 切分类时因 `autoFocusResults = false` 导致列表刷新后焦点丢回左侧键盘的问题；
  - 修复在分类栏或排序按钮切换新分类后立刻按 `DPAD_DOWN` 时焦点误落到旧分类卡片并在新结果到达后丢失的问题（加载中按下键标记 `pendingFocusResults`，新结果到达自动落焦第 1 张卡片）；
  - 记录 `lastFocusedResultPos`，从视频/详情页返回搜索结果页若焦点悬空自动恢复至原卡片位置。

## v5.120.0 (versionCode 169)
- **修复播放时按菜单键进「播放倍速」面板在底部展开与焦点回位异常（真机交互 Bug）**：定位根因——从右侧快捷菜单（`btnQuickSpeed`）进入倍速时未收起右侧菜单且 `layoutCustomController` 不可见，导致 `showSpeedPicker` 无锚点并回落到屏幕正下方弹出横向胶囊，与右侧菜单冲突且关闭不回焦点。现改为从右侧菜单进入倍速时收起主菜单并在右侧原位展开统一风格的 `showRightSheet` 倍速列表（与画质/字幕/音轨/章节完全一致）：选定即生效回视频，按返回或左键取消则自动回到菜单栏原按钮（同步为画质/字幕补齐取消回位）；从底部快捷条点击倍速仍保留在按钮正上方弹出并精准回位。
- **全面修复 UP 主空间页（`SpaceActivity`）焦点路径、切标签/切排序丢焦点与返回焦点恢复（真机交互 Bug）**：
  - 修复在标签行按右键切 Tab 立刻按下键或网格内按 `MENU` 切排序时列表异步替换导致焦点丢失/乱跳到顶栏的问题（加载前先停靠焦点至当前激活标签，加载完成后精准落回目标卡片）；
  - 为 `SpaceTabCache` 补齐 `lastFocusedPos` 记忆，切标签再切回保留原浏览位置；返回空间页若焦点丢失自动恢复至上次聚焦卡片；
  - 补齐顶部按钮行（直播中 ↔ 首页 ↔ 排序 ↔ 关注）显式左右跳转与上下/左右边界钳制，防止按右键或上键焦穿出界。
- **详情页操作栏焦点边界与返回兜底**：`DetailActivity` 操作栏补齐最左/最右边界钳制，`onResume` 若无焦点自动落回「播放」按钮，避免返回详情页后焦点悬空。

## v5.119.0 (versionCode 168)
- **修复从播放器返回详情页再点播放重头开始（真机续播 Bug）**：定位根因——`DetailActivity` 仅在 `onCreate` 读取 Intent 中的初始进度，从 `PlayerActivity` 按返回键回到详情页后未同步 `WatchProgressStore` 最新进度，导致再点播放（或按遥控器播放键）仍传入 `startSec = 0` 从 00:00 重播。现于 `onCreate` / `onResume` 实时同步会话内观看进度，播放按钮提示动态展示「继续播放 MM:SS」或「已看完 · 重新播放」，再次点击精准续播。
- **DASH 音视频双轨 CDN 连接预热（起播与切集首帧提速）**：`BiliHttpClient.prewarmStreamConnections` 按域名去重后并行预热 `videoUrls` 与 `audioUrls` 首个 CDN 节点的 DNS/TCP/TLS 连接，覆盖首页/搜索/UP空间/详情页/播放器推荐架悬停预热及下一集预热全链路，消除音视频跨 CDN 节点时的音频轨冷握手等待（同域名零额外请求）。

## v5.118.0 (versionCode 167)
- **修复进视频点播放需按两次才起播（真机核心 Bug）**：定位根因——预取缓存命中时 `PlayerActivity.startExoPlayback` 在 `onCreate` 阶段（`onStart` 尚未执行、`lifecycle < STARTED`）即被调用，导致 `playWhenReady` 设为 `false` 且未标记 `wasPlayingBeforeStop = true`，`onStart` 到达后播放器一直停在首帧暂停态。现通过 `resolveAutoPlayStart` 在 `onCreate` 提前就绪时自动挂起并在 `onStart` 立即起播与音频淡入，同时修复 `onStop` 缓冲期切后台未记录 `playWhenReady` 的同类问题（同步覆盖直播页）。
- **修复首页刷新后焦点误跳到「随心看」（真机核心 Bug）**：定位根因——在卡片网格内按菜单键刷新时，`fetchPage(reset=true)` 先将 `rvVideos` 设为 `INVISIBLE`，导致系统将焦点强行甩给顶部最左的「随心看」按钮并清空待恢复标记。现改为隐藏列表前先将焦点稳妥停靠至当前激活分区标签，刷新完成后自动恢复至目标卡片位置（推荐刷新回第 1 张新卡，其他分区保留原位索引）。
- **修复顶部「回溯」按钮遥控器移不到/点不到（真机核心 Bug）**：定位根因——原逻辑在离开推荐分区即隐藏 `btnUndoRefresh`，遥控器从推荐向右经由发现/动态/番剧/直播/我的移动时触发 110ms 切栏导致回溯按钮中途消失，且缺少焦点动效与左右直达路由。现改为只要存在回溯历史即保持可见（点击自动切回推荐并恢复），补齐顶部栏焦点监听与 `navLibrary ↔ btnUndoRefresh ↔ navSearch` 显式左右焦点直达。
- **点播 4K/8K 官方镜像 CDN 三级优选 + 播放器 `CH-` 对称回退上一条视频**：`BiliVideoApi.rankVodStreamUrls` 优先国内官方镜像 CDN、降级 PCDN/裸 IP 节点；`PlayerActivity` 新增 `previousVideoStack`（20 条），`CH+ / CH-` 在推荐流中前后对称换台。

## v5.117.0 (versionCode 166)
- **UP 主空间开播自动预热直播流 + 一键排序与切栏**：`SpaceActivity` 检测到 UP 主正在直播时立即异步预取直播流写入 `LiveStreamPrefetchCache` 并预热 CDN 连接（点击「直播中」即秒开）；同时支持 `MENU` 键一键轮切投稿排序、`CHANNEL_UP / DOWN` 直接切换空间标签（5–10 步减为 1 步）。
- **搜索结果页一键排序与频道键切分类**：`SearchActivity` 结果页支持任意行按 `MENU` 键一键轮切排序方式、按 `CHANNEL_UP / DOWN` 直接循环切换视频 / 番剧 / 直播 / UP 主分类（命中 `SearchResultCache` 时 0ms 瞬切）。

## v5.116.0 (versionCode 165)
- **动态 / 收藏频道补齐悬停流预热（秒开起播）**：修复 `MainActivity` 聚焦悬停预取因 `cid == 0` 提前返回的问题，对动态、收藏夹等不含初始 `cid` 的视频卡片自动解析 `cid` 并预取流地址 + 预热 CDN 连接，点击起播解析耗时由 ~600–1000ms（两次串行 RTT）降至 ~1–2ms（缓存命中）。
- **首页遥控器快捷直达（少按 3–6 次键）**：首页任意位置按遥控器搜索键（`KEYCODE_SEARCH`）一键直达搜索页；按频道加/减键（`CHANNEL_UP` / `CHANNEL_DOWN`）直接循环切换顶部分区（推荐 / 发现 / 动态 / 番剧 / 直播 / 我的），无需先退回顶部导航栏。

## v5.115.0 (versionCode 164)
- **直播一键切线（5 步减为 1 步）**：直播播放页新增遥控器左键（`DPAD_LEFT`）直接轮切下一条可用直播线路（单线路时自动刷新直播流），并在 HUD 副标题展示「左键切线 / 右键选台」快捷提示，大幅缩短直播卡顿时的手动切线操作路径。
- **详情页选集/合集悬停预热与一键起播**：`ChipAdapter` 支持焦点回调，`DetailActivity` 在遥控器聚焦分 P 或合集剧集芯片 300ms 后自动预取对应流地址并触发 CDN 预热（点选即命中缓存秒开）；同时支持在详情页任意位置按遥控器播放/暂停键直接起播当前选集。

## v5.114.0 (2027-01-01)
- **播放器内推荐/选集/UP投稿架焦点悬停秒播与防掉帧优化**（`MiniRelatedAdapter`、`PlayerActivity`）：
  - 为播放器底部推荐架（`相关推荐 / 选集 / UP更多投稿`）补齐 2 行前瞻小封面预取（`320×180`、RGB_565、去重上限 128）与 450ms 焦点悬停播放流预热（直入 `StreamPrefetchCache` 并触发 CDN HTTP/2 温连接预建连，兼容分 P/番剧 `epId`），播放中按下方推荐架切视频同样享受秒播体验。
  - `MiniRelatedAdapter` 新增 `boundCoverUrl` 去重、稳定监听复用及跨 Tab 不相交快路径（`isDisjointSwap`），切换「相关推荐 ↔ 选集 ↔ UP投稿」跳过主线程 O(N²) `DiffUtil` 重算，减少 4K 播放叠加浮层时的掉帧抖动。
- **评论区滚动流畅度与内存减负**（`CommentAdapter`）：
  - 复用静态 `OVAL_OUTLINE_PROVIDER` 与头像焦点监听，新增 `boundAvatarUrl` / `boundThumbUrl` 去重跳过重复图片绑定，并将评论缩略图改为 `crossfade(false)` + `allowRgb565(true)`（内存减半、消除快速方向键滚屏时的跨帧混合掉帧）。
- **单元测试补充**：新增 `MiniRelatedAdapter.isDisjointSwap` 跨 Tab 快路径判定单元测试。

## v5.113.0 (2027-01-01)
- **直播跨页焦点悬停秒播（共享 `LiveStreamPrefetchCache`）**（`LiveStreamPrefetchCache`、`BiliApp`、`MainActivity`、`SearchActivity`、`LivePlayerActivity`）：
  - 新增进程级共享直播流预热缓存（8 条 LRU、90 秒 TTL，按 `roomId:qn` 隔离），缓存落盘同时自动触发目标 CDN 节点 1-byte HTTP/2 温连接预建连（携带 `LIVE_REFERER`）。
  - 为首页直播分区与搜索直播结果卡片补齐 450ms 焦点悬停预热，`LivePlayerActivity` 全面接入共享缓存，从首页/搜索点击直播间与上下换台均可直接命中热流与热连接，消除进房流解析等待。
- **单集点播遥控器一键切下一个推荐视频 + 提前预热秒切**（`PlayerActivity`）：
  - 观看单集视频时按遥控器 `CHANNEL_UP` / `MEDIA_NEXT` 不再仅提示「已经是最后一集了」，而是直接无缝切播待播队列首位推荐视频，将常用切视频操作从 4 次按键（下→下→右→确定）缩减为 1 次按键。
  - 单集视频加载完相关推荐后自动延迟 3.5 秒提前预热首位推荐视频的播放流与 CDN 连接，使一键切下一条与片尾自动连播均可秒开。
- **单元测试补充**：新增 `LiveStreamPrefetchCache` 命中、TTL 过期、下播房间过滤与 CDN 预热联动单元测试。

## v5.112.0 (2027-01-01)
- **直播起播与换台流解析提速 + 去 PCDN 劣质节点与跨协议双保险**（`BiliLiveApi`）：
  - 将 `fetchLiveStreamInfo` 中的 `getRoomPlayInfo` 与 `getInfoByRoom` 由严格串行改为 `coroutineScope` + `async` 并行请求，消除每次进直播间或换台额外等待 1 次完整网络 RTT 的延迟。
  - 移除原始遍历前 6 条即截断的限制，新增 `BiliLiveApi.rankLiveStreamUrls`：将官方 CDN 节点严格排在 PCDN 节点（`*.mcdn.bilivideo.cn`、`*.szbdyd.com`、`xy*x*` 等）之前，并将 HLS 与 FLV 官方线路交替编排进备用池（上限 8 条），避免单一协议占满备用槽位导致卡顿切线无法跨协议脱困。
- **直播卡顿快切与双向相邻频道预热**（`LivePlayerActivity`）：
  - 直播缓冲卡顿自动切线看门狗超时由 `10.0s` 缩短至 `6.0s`（-40% 黑屏转圈死等），遇波动节点更快切至跨协议备用线路。
  - 将相邻频道预热由仅预热「下一台」升级为「下一台 + 上一台」双向预热（同步对主线路执行 1-byte HTTP/2 温连接预建连），遥控器上下换台均可秒切，并补充 `BTV_PERF live_ready_ms` 首帧出画打点。
- **单元测试补充**：新增 `BiliLiveApi.isLivePcdnUrl`、`rankLiveStreamUrls` 排序/去重与 `LivePlayerActivity.adjacentRoomIndices` 单元测试。

## v5.111.0 (2027-01-01)
- **WBI 签名密钥跨冷启动持久化缓存与跨零点校验**（`WbiSigner`、`AuthStorage`、`BiliFeedApi`、`BiliVideoApi`）：
  - 将 WBI `mixinKey` 与获取时间戳持久化至本地存储，二次冷启动复用当日有效密钥（需同时满足 6 小时 TTL 与 UTC+8 同自然日，精准匹配 B 站 00:00 CST 日轮换），消除每次冷启首个推荐流、视频起播、搜索、弹幕或评论接口前串行阻塞的 `/x/web-interface/nav` 整次网络往返（约 150–400ms → `0ms`）。
  - 为推荐流与起播流接口补充 WBI 签名失效码（`-403` / `-400` / `-352`）自动失效缓存并重试一次，同时新增 `BTV_PERF wbi_key_ms` 打点以量化冷启首签耗时。
- **详情页 / 播放器互动状态 5 路并发聚合**（`BiliVideoApi`、`BiliApi`）：
  - 将登录态下「是否点赞 / 是否投币 / 是否收藏 / 是否关注 UP / 是否在稍后再看」5 路严格串行 HTTP 请求改为 `coroutineScope` + `async` 全并发执行，墙钟耗时由 5 个串行 RTT 压降至 1 个并发 RTT（理论提速 3–5×），单路异常独立降级不影响其余状态高亮，并新增 `BTV_PERF interact_state_ms` 打点。
- **单元测试补充**：新增 `WbiSigner.isFreshKey`（6 小时 TTL、UTC+8 跨零点边界、时钟回拨、异常长度）与 `isWbiRetryableCode` 单元测试。

## v5.110.0 (2027-01-01)
- **视频详情页全链路并行加载与进页即预热播放流**（`DetailActivity`）：
  - 进详情页时若携带 `cid` 立即启动 `prefetchDetailStream`（同步触发 CDN HTTP/2 温连接预建连），不再等待 `fetchVideoDetail` 返回；同时将仅依赖 `bvid` 的「相关推荐」与「视频标签」改为与 `fetchVideoDetail` 并发请求，消除整次串行网络往返延迟（约 250–450ms），并新增 `BTV_PERF detail_ready_ms` / `detail_related_ms` 性能打点。
- **详情页相关推荐 2 行前瞻预取、焦点悬停秒播与长按直播**（`DetailActivity`）：
  - 补齐详情页 4 列相关推荐网格的 `onItemFocusedAt` 2 行前瞻封面预取（去重上限 192）与 450ms 焦点悬停播放流预热，滚动翻页无白图闪烁、点击卡片即享秒播。
  - 新增相关推荐卡片长按确定键直接进入播放器开播（省去进详情页再点播放的 2 次遥控器按键）。
- **单元测试补充**：新增 `DetailActivity.computeLookaheadCoverRange` 边界单元测试。

## v5.109.0 (2027-01-01)
- **搜索响应秒出与遥控键盘联想提速**（`SearchResultCache`、`SearchActivity`）：
  - 新增 3 分钟 TTL 内存 LRU 搜索结果缓存（按「关键词 + 分类 + 排序」隔离，上限 16 组），遥控器左右横扫「视频 / 专栏 / 影视 / 番剧 / UP 主 / 直播」或切换排序再回看时 `0ms` 秒出结果，消除重复网络等待与加载闪烁；再次点击「搜索」或「重试」自动绕过缓存强制刷新，并补充 `BTV_PERF search_ms` 打点。
  - 搜索联想词防抖由 `220ms` 缩短至 `120ms`（响应延迟降低 45%），并接入 32 组联想词缓存，遥控器按退格键或回退前缀时 `0ms` 秒显联想词条。
- **单元测试补充**：新增 `SearchResultCache` 大小写归一化、分类隔离、TTL 过期与联想词缓存单元测试。

## v5.108.0 (2027-01-01)
- **播放器全链路切换 OkHttpDataSource（HTTP/2 音视频复用 + 温连接池 + DNS 偏好生效）**：
  - 引入 `media3-datasource-okhttp`，点播（`PlayerActivity`）与直播（`LivePlayerActivity`）全面替换原有 `HttpURLConnection`（`DefaultHttpDataSource`），DASH 音视频双轨在同一 CDN 节点共享单条 HTTP/2 TLS 连接并复用温连接池，显著减少起播、切集、快进与换台的重复握手延迟。
  - 专用 `mediaHttpClient` 继承 `IpPreferenceDns`（用户在设置中选择的 IPv4/IPv6 策略首次对点播/直播视频流生效），同时隔离 B 站 Cookie 不向第三方 CDN 泄露。
- **CDN 温连接预建连与卡顿快切**：
  - 首页、搜索页、空间页、详情页及下一集/下一频道预热流地址完成后，后台自动向目标 CDN 节点发送 1 字节 `Range: bytes=0-0` 探测包预热 DNS/TCP/TLS 连接（按域名 45 秒冷却去重），点击播放或切集时直接复用热管道拉取首帧。
  - 点播缓冲卡顿看门狗超时由 `8.5s` 缩短至 `5.5s`（-35% 卡顿死等），遇劣质 CDN 节点更快自动切至备用线路。
- **单元测试补充**：新增 `BiliHttpClient.shouldPrewarmMediaHost` 冷却策略与 `StreamPrefetchCache.onStreamCached` 预热联动单元测试。

## v5.107.0 (2027-01-01)
- **快进快退 / Seek 跟手与 4K 硬解定位提速**：
  - 遥控器长按左右键/快进快退键连续拖动后松手立即提交 `seekTo`（消除原有 450ms 松手死等）；单次/连按步进防抖由 `450ms` 缩短至 `260ms`（保留连按叠加窗口的同时响应提速 42%）。
  - `ExoPlayer` 配置 `SeekParameters(2.5s, 2.5s)` 就近关键帧定位，避免 4K/8K 硬解器每次 seek 从上一个完整 GOP 逐帧解码导致卡顿；提交 seek 时同步预拉目标 6 分钟分段弹幕并增加 `BTV_PERF seek_ready_ms` 性能打点。
- **弹幕爆发期渲染防掉帧（Bitmap 复用池 + 单帧限流）**：
  - `DanmakuOverlayView` 新增 64px×16px 分桶 Bitmap 复用池（上限 16 块）与复用离屏 `Canvas`，消除高密度弹幕下每秒数 MB 原生 Bitmap 反复创建/回收引发的 GC 卡顿；单次刷新周期新增 `MAX_SPAWN_PER_TICK = 4` 栅格化上限，防止高能爆发帧一次性阻塞主线程掉帧。
- **更新包缓存复用修复**（`UpdateManager`）：修复国内 CDN 镜像检查更新返回 `assetSizeBytes = 0` 时，取消安装器重试会绕过已校验本地 APK 缓存并重复下载的问题；改为统一经由 ZIP 结构与 `AndroidManifest.xml` 完整性校验复用本地缓存包。
- **单元测试补充**：新增 `PlayerKeyRouter` 快进提交策略、`DanmakuOverlayView.bucketBitmapDim` 与 `UpdateManager.isCachedApkReusable` 单元测试。

## v5.106.0 (2027-01-01)
- **高能弹幕进度条全链路重构与修复**：
  - **补全长视频全片高能数据**：`PlayerActivity` 新增低优先级后台分段补全（起播稳定 1.5s 后补拉缺失的 6 分钟分段，仅提取轻量 `FloatArray` 时间戳，不缓存未播分段文本、不触碰 15,000 条渲染上限，超长视频自动均匀采样上限 20 段），彻底修复 >6 分钟视频后半段高能曲线归零的问题。
  - **修正重复弹幕合并导致的计数失真**：`PlayerDanmakuCoordinator` 在 `DanmakuFilter.filterAndMerge` 之前直出原始分段时间戳给高能统计；`DanmakuHeatmap` 同时支持解析 `"×N"` 合并权重，还原真实高能刷屏波峰。
  - **自适应分桶与稳健归一化**：按视频时长动态调整分桶数（40 / 72 / 96 / 120 桶），改用 `max(p98, max*0.85, 1)` 归一化并移除 `0.06f` 假底噪台阶，避免稀疏视频顶格削平与低密度锯齿。
  - **进度条绘制对齐、Path 缓存与双色高亮**：`ChapterProgressBar` 将每个桶精确对齐至时间区间中心 `((i+0.5)/n)*w` 并使用对称三次贝塞尔平滑衔接首尾；缓存高能 Path 消除每 180ms 进度刷新时的主线程重复重建；新增已播（主题青色）/未播（柔和白）双色分区高亮。
  - **刷新时机与单元测试**：改用版本号替代 `items.size` 避免 15k 截断后不再刷新，并在 `STATE_READY` 立即触发刷新与补全；补充高能权重还原、多段聚合、稀疏分布与分段采样单元测试。

## v5.105.0 (2027-01-01)
- **搜索页与 UP 主空间页焦点预热秒播**：扩展 `StreamPrefetchCache` 支持按 `bvid` 直接反查已预热的 `cid` 与播放流（`takeByBvid`），为 `SearchActivity` 与 `SpaceActivity` 接入 450ms 焦点悬停流预热（后台自动补齐 `cid` 并缓存流地址），`PlayerActivity` 在无 `cid` 直开时优先命中缓存，省去 `fetchVideoDetail` + `fetchPlayStream` 双次串行网络往返；同步为 `SpaceActivity` 接入 2 行前瞻封面预取。
- **多集/番剧提前预热下一集 & 直播换台提速**：点播多集/番剧在起播 `STATE_READY` 稳定 3 秒后即后台预热下一集流地址（并补齐番剧 `epId` 透传），无需等到 65% 进度，手动切下一集也能秒切；直播播放器 `LivePlayerActivity` 调优起播缓冲阈值（`1000ms → 600ms`）并在稳定播放 3 秒后预热相邻下一频道流地址，同时增加 `BTV_PERF live_resolve_ms` 性能打点。
- **单元测试补充**：新增 `StreamPrefetchCache.takeByBvid` / `containsFreshForBvid` 单元测试。

## v5.104.0 (2027-01-01)
- **冷启动首页秒开（推荐流磁盘快照）**：新增轻量级 `HomeFeedDiskCache`（按账号隔离、24 小时 TTL、原子异步落盘），进程重启后再次打开 BTV 时直接从本地快照渲染首页推荐卡片并复用 Coil 本地封面缓存，无需等待网络往返即可秒出首屏与首焦；快照超过 5 分钟时仅在用户未离开首行时后台静默刷新，不打断浏览。
- **长列表翻页前瞻预取与卡片绑定减负**：首页与搜索结果页在遥控器焦点移动时自动前瞻预取后续 2 行封面并去重；移除 `VideoCardAdapter` 中每次焦点切换都触发的冗余标题排版重算与重复图片/头像绑定，消除 `MainActivity` 焦点切换时的线性索引扫描，提升连续方向键翻页流畅度。
- **测试与冒烟验证升级**：新增 `HomeFeedDiskCache` 单元测试；Android TV 模拟器冒烟脚本新增 `force-stop` 二次冷启动打点，直接对比首次冷启动（`source=network`）与二次冷启动（`source=disk_cache`）的 `BTV_PERF` 首屏耗时。

## v5.103.0 (2027-01-01)
- 跨页面视频流秒开预热：新增共享 `StreamPrefetchCache`（8 条 LRU、240s TTL），首页焦点在视频卡片停留 ≥450ms 或详情页加载完成拿到 `cid` 时后台静默预解析播放流，`PlayerActivity` 起播优先命中缓存，把常见点击/详情进播的流解析等待从 ~775ms 压至接近 0ms；补充 `BtvCoreUnitTest` 单元测试验证缓存命中、过期与 LRU 淘汰。
- 播放器首帧起播缓冲阈值优化：`PlayerActivity` 的 `DefaultLoadControl` 将起播缓冲门槛由 `1500ms` 降至 `750ms`、卡顿恢复门槛由 `3000ms` 降至 `2000ms`（保持 `minBufferMs=15000` / `maxBufferMs=45000` 不变），兼顾 4K/8K 持续缓冲与更快首帧出画。

## v5.102.0 (2027-01-01)
- 冷启动首屏加速：`MainActivity` 启动不再串行等待 `ensureBuvid()`（已有缓存时同步首屏上屏，冷启时直接发起首屏推荐流并后台并行预热 `buvid4`），并将非首屏必需的登录态检查（1.5s）与多源更新探测（2.5s）错峰执行，把首屏带宽和连接池完全让给首页推荐与封面加载。
- 播放器起播与切集加速：`PlayerActivity.loadPart()` 改为优先独享发起 `fetchPlayStream()` 并在拿到流地址后立即触发 `startExoPlayback()` 缓冲首帧，将相关推荐、SponsorBlock、进度条雪碧图、在线人数、字幕/章节与合集补充等 7 项非首帧请求延后至起播发起后并行加载，减少首帧前网络与主线程竞争。
- 新增 `BTV_PERF` 关键路径耗时打点（`cold_start_first_feed_ms`、`play_resolve_ms`、`play_ready_ms`）并在模拟器冒烟输出中汇总，便于真机与 CI 量化对比优化收益。

## v5.101.0 (2027-01-01)
- 修复 `TvToast.show` 在非 Activity 上下文（如 `applicationContext`）从后台线程调用时直接触发 `Toast.makeText` 导致 `Can't toast on a thread that has not called Looper.prepare()` 的潜在崩溃，改为自动派发至主线程执行。
- 修复局域网服务资源泄漏与 HTTP 规范问题：`LanSearchServer.start()` 与 `LanLogServer.start()` 在初始化中途异常时通过 `.onFailure { stop() }` 及时释放已绑定的 `ServerSocket` 与线程池；同时修复 `LanLogServer` 对 `HEAD` 请求仍输出响应体的问题。
- 补全 `DetailActivity`（操作提示条失焦回调 `tvDetailActionHint.post`）与 `SearchActivity`（软键盘首焦回调 `rvKeypad.post`）的 `isFinishing || isDestroyed` 退出态护栏。

## v5.100.0 (2027-01-01)
- 修复 CI 模拟器冒烟脚本误报：将 `scripts/emulator_smoke.sh` 中 `FATAL EXCEPTION` / `JNI DETECTED ERROR` / `Fatal signal` 崩溃检测精确收紧至 `com.bililitetv` 包名及实测进程号（`PID1`/`PID2`），避免 Android TV 模拟器无关系统服务启动期异常造成误伤，同时完整保留对 BTV Java/Native/JNI 崩溃与 ANR 的拦截。
- 修复播放器退出态清理遗漏：`PlayerActivity.onDestroy()` 补齐 `tvSponsorNotice.animate().cancel()` 与 `commitSeekRunnable` 移除，并为 `tvCtrlFocusHint.post` 和 `layoutCtrlQuickBar.post` 补齐退出态与挂载态护栏。
- 加固首页延迟聚焦生命周期防护：`MainActivity` 新增 `postFocusIfAlive` 辅助方法，统一为 12 处 `rvVideos.post` / `rvFavFolders.post` 延迟聚焦回调增加 `!isFinishing && !isDestroyed && isAttachedToWindow` 校验。

## v5.99.0 (versionCode 148)
- **详情页评论侧边弹窗延迟首焦护栏**（`DetailActivity`）：为 `showCommentsPopupDialog` 加载完成与命中缓存后的两处 `rv.post` 首焦回调补齐 `isFinishing || isDestroyed || !dialog.isShowing` 校验。
- **首页顶部导航栏防抖切页与失焦恢复退出态护栏**（`MainActivity`）：为 110ms 焦点防抖 `Runnable` 与失焦恢复 `v.post` 补齐 `isFinishing || isDestroyed`、`v.isAttachedToWindow` 校验并及时清空 `pendingTopTabRunnable`。
- **搜索页与 UP 主空间方向键切换延迟聚焦退出态护栏**（`SearchActivity`、`SpaceActivity`）：为方向键切换分类/排序进入列表及返回标签栏的 5 处 `rv.post` 首焦回调统一补齐退出态校验。

## v5.98.0 (versionCode 147)
- **全局深色弹窗延迟聚焦与展示失败护栏**（`TvDarkModal`）：为 `showChoiceList`、`showBottomActionDock`、`showRightSheet`、`showSpeedCapsule` 的 `post` 首焦回调补齐 `dialog.isShowing && isAttachedToWindow` 校验，并修复 `showQrPrompt` 与 `showQrDiagnostic` 未检查 `safeShow` 返回值即抢焦的问题。
- **动态/评论 UP 头像缓存改为有界 LRU**（`BiliSocialApi`）：将 `upAvatarCache` 由无上限 `ConcurrentHashMap` 改为 400 条容量上限的同步 LRU 缓存，避免长时间大屏浏览导致内存持续累积。
- **图片 CDN 缩放后缀跳过含 `#` Fragment 链接**（`ImageUrlOptimizer`）：避免对含 `#` 锚点的 B 站图片 URL 错误拼接 `@...webp` 缩放后缀。

## v5.97.0 (versionCode 146)
- **检查更新多源竞速慢连接强制取消修复**（`UpdateManager`）：为 `fetchReleaseFromGithubApi` 与 `fetchReleaseFromGradleMirror` 登记在途 OkHttp `Call`，并在 `checkLatestReleaseResult` 与 `probeBestDownloadRoute` 的 `finally` 块中统一 `call.cancel()`，避免镜像已快速返回后仍被慢速直连 GitHub 阻塞 5–10 秒。
- **直播防刷屏过滤器系统时钟回拨兜底**（`DanmakuFilter`）：在 `LiveAntiSpamFilter.shouldAllow` 的去重窗口与每秒频控清理中补齐负时间差保护，避免 Android TV 开机 NTP 校时回拨导致正常直播弹幕被误屏蔽。

## v5.96.0 (versionCode 145)
- **专栏/动态 HTML 实体双重反转义与 Emoji 增补字符解码修复**（`BiliHtmlParser`）：调整 `&amp;` 至命名及数字实体解码之后替换，避免 `&amp;lt;` / `&amp;#39;` 被二次反转义；数字与十六进制实体改用 `Character.isValidCodePoint` + `Character.toChars` 解码，修复 Emoji 等 `> 0xFFFF` 增补字符被截断为乱码的问题。
- **播放器字幕与章节元数据 WBI 签名异常兜底**（`BiliVideoApi`）：将 `fetchPlayerMeta` 中的 `wbiSigner.signParams` 纳入 `runCatching` 保护，避免弱网或冷启动 `/nav` 抖动时抛出未捕获异常。
- **详情页互动状态查询协程取消传播修复**（`BiliApi`）：为 `fetchVideoInteractState` 内挂起调用 `feed.isInToView(aid)` 补齐 `CancellationException` 透传，避免快速切页时吞掉协程取消信号。

## v5.95.0 (versionCode 144)
- **横向分类标签栏滚动误取消防抖切换修复**（`ChipAdapter`）：新增 `pendingFocusPos` 跟踪待切换位置，仅当离屏节点为当前待切换项或持有焦点时才取消 110ms 防抖回调，避免横向滚动触发无关标签离屏时误吞新聚焦标签的自动切换，并补齐回调前 `isAttachedToWindow` 校验。
- **视频卡片离屏缩放动画清理与悬停预览离屏防护**（`VideoCardAdapter`）：在 `onViewDetachedFromWindow` 与 `onViewRecycled` 中取消在途缩放动画并复位 `scale`/`elevation` 与激活态，同时为悬停预览回调与封面恢复补齐 `isAttachedToWindow` 校验。
- **播放器快捷菜单延迟补焦防抢焦与退场动画退出态护栏**（`PlayerOverlays`）：`setQuickMenuVisible` 延迟补焦改为仅在菜单容器完全失焦且宿主未退出时触发，防止用户快速下移选项被拉回原按钮；退场动画 `withEndAction` 补齐退出态校验。

## v5.94.0 (versionCode 143)
- **氛围背光 Context 泄漏与离屏动画防护**（`AmbientBackdropHelper`）：Coil 取色请求改用 `applicationContext` 避免切页期间短时持有 Activity 引用，并在 `animateGlowTo` 入口与每帧 `ValueAnimator` 回调中校验 `targetView.isAttachedToWindow`，离屏时自动取消动画。
- **评论楼中楼弹窗生命周期清理、首焦护栏与加载失败提示**（`CommentThreadDialog`）：在 `lifecycleObserver.onDestroy` 立即取消在途 `loadJob` / `qrJob`，为延迟聚焦 `rv.post` 与 `showCommenterActionDock` 补齐宿主退出态校验，并在楼中楼回复接口异常时弹出 `TvToast` 提示而非静默留白。
- **手机扫码推片 BV 号大小写容错与边界校验**（`BiliPushLinkParser`）：支持忽略大小写识别 `bv1...` 并自动规范化前缀为 `BV`，同时通过字母数字边界校验避免普通英文词误判为 BV 号。

## v5.93.0 (versionCode 142)
- **点播弹幕离屏渲染与 Bitmap 分配防护**（`DanmakuOverlayView`）：为 `updatePlayback` 补齐 `!isAttachedToWindow` 校验，避免页面退场或窗口分离瞬间在旧宽高仍大于 0 时继续生成弹幕条目与 `ARGB_8888` 纹理。
- **分段弹幕 Protobuf 解析单条边界钳位**（`ProtobufDanmakuParser`）：为 `readVarint` 与 `skipField` 增加 `limit` 边界参数并在 `parseElem` 内严格限定在当前元素 `end` 范围内，防止畸形/截断 varint 跨元素越界吞噬后续弹幕。
- **搜索直达支持 `t.bilibili.com` 动态分享链接**（`SearchInputResolver`）：与评论区链接解析对齐，支持在电视搜索或手机扫码推送中直接解析 `t.bilibili.com/<id>` 动态链接并直达动态阅读器。

## v5.92.0 (versionCode 141)
- **评论表情异步加载防内存泄漏与离屏写回防护**（`CommentEmoteRenderer`）：改用 `applicationContext` 发起 Coil 表情请求，并在回调中通过 `WeakReference<TextView>` 与 `isAttachedToWindow` 校验，避免弱网下载表情期间强引用滞留页面视图或向已离屏文本写入 Span。
- **全局浮层 Toast 窗口附着校验与过期节点自愈**（`TvToast`）：展示前校验 `decor.isAttachedToWindow`，并在缓存胶囊视图已脱离父容器时自动清理重建，避免窗口重建边界下提示条静默丢失。
- **UP 主空间返回顶部聚焦退出态护栏**（`SpaceActivity`）：为按返回键滚回顶部后的 `rvUpVideos.post` 补齐 `isFinishing || isDestroyed` 校验，防止快速连按返回退出时触发已销毁视图抢焦。

## v5.91.0 (versionCode 140)
- **播放器底部相关推荐卡片离屏动画清理与长视频时长格式修正**（`MiniRelatedAdapter`）：补齐 `onViewDetachedFromWindow` 取消在途缩放动画，并将超过 1 小时的视频时长由 `MM:SS`（如 `65:30`）修正为标准 `H:MM:SS`（如 `1:05:30`）。
- **全屏看图弹窗失败按确定键一键重试与宿主退出护栏**（`ImagePreviewDialog`）：图片加载失败时在底部提示条明确提示「按确定键重试」，按遥控器确定键直接重新拉取当前图片而非空切缩放态；并在 Coil 成功/失败回调中补齐宿主 `isFinishing || isDestroyed` 校验，避免退出后继续预取大图。
- **专栏/动态阅读器销毁协程清理与进度回调护栏**（`ArticleReaderDialog`）：在 `lifecycleObserver.onDestroy` 中立即取消 `loadJob` 与 `qrJob`，并为正文排版完成后的 `scroll.post` 补齐 `dialog.isShowing` 与退出态校验。

## v5.90.0 (versionCode 139)
- **直播弹幕 WebSocket 重连/心跳代际隔离**：为 `LiveDanmakuClient` 引入单调递增 `sessionGen`，在重连定时回调与心跳任务中校验当前连接代际与活跃实例，避免切换直播间时旧重连任务在释放锁后误建重复 WebSocket 连接。
- **「随心看」换台队列跨会话写入防护**：为 `TvChannelFeed` 引入 `seedGen` 会话代数，在 `ensureBufferAndPrefetch` 追加推荐列表与写入预取流缓存前校验代数一致，防止重新进入换台模式后旧会话在途请求污染新队列与流缓存。
- **点播分段弹幕首段应用判定竞态修复**：将 `PlayerDanmakuCoordinator` 的首段判定由锁外 `loadedSegs.size <= 1` 改为互斥锁内的 `hasAppliedFirstSegment` 状态标记，避免跨 6 分钟分段边界并发加载两段弹幕时漏调首次 `setDanmakuList` 初始化。

## v5.89.0 (versionCode 138)
- **播放器发弹幕跨集隔离与章节/字幕越界防护**：为 `PlayerMenus.sendDanmakuNow` 补齐 `partSessionGen` 校验，避免切集瞬间旧视频弹幕误投屏到新分集；为 `showChapterPicker` 引入章节快照并用 `getOrNull` 替代下标直取（同步加固 `showSubtitlePicker`），杜绝切集清空章节期间点击越界崩溃。
- **搜索结果首焦延迟回调防抢焦**：为 `SearchActivity` 结果列表首焦 `post` 补齐 `searchSeq`、退出态及分类/排序栏焦点二次校验，避免快速发起新搜索或焦点已移至分类栏时被上一帧延迟回调拉回结果首卡。
- **详情页底部标签切换首焦防错位**：为 `DetailActivity.selectBottomTab` 的「相关推荐」与「热门评论」异步首焦 `post` 补齐 `activeBottomTab` 与退出态校验，避免快速切换标签时旧回调把焦点拉回已隐藏列表。

## v5.88.0 (versionCode 137)
- **点播解析回调退出态护栏**：为 `PlayerActivity.loadPart` 的 `onSuccess` 与 `onFailure` 补齐 `isFinishing || isDestroyed` 校验，防止用户按返回键退出播放器瞬间迟到的选流结果继续调用 `startExoPlayback` 或操作已销毁视图。
- **下一集流预取任务去重与协程取消透传**：为 `PlayerActivity.scheduleNextStreamPrefetch` 补齐启动前 `prefetchNextJob?.cancel()`、`isFinishing || isDestroyed` 护栏以及 `CancellationException` 透传，避免重复预取泄漏并确保切集或退出时即时中止冗余网络请求。
- **直播拉流回调退出态护栏**：为 `LivePlayerActivity.loadLiveStream` 的 `onSuccess` 与 `onFailure` 补齐 `isFinishing || isDestroyed` 校验，防止退出直播间后迟到的拉流响应继续触发起播、关注状态查询或残留错误提示条。

## v5.87.0 (versionCode 136)
- **「随心看」换台入口防重入保护**：为 `MainActivity.launchTvChannelMode` 增加 `tvChannelLaunchJob` 活跃态拦截，避免弱网下遥控器连按确认键并发改写换台队列并重复拉起多个播放器页面。
- **首页静默刷新协程取消透传**：为 `MainActivity.silentRefreshCurrentTab` 的 `runCatching` 补齐 `CancellationException` 透传，避免快速切换频道或退出首页时吞掉协程取消信号。
- **更新弹窗失败重试界面即时复位与退出态守卫**：修复 `UpdateProgressDialog` 在下载失败后点击「重试下载」时仍短暂残留红色「下载失败」徽标、旧错误文案与旧进度条的问题，并在下载完成回调中补齐 `activity.isFinishing || activity.isDestroyed` 校验。

## v5.86.0 (versionCode 135)
- **弹窗显示失败时 `onDismiss` 资源回收兜底**：修复 `TvDarkModal.safeShow` 在宿主退出或 `dialog.show()` 异常失败时未触发 `onDismiss` 回调的问题，确保诊断日志 `LanLogServer`、扫码搜片 `LanSearchServer` 与播放器倍速胶囊定时器在任何异常路径下都能及时释放，并为 `PlayerMenus.showSpeedPicker` 补齐退出态校验。
- **设置页分类快速切换重建态竞态修复**：为 `SettingsActivity.renderCategory` 引入单调序号 `renderCategorySeq` 并改为在常驻容器 `layoutSettingsContainer.post` 中复位 `isRebuildingCategory` 与恢复焦点，避免快速切分类时旧 `target` 离屏导致 `isRebuildingCategory` 卡死或对已分离视图抢焦。
- **直播右侧控制抽屉 Toast 浮层置顶与首焦护栏**：为 `LivePlayerActivity.showLiveMenu` 接入 `TvToast.setOverlayWindow` / `clearOverlayWindow`，确保在直播控制抽屉内左右调参（切线/弹幕/防刷屏/关注）时提示条清晰浮于弹窗顶层不被遮挡，并为首焦 `post` 补齐 `dialog.isShowing` 与退出态校验。

## v5.85.0 (versionCode 134)
- **快进缩略图跨雪碧图裁切竞态修复**：将 `VideoshotPreviewer.getFrameAt` 的雪碧图宽高读取与裁剪逻辑统一收口至 `synchronized(this)` 内，消除跨图快进时旧图被并发 `recycle()` 引起的 TOCTOU 竞态，并在 `PlayerOverlays.showSeekPreview` 补充 `!bmp.isRecycled` 护栏。
- **局域网搜片/日志服务启停同步与停止后回调防护**：为 `LanSearchServer` 与 `LanLogServer` 的 `start()`/`stop()` 补充 `@Synchronized` 并将 `sessionToken` 声明为 `@Volatile`，同时在 `LanSearchServer` 主线程回调中增加 `running` 校验，防止服务已停止或页面退出后仍触发过期搜索回调。
- **播放器评论侧栏与底部抽屉异步首焦防抢焦**：为 `PlayerOverlays` 中评论侧栏加载完成及底部相关推荐抽屉展开后的 `post { requestFocus() }` 补齐 `isFinishing || isDestroyed` 与面板可见性校验，避免用户快速关闭浮层时焦点被延迟回调拉回隐藏容器。

## v5.84.0 (versionCode 133)
- **楼中楼评论弹窗显示异常清理与扫码协程收敛**：为 `CommentThreadDialog` 补齐 `dialog.show()` 失败时的 `lifecycleObserver` 卸载与早退防护，并为「手机扫码回复」补充 `qrJob` 取消去重与 `dialog.isShowing` 校验，避免弹窗已关闭后弹出孤立二维码框。
- **UP 主空间异步回调退出态护栏**：为 `SpaceActivity.loadPage` 的 `onSuccess`、`onFailure` 及首焦 `post` 回调补齐 `isFinishing || isDestroyed` 校验，防止快速返回退出后迟到响应操作已销毁视图。
- **WBI 签名正则复用与过期刷新兜底**：在 `WbiSigner` 中预编译过滤正则 `WBI_FILTER_REGEX` 减少每次签名的对象分配；6 小时缓存到期后若 `/nav` 瞬时波动失败，自动回退复用已有的 32 位 `cachedMixinKey`，提升弱网下推荐/搜索/评论签名稳定性。

## v5.83.0 (versionCode 132)
- **直播弹幕离屏位图分配防护**：为 `DanmakuOverlayView.pushLiveDanmaku` 补齐 `isAttachedToWindow` 校验，避免视图分离或后台切换期间仍创建 `ARGB_8888` 弹幕位图并滞留 `active` 队列。
- **动态/历史/收藏接口协程取消传播**：为 `BiliFeedApi` 中关注动态 UP 列表、历史删除、稍后再看增删查、收藏夹列表与收藏增删等 8 处 `runCatching` 补齐 `CancellationException` 透传，避免快速切换频道或退出页面时吞掉协程取消。
- **评论/关注/动态与专栏详情协程取消修复**：为 `BiliSocialApi` 中子评论、评论点赞、关注状态与操作、动态详情及专栏详情等 8 处 `runCatching` 补齐 `CancellationException` 透传，修复 `fetchArticleDetail` 内 `ensureActive()` 取消信号被外层 `runCatching` 吞掉的问题。

## v5.82.0 (versionCode 131)
- **评论头像复用缩放复位与离屏动画清理**：修复 `CommentAdapter` 在局部刷新复用时头像聚焦放大态未复位的问题，并补充 `onViewDetachedFromWindow()` 离屏立即取消缩放动画。
- **分区/分集 Chip 离屏防抖任务清理**：为 `ChipAdapter` 补充 `onViewDetachedFromWindow()` 自动取消待执行的 110ms 焦点切换任务，避免页面退出瞬间触发过期回调。
- **首页氛围背景释放态护栏**：为 `AmbientBackdropHelper` 增加 `released` 标记及位图回收检查，防止窗口销毁时的焦点回收级联重新启动背景取色协程或渐变动画。

## v5.81.0 (versionCode 130)
- **视频卡片离屏预览定时器清理与位图回收防护**：为 `VideoCardAdapter` 补充 `onViewDetachedFromWindow()` 自动停止悬停预览定时器与标题动画；启动预览前先清理旧任务防抖，并在轮播帧绘制前校验 `!frame.isRecycled`，避免内存回收后绘制崩溃。
- **搜索页异步退出态护栏与番剧点击加载反馈**：为 `SearchActivity` 联想词与搜索结果/分页回调补齐 `isFinishing || isDestroyed` 护栏；点击番剧搜索结果时立即提示「正在加载剧集…」，消除弱网下的静默等待感。

## v5.80.0 (versionCode 129)
- **首页卡片悬停预览取消与退出态护栏**：为 `MainActivity.loadHoverPreviewFrames` 补充 `ensureActive()`、`CancellationException` 透传及 `isFinishing || isDestroyed` 校验，避免方向键快速切卡时继续解码雪碧图或在页面销毁后回调 UI / 写入预览缓存。
- **更新检查与空降助手协程取消收敛**：为 `UpdateManager.checkLatestReleaseResult` 在兜底重定向前补齐 `ensureActive()` 与取消透传，并为 `SettingsActivity` 手动检查更新与 `SponsorBlockApi.fetchSkipSegments` 补充 `CancellationException` 透传，退出页面或切集时立即中断冗余请求。

## v5.79.0 (versionCode 128)
- **播放器快捷互动弹窗防重入与跨集隔离**：为 `PlayerMenus.showInteractModal` 增加 `interactModalJob` 取消去重（切集时自动取消），避免弱网连按叠出多层互动面板；收藏夹拉取校验 `partSessionGen` 防止切集后弹出旧视频收藏夹，并为点赞/投币/三连/收藏/稍后再看/关注补齐异常兜底、协程取消透传与生命周期护栏。
- **播放器底部抽屉并发去重与取消传播**：为 `PlayerActivity` 的「UP主作品」抽屉 Tab 补充 `upVideosLoadJob` 防抖取消，避免焦点快速滑过重复请求；同时为相关推荐加载与分页补齐 `CancellationException` 透传与退出态校验。

## v5.78.0 (versionCode 127)
- **详情页互动状态与收藏弹窗防重入修复**：修复 `DetailActivity` 从播放器返回刷新互动态时覆盖“稍后再看”选中状态的问题；为收藏夹弹窗请求补充防重入互斥锁，避免遥控器连按确定键叠出多层弹窗，并补齐详情异步回调与评论弹窗的生命周期护栏。
- **点播辅助接口协程取消传播**：为 `BiliVideoApi` 中标签、相关推荐、点赞/投币/三连、播放心跳、XML 弹幕、缩略图、字幕/章节元数据、在线人数与云端弹幕屏蔽词等 12 处 `runCatching` 补齐 `CancellationException` 透传，避免快速切集或退出页面时吞掉协程取消。

## BTV v5.77.0 更新日志

### 全局 Toast 内存泄漏根治与直播接口协程取消修复
- **根治 `TvToast` 引起的全局 Activity 内存泄漏（`TvToast`）**：修复 `WeakHashMap<Window, ToastHolder>` 中 Value 持有的 `TextView` 通过 `DecorView/Activity` 反向强引用 Key 导致 Activity 视图树永远无法被 GC 回收的问题；新增 `OnAttachStateChangeListener` 在窗口分离时自动清理 `holders` 条目、取消延迟隐藏回调与动画。
- **修复直播分区、弹幕握手与开播状态接口吞掉协程取消的问题（`BiliLiveApi`）**：在 `fetchLiveAreaTabs`、`aggregatePopularAreas`、`fetchLiveDanmuInfo`、`fetchLiveStreamInfo` 房间元信息拉取与 `fetchUpLiveStatus` 中统一透传 `CancellationException`，避免快速切台、切换直播分区或退出页面时已取消请求滞留后台。
