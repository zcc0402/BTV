package com.bililitetv

import com.bililitetv.model.CommentLinkType
import com.bililitetv.model.DanmakuItem
import com.bililitetv.model.SubtitleTrack
import com.bililitetv.model.VideoItem
import com.bililitetv.network.ProtobufDanmakuParser
import com.bililitetv.util.BiliHtmlParser
import com.bililitetv.util.CommentLinkParser
import com.bililitetv.util.DanmakuFilter
import com.bililitetv.util.FeedSnapshotStack
import com.bililitetv.util.ImageUrlOptimizer
import com.bililitetv.util.TvChannelFeed
import com.bililitetv.util.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.async

class BtvCoreUnitTest {

    @Test
    fun balancedJsonExtractor_handlesSemicolonBraceInsideString() {
        val html = "<script>window.__INITIAL_STATE__={\"detail\":{\"text\":\"code(){return 1}; ok\"},\"n\":2};</script>"
        val extracted = BiliHtmlParser.extractBalancedJsonObject(html, "window.__INITIAL_STATE__")
        assertNotNull(extracted)
        assertTrue(extracted!!.endsWith("\"n\":2}"))
        assertTrue(extracted.contains("code(){return 1}; ok"))
    }

    @Test
    fun balancedJsonExtractor_returnsNullOnMalformedUnclosed() {
        val html = "<script>window.__INITIAL_STATE__={\"a\":123"
        assertNull(BiliHtmlParser.extractBalancedJsonObject(html, "window.__INITIAL_STATE__"))
    }

    @Test
    fun unescapeHtml_decodesEntitiesAndNumericCodes() {
        val raw = "A&nbsp;&amp;&nbsp;B &#65; &#x42; &quot;hi&quot;"
        assertEquals("A & B A B \"hi\"", BiliHtmlParser.unescapeHtml(raw))
    }

    @Test
    fun commentLinkParser_detectsVideoTimestampArticleDynamicAndWeb() {
        val text = "空降 02:35 看 BV1xx411c7mD 还有专栏 cv123456 和动态 https://www.bilibili.com/opus/9876543210"
        val links = CommentLinkParser.parse(text, null)
        val types = links.map { it.type }.toSet()
        assertTrue(CommentLinkType.TIMESTAMP in types)
        assertTrue(CommentLinkType.VIDEO in types)
        assertTrue(CommentLinkType.ARTICLE in types)
        assertTrue(CommentLinkType.DYNAMIC in types)
        assertEquals("155", links.first { it.type == CommentLinkType.TIMESTAMP }.target)
    }

    @Test
    fun tvChannelFeed_filtersOutNonVideoItems() {
        val feed = TvChannelFeed()
        val items = listOf(
            VideoItem("BV1ValidVideo1", 1, 1, "ok", "", "up", 60, 100),
            VideoItem("opus_999", 0, 0, "dyn", "", "up", 0, 0),
            VideoItem("cv12345", 0, 0, "art", "", "up", 0, 0),
            VideoItem("up_777", 0, 0, "space", "", "up", 0, 0)
        )
        feed.seed(items, 0)
        assertEquals("BV1ValidVideo1", feed.current()?.bvid)
        assertEquals(0, feed.remainingCount())
    }

    @Test
    fun feedSnapshotStack_respectsMaxDepth() {
        val stack = FeedSnapshotStack<String>(maxDepth = 2)
        stack.push(listOf("a"))
        stack.push(listOf("b"))
        stack.push(listOf("c"))
        assertEquals(2, stack.size)
        assertEquals(listOf("c"), stack.pop())
        assertEquals(listOf("b"), stack.pop())
        assertNull(stack.pop())
    }

    @Test
    fun danmakuFilter_blocksKeywordsAndColorWhenEnabled() {
        val normal = DanmakuItem(1.0, 1, 0xFFFFFFFF.toInt(), "太强了")
        val colored = DanmakuItem(2.0, 1, 0xFFFF0000.toInt(), "红字弹幕")
        val spam = DanmakuItem(3.0, 1, 0xFFFFFFFF.toInt(), "剧透警告")
        assertTrue(DanmakuFilter.shouldAllowLive(normal, listOf("剧透"), emptyList(), blockColorful = true))
        assertFalse(DanmakuFilter.shouldAllowLive(colored, listOf("剧透"), emptyList(), blockColorful = true))
        assertFalse(DanmakuFilter.shouldAllowLive(spam, listOf("剧透"), emptyList(), blockColorful = false))
    }

    @Test
    fun protobufDanmakuParser_parsesValidElemAndRejectsOverflowVarint() {
        // Valid DmSegMobileReply: field 1 (elem) -> field 2 (progress=2500ms), field 3 (mode=1), field 7 (content="hi")
        val elem = ByteArrayOutputStream().apply {
            write(0x10); write(0xC4); write(0x13) // field 2 = 2500
            write(0x18); write(0x01)             // field 3 = 1
            write(0x3A); write(0x02); write('h'.code); write('i'.code) // field 7 = "hi"
        }.toByteArray()
        val packet = ByteArrayOutputStream().apply {
            write(0x0A); write(elem.size); write(elem)
        }.toByteArray()
        val parsed = ProtobufDanmakuParser.parseSegment(packet)
        assertEquals(1, parsed.size)
        assertEquals(2.5, parsed[0].timeSec, 0.001)
        assertEquals("hi", parsed[0].text)

        // Malformed 64-bit varint = 0x80000000L (overflows signed 32-bit Int if unchecked)
        val malformed = byteArrayOf(
            0x0A, // field 1, wireType 2
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x08, // varint 0x80000000L
            0x01, 0x02
        )
        assertTrue(ProtobufDanmakuParser.parseSegment(malformed).isEmpty())
    }

    @Test
    fun updateManager_comparesSemverCorrectly() {
        assertTrue(UpdateManager.isNewerVersion("5.13.0", "5.12.0"))
        assertTrue(UpdateManager.isNewerVersion("5.12.1", "5.12.0"))
        assertFalse(UpdateManager.isNewerVersion("5.12.0", "5.12.0"))
        assertFalse(UpdateManager.isNewerVersion("5.11.9", "5.12.0"))
    }

    @Test
    fun imageUrlOptimizer_resizesBiliCdnAndPreservesGifOrExternal() {
        val cover = "https://i0.hdslb.com/bfs/archive/abc123.jpg"
        assertEquals("$cover@480w_270h_1c.webp", ImageUrlOptimizer.forCardCover(cover))
        val gif = "https://i0.hdslb.com/bfs/archive/anim.gif"
        assertEquals(gif, ImageUrlOptimizer.forCardCover(gif))
        val alreadySized = "https://i0.hdslb.com/bfs/archive/abc.jpg@200w.webp"
        assertEquals(alreadySized, ImageUrlOptimizer.forCardCover(alreadySized))
        val external = "https://example.com/pic.png"
        assertEquals(external, ImageUrlOptimizer.forCardCover(external))
    }

    @Test
    fun tvChannelFeed_seedMapsStartIndexBeforeFilteringMixedItems() {
        val feed = TvChannelFeed()
        val items = listOf(
            VideoItem("opus_1", 0, 0, "dyn", "", "up", 0, 0),
            VideoItem("BV1FirstVid1", 1, 1, "first", "", "up", 60, 100),
            VideoItem("BV1SecondVd2", 2, 2, "second", "", "up", 60, 100)
        )
        feed.seed(items, startIndex = 2)
        assertEquals("BV1SecondVd2", feed.current()?.bvid)
    }

    @Test
    fun danmakuFilter_preservesOriginalTextContainingMultiplicationSign() {
        val list = listOf(
            DanmakuItem(1.0, 1, 0xFFFFFFFF.toInt(), "2 × 3 = 6"),
            DanmakuItem(2.0, 1, 0xFFFFFFFF.toInt(), "2 × 3 = 6")
        )
        val merged = DanmakuFilter.filterAndMerge(list, emptyList(), emptyList(), blockColorful = false, mergeRepeats = true)
        assertEquals(1, merged.size)
        assertEquals("2 × 3 = 6 ×2", merged[0].text)
    }

    @Test
    fun commentLinkParser_normalizesLowercaseBvAndPreservesTimestampParam() {
        val text = "看 bv1xx411c7mD 和 https://www.bilibili.com/video/bv1xx411c7mD?t=95"
        val links = CommentLinkParser.parse(text, null)
        val videoLinks = links.filter { it.type == CommentLinkType.VIDEO }
        assertEquals(1, videoLinks.size)
        assertEquals("BV1xx411c7mD", videoLinks[0].target)
        assertTrue(videoLinks[0].url.contains("?t=95"))
    }

    @Test
    fun searchInputResolver_parsesBareAndShareUrlsWithTimestamp() {
        val bare = com.bililitetv.util.SearchInputResolver.resolve("bv1xx411c7mD")
        assertEquals(com.bililitetv.util.SearchDirectTarget.Video("BV1xx411c7mD", 0), bare)

        val share = com.bililitetv.util.SearchInputResolver.resolve(
            "【4K实拍】 https://www.bilibili.com/video/bv1Ab411c7Xy/?spm_id_from=333&t=135"
        )
        assertEquals(com.bililitetv.util.SearchDirectTarget.Video("BV1Ab411c7Xy", 135), share)
    }

    @Test
    fun searchInputResolver_parsesLiveArticleOpusSpaceAndNormalKeywords() {
        assertEquals(
            com.bililitetv.util.SearchDirectTarget.LiveRoom(21452505L),
            com.bililitetv.util.SearchInputResolver.resolve("https://live.bilibili.com/21452505?broadcast_type=0")
        )
        assertEquals(
            com.bililitetv.util.SearchDirectTarget.Article("cv123456"),
            com.bililitetv.util.SearchInputResolver.resolve("https://www.bilibili.com/read/CV123456")
        )
        assertEquals(
            com.bililitetv.util.SearchDirectTarget.Dynamic("987654321"),
            com.bililitetv.util.SearchInputResolver.resolve("https://www.bilibili.com/opus/987654321")
        )
        assertEquals(
            com.bililitetv.util.SearchDirectTarget.UpSpace(546195L),
            com.bililitetv.util.SearchInputResolver.resolve("https://space.bilibili.com/546195/video")
        )
        assertEquals(null, com.bililitetv.util.SearchInputResolver.resolve("黑神话悟空 4K"))
    }

    @Test
    fun playerEndPolicy_enforcesPriorityOrder() {
        assertEquals(
            com.bililitetv.ui.player.PlayerEndAction.SLEEP_EXIT,
            com.bililitetv.ui.player.PlayerEndPolicy.resolve(
                sleepMode = -1, upNextDismissed = false, isTvChannelMode = false, playEndMode = 0, hasNextPart = true
            )
        )
        assertEquals(
            com.bililitetv.ui.player.PlayerEndAction.PAUSE_AT_END,
            com.bililitetv.ui.player.PlayerEndPolicy.resolve(
                sleepMode = 0, upNextDismissed = false, isTvChannelMode = false, playEndMode = 2, hasNextPart = true
            )
        )
        assertEquals(
            com.bililitetv.ui.player.PlayerEndAction.NEXT_PART,
            com.bililitetv.ui.player.PlayerEndPolicy.resolve(
                sleepMode = 0, upNextDismissed = false, isTvChannelMode = false, playEndMode = 0, hasNextPart = true
            )
        )
        assertEquals(
            com.bililitetv.ui.player.PlayerEndAction.ZAP_CHANNEL,
            com.bililitetv.ui.player.PlayerEndPolicy.resolve(
                sleepMode = 0, upNextDismissed = false, isTvChannelMode = true, playEndMode = 2, hasNextPart = false
            )
        )
    }

    @Test
    fun playerKeyRouter_audioOnlyPreservesPlaybackAndSystemKeys() {
        assertEquals(
            com.bililitetv.ui.player.AudioOnlyKeyAction.TOGGLE_PLAY_PAUSE,
            com.bililitetv.ui.player.PlayerKeyRouter.routeAudioOnlyKey(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
        )
        assertEquals(
            com.bililitetv.ui.player.AudioOnlyKeyAction.SEEK_BACK,
            com.bililitetv.ui.player.PlayerKeyRouter.routeAudioOnlyKey(android.view.KeyEvent.KEYCODE_DPAD_LEFT)
        )
        assertEquals(
            com.bililitetv.ui.player.AudioOnlyKeyAction.EXIT_AUDIO_ONLY,
            com.bililitetv.ui.player.PlayerKeyRouter.routeAudioOnlyKey(android.view.KeyEvent.KEYCODE_BACK)
        )
        assertEquals(
            com.bililitetv.ui.player.AudioOnlyKeyAction.PASSTHROUGH_SYSTEM,
            com.bililitetv.ui.player.PlayerKeyRouter.routeAudioOnlyKey(android.view.KeyEvent.KEYCODE_TV_INPUT)
        )
        assertTrue(com.bililitetv.ui.player.PlayerKeyRouter.shouldSeekToStartOnPlay(isPlaying = false, isEnded = true))
        assertFalse(com.bililitetv.ui.player.PlayerKeyRouter.shouldSeekToStartOnPlay(isPlaying = false, isEnded = false))
    }

    @Test
    fun updateManager_buildsDirectAndMirrorCandidatesForGithubHttps() {
        val githubUrl = "https://github.com/zcc0402/BTV/releases/download/v5.21.0/app-release.apk"
        val candidates = com.bililitetv.util.UpdateManager.buildDownloadCandidates(githubUrl)
        assertEquals(6, candidates.size)
        assertTrue(candidates.all { it.second.startsWith("https://") })
        assertTrue(candidates.any { it.second == githubUrl })
        assertTrue(candidates[0].second.contains("gh-proxy.org"))

        // Non-HTTPS URLs must be rejected
        assertTrue(com.bililitetv.util.UpdateManager.buildDownloadCandidates("http://example.com/a.apk").isEmpty())
    }

    @Test
    fun tabBoundaryHelper_detectsGridAndLinearHorizontalBoundaries() {
        // 4-col grid with 10 items (rows: 0..3, 4..7, 8..9)
        assertEquals(-1, com.bililitetv.util.TabBoundaryHelper.gridBoundaryDelta(true, false, 0, 10, 4))
        assertEquals(-1, com.bililitetv.util.TabBoundaryHelper.gridBoundaryDelta(true, false, 4, 10, 4))
        assertEquals(0, com.bililitetv.util.TabBoundaryHelper.gridBoundaryDelta(true, false, 5, 10, 4))
        assertEquals(1, com.bililitetv.util.TabBoundaryHelper.gridBoundaryDelta(false, true, 3, 10, 4))
        assertEquals(1, com.bililitetv.util.TabBoundaryHelper.gridBoundaryDelta(false, true, 9, 10, 4))
        assertEquals(0, com.bililitetv.util.TabBoundaryHelper.gridBoundaryDelta(false, true, 8, 10, 4))

        // Linear chip bar with 5 items
        assertEquals(-1, com.bililitetv.util.TabBoundaryHelper.linearBoundaryDelta(true, false, 0, 5))
        assertEquals(0, com.bililitetv.util.TabBoundaryHelper.linearBoundaryDelta(true, false, 2, 5))
        assertEquals(1, com.bililitetv.util.TabBoundaryHelper.linearBoundaryDelta(false, true, 4, 5))
        assertEquals(0, com.bililitetv.util.TabBoundaryHelper.linearBoundaryDelta(false, true, 3, 5))
    }

    @Test
    fun danmakuHeatmap_normalizesDensityAndHandlesSparseInput() {
        val sparse = listOf(DanmakuItem(1.0, 1, 0xFFFFFF, "a"))
        assertTrue(com.bililitetv.util.DanmakuHeatmap.computeNormalizedCurve(sparse, 120.0).isEmpty())

        val burst = (0 until 40).map { i ->
            val t = if (i < 30) 60.0 + (i % 5) * 0.5 else (i * 3.0)
            DanmakuItem(t, 1, 0xFFFFFF, "dm$i")
        }
        val curve = com.bililitetv.util.DanmakuHeatmap.computeNormalizedCurve(burst, 120.0, bucketCount = 24)
        assertEquals(24, curve.size)
        assertTrue(curve.all { it in 0f..1f })
        assertTrue(curve[12] > curve[2])
    }

    @Test
    fun watchProgressStore_tracksInProgressAndCompletedState() {
        com.bililitetv.util.WatchProgressStore.clear()
        com.bililitetv.util.WatchProgressStore.record("BV1testProgress", 45_000L, 300_000L)
        val p1 = com.bililitetv.util.WatchProgressStore.get("BV1testProgress")
        assertNotNull(p1)
        assertFalse(p1!!.isFinished)
        assertEquals(45, p1.progressSec)

        com.bililitetv.util.WatchProgressStore.record("BV1testProgress", 295_000L, 300_000L)
        val p2 = com.bililitetv.util.WatchProgressStore.get("BV1testProgress")
        assertNotNull(p2)
        assertTrue(p2!!.isFinished)
        assertEquals(-1, p2.progressSec)
        com.bililitetv.util.WatchProgressStore.clear()
    }

    @Test
    fun biliPushLinkParser_parsesShareLinksBvLiveCvAndKeywords() {
        val v = com.bililitetv.util.BiliPushLinkParser.parse("【超清晰4K】 https://www.bilibili.com/video/BV1xx411c7mD/?spm_id_from=333")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.Video("BV1xx411c7mD"), v)

        val live1 = com.bililitetv.util.BiliPushLinkParser.parse("https://live.bilibili.com/21452505?broadcast_type=0")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.LiveRoom(21452505L), live1)

        val live2 = com.bililitetv.util.BiliPushLinkParser.parse("直播: 123456")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.LiveRoom(123456L), live2)

        val art = com.bililitetv.util.BiliPushLinkParser.parse("看看这篇专栏 cv987654")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.Article("cv987654"), art)

        val q = com.bililitetv.util.BiliPushLinkParser.parse("影视飓风 4K 测试")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.SearchQuery("影视飓风 4K 测试"), q)
    }

    @Test
    fun ipLocationNormalizerStripsVerbosePrefixes() {
        assertEquals("上海", com.bililitetv.network.BiliApiCore.normalizeIpLocation("IP属地：上海"))
        assertEquals("广东", com.bililitetv.network.BiliApiCore.normalizeIpLocation("IP属地: 广东"))
        assertEquals("北京", com.bililitetv.network.BiliApiCore.normalizeIpLocation("属地：北京"))
        assertEquals("日本", com.bililitetv.network.BiliApiCore.normalizeIpLocation("IP 属地：日本"))
        assertEquals("浙江", com.bililitetv.network.BiliApiCore.normalizeIpLocation("浙江"))
        assertEquals("", com.bililitetv.network.BiliApiCore.normalizeIpLocation("   "))
    }

    @Test
    fun liveDefaultAreaTabsIncludeHotFollowedAllAndCategories() {
        val tabs = com.bililitetv.network.BiliLiveApi.DEFAULT_AREA_TABS
        assertTrue(tabs.size >= 10)
        assertEquals("热门直播", tabs[0].name)
        assertTrue(tabs.any { it.name == "关注直播" && it.followedOnly })
        assertTrue(tabs.any { it.name == "全部直播" && it.parentAreaId == 0 && it.sortType == "livetime" })
        assertTrue(tabs.any { it.name == "网游" && it.parentAreaId == 2 })
        assertTrue(tabs.any { it.name == "娱乐" && it.parentAreaId == 1 })
    }

    @Test
    fun interactStateAndFavFolderSupportToggleFlags() {
        val st = com.bililitetv.model.VideoInteractState(liked = true, coins = 1, favoured = true, inToView = true)
        assertTrue(st.inToView)
        val folder = com.bililitetv.model.FavFolder(id = 100L, title = "默认收藏夹", mediaCount = 5, containsVideo = true)
        assertTrue(folder.containsVideo)
    }

    @Test
    fun updateManagerPrioritizesVerifiedRouteWithoutDuplicates() {
        val direct = "https://github.com/zcc0402/BTV/releases/download/v5.32.0/app-release.apk"
        val mirror1 = "https://gh-proxy.com/$direct"
        val info = com.bililitetv.util.ReleaseInfo(
            versionName = "5.32.0",
            notes = "test",
            apkUrl = direct,
            assetName = "app-release.apk",
            verifiedRouteLabel = "加速镜像 1",
            verifiedDownloadUrl = mirror1
        )
        val ordered = com.bililitetv.util.UpdateManager.orderCandidatesWithVerified(info)
        assertEquals(6, ordered.size)
        assertEquals(mirror1, ordered[0].second)
        assertEquals("加速镜像 1", ordered[0].first)
        assertEquals(6, ordered.map { it.second }.distinct().size)
        assertTrue(ordered.any { it.second == direct })
    }

    @Test
    fun updateManager_parsesVersionNameFromGradleFallback() {
        val sample = """
            defaultConfig {
                versionCode = 99
                versionName = "5.50.0"
            }
        """.trimIndent()
        assertEquals("5.50.0", com.bililitetv.util.UpdateManager.parseVersionNameFromGradle(sample))
        assertEquals("", com.bililitetv.util.UpdateManager.parseVersionNameFromGradle("no version here"))
    }

    @Test
    fun watchProgressStore_evictsOldestAndRespectsAccessOrder() {
        val store = com.bililitetv.util.WatchProgressStore
        store.clear()
        for (i in 1..600) {
            store.record("BV$i", positionMs = 30_000L, durationMs = 120_000L)
        }
        assertEquals(600, store.size())
        // Access BV1 so it becomes most-recently-used; BV2 should be evicted next instead of BV1
        assertEquals(30, store.get("BV1")?.progressSec)
        store.record("BV601", positionMs = 30_000L, durationMs = 120_000L)
        assertEquals(600, store.size())
        assertTrue(store.get("BV1") != null)
        assertTrue(store.get("BV2") == null)
        assertTrue(store.get("BV601") != null)
        store.clear()
    }

    @Test
    fun recommendFeedEngine_formatsLastShowlistWithDedupAndLimit() {
        val fmt = com.bililitetv.util.RecommendFeedEngine.formatLastShowlist(
            listOf(0L, -5L, 101L, 102L, 101L, 103L),
            limit = 2
        )
        assertEquals("av_101,av_103", fmt)
        assertEquals("", com.bililitetv.util.RecommendFeedEngine.formatLastShowlist(emptyList()))
    }

    @Test
    fun liveAntiSpamFilter_blocksFloodRepeatsAndRateLimitsInStrictMode() {
        val f = com.bililitetv.util.LiveAntiSpamFilter()
        // Standard mode (1): deduplicates normalized flood within 6s & blocks >=8 repeated chars
        assertTrue(f.shouldAllow("666666", mode = 1, nowMs = 1_000L))
        assertFalse(f.shouldAllow("666!!!", mode = 1, nowMs = 3_000L))
        assertTrue(f.shouldAllow("666", mode = 1, nowMs = 7_500L))
        assertFalse(f.shouldAllow("11111111", mode = 1, nowMs = 8_000L))

        // Strict mode (2): blocks lottery/check-in spam & caps rate to 3/sec
        f.reset()
        assertFalse(f.shouldAllow("天选时刻冲冲冲", mode = 2, nowMs = 10_000L))
        assertFalse(f.shouldAllow("打卡", mode = 2, nowMs = 10_100L))
        assertTrue(f.shouldAllow("主播这波操作厉害", mode = 2, nowMs = 10_200L))
        assertTrue(f.shouldAllow("刚才那个转场好丝滑", mode = 2, nowMs = 10_300L))
        assertTrue(f.shouldAllow("bgm叫什么名字", mode = 2, nowMs = 10_400L))
        assertFalse(f.shouldAllow("第四条同一秒内应被限流", mode = 2, nowMs = 10_500L))
        assertTrue(f.shouldAllow("下一秒恢复放行", mode = 2, nowMs = 11_300L))
    }

    @Test
    fun subtitleManager_handlesOverlappingAndNestedBilingualCues() {
        val cues = listOf(
            com.bililitetv.model.SubtitleCue(10.0, 15.0, "第一句长字幕"),
            com.bililitetv.model.SubtitleCue(11.0, 12.0, "[音效] 掌声"),
            com.bililitetv.model.SubtitleCue(16.0, 18.0, "第二句独立字幕")
        )
        val maxDur = cues.maxOf { it.toSec - it.fromSec }
        assertEquals(null, com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 9.5, maxDur))
        assertEquals("第一句长字幕", com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 10.5, maxDur))
        assertEquals("第一句长字幕\n[音效] 掌声", com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 11.5, maxDur))
        assertEquals("第一句长字幕", com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 13.0, maxDur))
        assertEquals(null, com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 15.5, maxDur))
        assertEquals("第二句独立字幕", com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 17.0, maxDur))
    }

    @Test
    fun biliLiveApi_pickLowerLiveQnStepsDownSafely() {
        val qns = listOf(25000, 20000, 10000, 400, 250)
        assertEquals(20000, com.bililitetv.network.BiliLiveApi.pickLowerLiveQn(25000, qns))
        assertEquals(10000, com.bililitetv.network.BiliLiveApi.pickLowerLiveQn(20000, qns))
        assertEquals(400, com.bililitetv.network.BiliLiveApi.pickLowerLiveQn(10000, qns))
        assertEquals(null, com.bililitetv.network.BiliLiveApi.pickLowerLiveQn(250, qns))
        assertEquals(10000, com.bililitetv.network.BiliLiveApi.pickLowerLiveQn(20000, listOf(20000)))
    }

    @Test
    fun updateManager_verifyApkIntegrityRejectsTruncatedAndMissingManifest() {
        val tmpDir = java.io.File.createTempFile("btv_apk_test", "").apply {
            delete()
            mkdirs()
        }
        try {
            val validApk = java.io.File(tmpDir, "valid.apk")
            java.util.zip.ZipOutputStream(validApk.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
                zos.write(ByteArray(128) { 1 })
                zos.closeEntry()
            }
            UpdateManager.verifyApkIntegrity(validApk, expectedSizeBytes = validApk.length(), minBytes = 32L)

            // Wrong expected size must fail
            val wrongSizeFailed = runCatching {
                UpdateManager.verifyApkIntegrity(validApk, expectedSizeBytes = validApk.length() + 10L, minBytes = 32L)
            }.isFailure
            assertTrue(wrongSizeFailed)

            // Truncated ZIP (valid PK header, missing End-of-Central-Directory) must fail
            val truncated = java.io.File(tmpDir, "truncated.apk")
            val raw = validApk.readBytes()
            truncated.writeBytes(raw.copyOf(raw.size - 20))
            val truncatedFailed = runCatching {
                UpdateManager.verifyApkIntegrity(truncated, expectedSizeBytes = 0L, minBytes = 32L)
            }.isFailure
            assertTrue(truncatedFailed)

            // Valid ZIP missing AndroidManifest.xml must fail
            val noManifest = java.io.File(tmpDir, "nomanifest.apk")
            java.util.zip.ZipOutputStream(noManifest.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("README.txt"))
                zos.write(ByteArray(128) { 2 })
                zos.closeEntry()
            }
            val noManifestFailed = runCatching {
                UpdateManager.verifyApkIntegrity(noManifest, expectedSizeBytes = 0L, minBytes = 32L)
            }.isFailure
            assertTrue(noManifestFailed)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun livePlayer_stepLiveQnAndReloadOnOkKeyHandleEdgeCases() {
        val qns = listOf(20000, 10000, 400, 250)
        assertEquals(10000, com.bililitetv.ui.LivePlayerActivity.stepLiveQn(qns, 20000, +1))
        assertEquals(250, com.bililitetv.ui.LivePlayerActivity.stepLiveQn(qns, 20000, -1))
        assertEquals(20000, com.bililitetv.ui.LivePlayerActivity.stepLiveQn(qns, 250, +1))
        assertEquals(10000, com.bililitetv.ui.LivePlayerActivity.stepLiveQn(qns, 99999, +1))
        assertEquals(10000, com.bililitetv.ui.LivePlayerActivity.stepLiveQn(listOf(10000), 10000, +1))

        assertTrue(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = true, hasStreamUrls = true))
        assertTrue(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = false, hasStreamUrls = false))
        assertFalse(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = false, hasStreamUrls = true))
    }

    @Test
    fun voiceMicProbeMath_computesLevelsVerdictAndValidWavHeader() {
        val silent = ShortArray(160) { 0 }
        val silentLvl = com.bililitetv.util.VoiceMicProbeMath.analyzePcm16(silent)
        assertEquals(0, silentLvl.peak)
        assertEquals(0, silentLvl.meterPercent)
        assertEquals(
            com.bililitetv.util.VoiceMicProbeMath.AudioVerdict.SILENT,
            com.bililitetv.util.VoiceMicProbeMath.judgeVoiceActivity(silentLvl.peak, silentLvl.rms)
        )

        val speech = ShortArray(160) { i -> if (i % 2 == 0) 4000 else -4000 }
        val speechLvl = com.bililitetv.util.VoiceMicProbeMath.analyzePcm16(speech)
        assertEquals(4000, speechLvl.peak)
        assertTrue(speechLvl.rms >= 3999.0)
        assertEquals(
            com.bililitetv.util.VoiceMicProbeMath.AudioVerdict.VOICE_DETECTED,
            com.bililitetv.util.VoiceMicProbeMath.judgeVoiceActivity(speechLvl.peak, speechLvl.rms)
        )

        val weak = com.bililitetv.util.VoiceMicProbeMath.judgeVoiceActivity(maxPeak = 450, maxRms = 90.0)
        assertEquals(com.bililitetv.util.VoiceMicProbeMath.AudioVerdict.WEAK_OR_NOISE, weak)

        val hdr = com.bililitetv.util.VoiceMicProbeMath.buildWavHeader(pcmDataBytes = 32000)
        assertEquals(44, hdr.size)
        assertEquals("RIFF", String(hdr, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(hdr, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(hdr, 36, 4, Charsets.US_ASCII))
        val bb = java.nio.ByteBuffer.wrap(hdr).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 32000, bb.getInt(4))
        assertEquals(16000, bb.getInt(24))
        assertEquals(32000, bb.getInt(40))

        assertTrue(com.bililitetv.util.VoiceMicProbeMath.isVoiceRelatedKeyCode(com.bililitetv.util.VoiceMicProbeMath.KEYCODE_VOICE_ASSIST))
        assertTrue(com.bililitetv.util.VoiceMicProbeMath.isVoiceRelatedKeyCode(com.bililitetv.util.VoiceMicProbeMath.KEYCODE_ASSIST))
        assertFalse(com.bililitetv.util.VoiceMicProbeMath.isVoiceRelatedKeyCode(23))
    }

    @Test
    fun searchInputResolver_supportsTBilibiliDynamicLinks() {
        val tLink = com.bililitetv.util.SearchInputResolver.resolve("https://t.bilibili.com/987654321098765432?tab=2")
        assertEquals(com.bililitetv.util.SearchDirectTarget.Dynamic("987654321098765432"), tLink)

        val opusLink = com.bililitetv.util.SearchInputResolver.resolve("https://www.bilibili.com/opus/123456789012345678")
        assertEquals(com.bililitetv.util.SearchDirectTarget.Dynamic("123456789012345678"), opusLink)
    }

    @Test
    fun protobufDanmakuParser_clampsTruncatedElemWithoutBleedingIntoNextElem() {
        // Elem 1: valid text "A" (field 7, len 1, 'A') followed by a truncated varint field 2 (0x10, 0x80) at elem end
        val elem1 = byteArrayOf(0x3A, 0x01, 'A'.code.toByte(), 0x10, 0x80.toByte())
        // Elem 2: valid progress=2000ms (field 2 = 2000 -> 0xD0 0x0F) and text "B" (field 7 = "B")
        val elem2 = byteArrayOf(0x10, 0xD0.toByte(), 0x0F, 0x3A, 0x01, 'B'.code.toByte())
        val payload = byteArrayOf(0x0A, elem1.size.toByte()) + elem1 + byteArrayOf(0x0A, elem2.size.toByte()) + elem2

        val parsed = com.bililitetv.network.ProtobufDanmakuParser.parseSegment(payload)
        assertEquals(2, parsed.size)
        assertEquals("A", parsed[0].text)
        assertEquals(0.0, parsed[0].timeSec, 0.001)
        assertEquals("B", parsed[1].text)
        assertEquals(2.0, parsed[1].timeSec, 0.001)
    }

    @Test
    fun biliPushLinkParser_normalizesLowercaseBvidAndRespectsBoundaries() {
        val lower = com.bililitetv.util.BiliPushLinkParser.parse("看这个bv1xx411c7mD很清晰")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.Video("BV1xx411c7mD"), lower)

        val lowerUrl = com.bililitetv.util.BiliPushLinkParser.parse("https://www.bilibili.com/video/bv1AB411c7mD/")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.Video("BV1AB411c7mD"), lowerUrl)

        val notBvid = com.bililitetv.util.BiliPushLinkParser.parse("prefixBV1xx411c7mDsuffix")
        assertEquals(com.bililitetv.util.BiliPushLinkParser.PushTarget.SearchQuery("prefixBV1xx411c7mDsuffix"), notBvid)
    }

    @Test
    fun unescapeHtml_preservesDoubleEscapedEntitiesAndDecodesEmoji() {
        assertEquals("&lt;tag&gt; &amp; &#39;", BiliHtmlParser.unescapeHtml("&amp;lt;tag&amp;gt; &amp;amp; &amp;#39;"))
        assertEquals("\uD83D\uDE02 \uD83D\uDE02", BiliHtmlParser.unescapeHtml("&#128514; &#x1F602;"))
        assertEquals("&#99999999;", BiliHtmlParser.unescapeHtml("&#99999999;"))
    }

    @Test
    fun liveAntiSpamFilter_recoversGracefullyOnBackwardClockJump() {
        val filter = com.bililitetv.util.LiveAntiSpamFilter()
        assertTrue(filter.shouldAllow("主播打得太好了", mode = 2, nowMs = 100_000L))
        assertFalse(filter.shouldAllow("主播打得太好了", mode = 2, nowMs = 102_000L))
        // Simulate NTP backward clock jump
        assertTrue(filter.shouldAllow("主播打得太好了", mode = 2, nowMs = 50_000L))
        assertTrue(filter.shouldAllow("下一把必赢", mode = 2, nowMs = 50_100L))
    }

    @Test
    fun imageUrlOptimizer_skipsFragmentAndGifUrls() {
        val frag = "https://i0.hdslb.com/bfs/archive/abc.jpg#frag"
        assertEquals(frag, com.bililitetv.util.ImageUrlOptimizer.forCardCover(frag))
        val plain = "https://i0.hdslb.com/bfs/archive/abc.jpg"
        assertEquals("$plain@480w_270h_1c.webp", com.bililitetv.util.ImageUrlOptimizer.forCardCover(plain))
    }

    @Test
    fun streamPrefetchCache_consumesFreshEnforcesTtlAndEvictsLru() {
        val cache = com.bililitetv.util.StreamPrefetchCache
        cache.clear()
        fun dummy(qn: Int) = com.bililitetv.model.PlayStreamInfo(
            videoUrls = listOf("https://example.com/v$qn.m4s"),
            audioUrls = listOf("https://example.com/a$qn.m4s"),
            qualityLabel = "1080P",
            actualQn = qn,
            availableQns = listOf(qn),
            isDash = true
        )
        cache.put("BV1test000001", 101L, 80, dummy(80), nowMs = 1_000L)
        assertTrue(cache.containsFresh("BV1test000001", 101L, 80, nowMs = 10_000L))
        assertNotNull(cache.take("BV1test000001", 101L, 80, nowMs = 10_000L))
        // Consumed once
        assertNull(cache.take("BV1test000001", 101L, 80, nowMs = 10_001L))
        // Expired TTL
        cache.put("BV1test000002", 102L, 80, dummy(80), nowMs = 1_000L)
        assertFalse(cache.containsFresh("BV1test000002", 102L, 80, nowMs = 300_000L))
        assertNull(cache.take("BV1test000002", 102L, 80, nowMs = 300_000L))
        // LRU eviction capped at 16
        for (i in 1..18) {
            cache.put("BV1lru00000$i", 200L + i, 80, dummy(80), nowMs = 5_000L + i)
        }
        assertEquals(16, cache.size())
        assertNull(cache.take("BV1lru000001", 201L, 80, nowMs = 6_000L))
        assertNotNull(cache.take("BV1lru0000018", 218L, 80, nowMs = 6_000L))
        cache.clear()
    }

    @Test
    fun homeFeedDiskCache_roundTripAccountIsolationTtlAndCorruptFallback() {
        val dir = java.nio.file.Files.createTempDirectory("btv_feed_cache_test").toFile()
        try {
            val sample = listOf(
                com.bililitetv.model.VideoItem(
                    bvid = "BV1disk000001",
                    aid = 1001L,
                    cid = 2002L,
                    title = "标题含\t制表符与\n换行\\斜杠",
                    coverUrl = "https://i0.hdslb.com/bfs/archive/a.jpg",
                    author = "测试UP",
                    durationSec = 315,
                    viewCount = 98765L,
                    progressSec = 42,
                    roomId = 0L,
                    seasonId = 0L,
                    upMid = 778899L,
                    avatarUrl = "https://i0.hdslb.com/bfs/face/u.jpg",
                    recommendReason = "10万点赞",
                    pubDateSec = 1700000000L
                )
            )
            com.bililitetv.util.HomeFeedDiskCache.save(dir, "uid_42", sample, nowMs = 10_000L)

            val hit = com.bililitetv.util.HomeFeedDiskCache.load(dir, "uid_42", nowMs = 20_000L)
            assertNotNull(hit)
            assertEquals(1, hit!!.items.size)
            assertEquals(sample[0], hit.items[0])

            // Account isolation: guest or different account must not see uid_42 snapshot
            assertNull(com.bililitetv.util.HomeFeedDiskCache.load(dir, "guest", nowMs = 20_000L))
            assertNull(com.bililitetv.util.HomeFeedDiskCache.load(dir, "uid_99", nowMs = 20_000L))

            // TTL expiration (>24h)
            val expiredMs = 10_000L + com.bililitetv.util.HomeFeedDiskCache.TTL_MS + 1L
            assertNull(com.bililitetv.util.HomeFeedDiskCache.load(dir, "uid_42", nowMs = expiredMs))

            // Corrupt payload resilience
            java.io.File(dir, "home_recommend_snapshot.tsv").writeText("corrupt\tbad", Charsets.UTF_8)
            assertNull(com.bililitetv.util.HomeFeedDiskCache.load(dir, "uid_42", nowMs = 20_000L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamPrefetchCache_takeByBvidResolvesCidAndRespectsTtl() {
        val cache = com.bililitetv.util.StreamPrefetchCache
        cache.clear()
        val info = com.bililitetv.model.PlayStreamInfo(
            videoUrls = listOf("https://example.com/v80.m4s"),
            audioUrls = listOf("https://example.com/a80.m4s"),
            qualityLabel = "1080P",
            actualQn = 80,
            availableQns = listOf(80),
            isDash = true
        )
        cache.put("BV1search0001", 888999L, 80, info, nowMs = 1_000L)
        assertTrue(cache.containsFreshForBvid("BV1search0001", 80, nowMs = 5_000L))
        assertFalse(cache.containsFreshForBvid("BV1search0001", 112, nowMs = 5_000L))

        val resolved = cache.takeByBvid("BV1search0001", 80, nowMs = 5_000L)
        assertNotNull(resolved)
        assertEquals(888999L, resolved!!.cid)
        assertEquals(80, resolved.info.actualQn)
        // Consumed once
        assertNull(cache.takeByBvid("BV1search0001", 80, nowMs = 5_001L))

        // Expired entry is evicted and returns null
        cache.put("BV1search0002", 777666L, 80, info, nowMs = 1_000L)
        assertFalse(cache.containsFreshForBvid("BV1search0002", 80, nowMs = 300_000L))
        assertNull(cache.takeByBvid("BV1search0002", 80, nowMs = 300_000L))
        cache.clear()
    }

    @Test
    fun danmakuHeatmap_preservesMergedBurstWeightAndAdaptsBucketsToDuration() {
        assertEquals(40, com.bililitetv.util.DanmakuHeatmap.recommendedBucketCount(30.0))
        assertEquals(72, com.bililitetv.util.DanmakuHeatmap.recommendedBucketCount(300.0))
        assertEquals(96, com.bililitetv.util.DanmakuHeatmap.recommendedBucketCount(1200.0))
        assertEquals(120, com.bililitetv.util.DanmakuHeatmap.recommendedBucketCount(3600.0))
        assertEquals(50f, com.bililitetv.util.DanmakuHeatmap.extractMergedWeight("前方高能 ×50"), 0.001f)
        assertEquals(1f, com.bililitetv.util.DanmakuHeatmap.extractMergedWeight("普通弹幕"), 0.001f)

        // Merged burst ("×50") at t=60s must dominate 5 unmerged items at t=10s
        val items = mutableListOf(
            DanmakuItem(60.0, 1, 0xFFFFFF, "前方高能 ×50")
        )
        repeat(5) { i -> items.add(DanmakuItem(10.0 + i * 0.2, 1, 0xFFFFFF, "普通$i")) }
        val curve = com.bililitetv.util.DanmakuHeatmap.computeNormalizedCurve(items, 120.0, bucketCount = 24)
        assertEquals(24, curve.size)
        assertTrue(curve[12] > curve[2] * 3f)
        // Silent regions must remain 0f (no artificial 0.06f noise floor)
        assertEquals(0f, curve[20], 0.0001f)
    }

    @Test
    fun danmakuHeatmap_rawSegmentAggregationAndBackfillSelection() {
        // 24-minute video (4 segments): seg 1 loaded -> backfill must request 2, 3, 4
        assertEquals(
            listOf(2, 3, 4),
            com.bililitetv.util.DanmakuHeatmap.selectBackfillSegments(totalSegments = 4, loadedSegments = setOf(1))
        )
        // 3-hour video (30 segments): capped at 20 sampled segments, always covering start & end
        val sampled = com.bililitetv.util.DanmakuHeatmap.selectBackfillSegments(totalSegments = 30, loadedSegments = setOf(1))
        assertTrue(sampled.size <= 19)
        assertTrue(30 in sampled)
        assertFalse(1 in sampled)

        // Raw multi-segment timestamps produce peaks in both early and late parts of a 24-min video
        val seg1 = FloatArray(30) { 120f } // t = 2m
        val seg4 = FloatArray(45) { 1320f } // t = 22m
        val curve = com.bililitetv.util.DanmakuHeatmap.computeNormalizedCurveFromSegments(
            listOf(seg1, seg4),
            durationSec = 1440.0,
            bucketCount = 48
        )
        assertEquals(48, curve.size)
        val earlyPeak = curve[4]   // ~120s / 1440s * 48 = 4
        val midQuiet = curve[24]   // ~720s
        val latePeak = curve[44]   // ~1320s / 1440s * 48 = 44
        assertTrue(earlyPeak > 0.3f)
        assertTrue(latePeak > earlyPeak)
        assertEquals(0f, midQuiet, 0.0001f)
    }

    @Test
    fun playerKeyRouter_scrubCommitRulesAndDanmakuBitmapBucketing() {
        val router = com.bililitetv.ui.player.PlayerKeyRouter
        // Single-tap debounce is snappy (260ms) and does NOT commit prematurely on key-up so multi-tap still stacks
        assertEquals(260L, router.scrubCommitDelayMs(wasHeldRepeat = false))
        assertFalse(router.shouldCommitScrubOnKeyUp(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, isScrubbing = true, wasHeldRepeat = false))
        // Held continuous scrub commits immediately on key-up (eliminating 450ms dead lag)
        assertTrue(router.shouldCommitScrubOnKeyUp(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, isScrubbing = true, wasHeldRepeat = true))
        assertTrue(router.shouldCommitScrubOnKeyUp(android.view.KeyEvent.KEYCODE_DPAD_LEFT, isScrubbing = true, wasHeldRepeat = true))
        assertTrue(router.shouldCommitScrubOnKeyUp(android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, isScrubbing = true, wasHeldRepeat = true))
        assertFalse(router.shouldCommitScrubOnKeyUp(android.view.KeyEvent.KEYCODE_DPAD_UP, isScrubbing = true, wasHeldRepeat = true))
        assertFalse(router.shouldCommitScrubOnKeyUp(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, isScrubbing = false, wasHeldRepeat = true))

        // Danmaku Bitmap dimension bucketing aligns cleanly and respects max bounds
        assertEquals(64, com.bililitetv.ui.DanmakuOverlayView.bucketBitmapDim(1, 64, 3840))
        assertEquals(64, com.bililitetv.ui.DanmakuOverlayView.bucketBitmapDim(64, 64, 3840))
        assertEquals(128, com.bililitetv.ui.DanmakuOverlayView.bucketBitmapDim(65, 64, 3840))
        assertEquals(3840, com.bililitetv.ui.DanmakuOverlayView.bucketBitmapDim(5000, 64, 3840))
        assertEquals(48, com.bililitetv.ui.DanmakuOverlayView.bucketBitmapDim(36, 16, 512))
    }

    @Test
    fun updateManager_reusesVerifiedCachedApkWhenMirrorSizeUnknown() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "btv_update_cache_test_${System.nanoTime()}")
        dir.mkdirs()
        val validApk = java.io.File(dir, "update_5.107.0.apk")
        val corruptApk = java.io.File(dir, "corrupt.apk")
        try {
            java.util.zip.ZipOutputStream(validApk.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
                zos.write(ByteArray(256) { 0x42 })
                zos.closeEntry()
            }
            // Mirror-based version check yields assetSizeBytes = 0L; valid cached APK must still be reused
            assertTrue(com.bililitetv.util.UpdateManager.isCachedApkReusable(validApk, expectedSizeBytes = 0L, minBytes = 64L))
            // Exact size match succeeds; mismatch rejects stale/wrong-size file
            assertTrue(com.bililitetv.util.UpdateManager.isCachedApkReusable(validApk, expectedSizeBytes = validApk.length(), minBytes = 64L))
            assertFalse(com.bililitetv.util.UpdateManager.isCachedApkReusable(validApk, expectedSizeBytes = validApk.length() + 10L, minBytes = 64L))
            // Truncated/corrupt file is rejected even when expectedSizeBytes == 0L
            corruptApk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(128))
            assertFalse(com.bililitetv.util.UpdateManager.isCachedApkReusable(corruptApk, expectedSizeBytes = 0L, minBytes = 64L))
        } finally {
            validApk.delete()
            corruptApk.delete()
            dir.delete()
        }
    }

    @Test
    fun biliHttpClient_mediaPrewarmCooldownAndStreamPrefetchHook() {
        val http = com.bililitetv.network.BiliHttpClient
        assertFalse(http.shouldPrewarmMediaHost("", nowMs = 10_000L, lastWarmedMs = null))
        assertTrue(http.shouldPrewarmMediaHost("upos-sz-mirrorcos.bilivideo.com", nowMs = 10_000L, lastWarmedMs = null))
        assertFalse(http.shouldPrewarmMediaHost("upos-sz-mirrorcos.bilivideo.com", nowMs = 30_000L, lastWarmedMs = 10_000L))
        assertTrue(http.shouldPrewarmMediaHost("upos-sz-mirrorcos.bilivideo.com", nowMs = 55_000L, lastWarmedMs = 10_000L))

        val cache = com.bililitetv.util.StreamPrefetchCache
        val prevHook = cache.onStreamCached
        val captured = mutableListOf<String>()
        try {
            cache.clear()
            cache.onStreamCached = { info -> captured += info.videoUrls.firstOrNull().orEmpty() }
            val dummy = com.bililitetv.model.PlayStreamInfo(
                videoUrls = listOf("https://upos-sz-mirrorcos.bilivideo.com/test.m4s"),
                audioUrls = emptyList(),
                isDash = true,
                actualQn = 80,
                qualityLabel = "1080P",
                availableQns = listOf(80)
            )
            cache.put("", 100L, 80, dummy)
            assertTrue(captured.isEmpty())
            cache.put("BV1prewarm01", 100L, 80, dummy)
            assertEquals(listOf("https://upos-sz-mirrorcos.bilivideo.com/test.m4s"), captured)
        } finally {
            cache.onStreamCached = prevHook
            cache.clear()
        }
    }

    @Test
    fun searchResultCache_lruTtlAndSuggestionsHit() {
        val sc = com.bililitetv.util.SearchResultCache
        sc.clear()
        try {
            val item = com.bililitetv.model.VideoItem(
                bvid = "BV1search001",
                aid = 1L,
                cid = 2L,
                title = "黑神话悟空",
                coverUrl = "",
                author = "UP",
                durationSec = 600,
                viewCount = 100_000L
            )
            // Case-insensitive & trimmed key lookup + TTL expiry
            sc.putResults("  BlackMyth ", "video", "totalrank", listOf(item), hasMore = true, nowMs = 1_000L)
            val hit = sc.getResults("blackmyth", "video", "totalrank", nowMs = 60_000L)
            assertNotNull(hit)
            assertEquals(1, hit!!.items.size)
            assertTrue(hit.hasMore)
            assertNull(sc.getResults("blackmyth", "media_bangumi", "totalrank", nowMs = 60_000L))
            assertNull(sc.getResults("blackmyth", "video", "totalrank", nowMs = 1_000L + sc.DEFAULT_TTL_MS + 1L))

            // Suggestions cache hit + TTL
            sc.putSuggestions("HSH", listOf("黑神话", "黑神话悟空"), nowMs = 2_000L)
            assertEquals(listOf("黑神话", "黑神话悟空"), sc.getSuggestions("hsh", nowMs = 30_000L))
            assertNull(sc.getSuggestions("hsh", nowMs = 2_000L + sc.DEFAULT_TTL_MS + 1L))
        } finally {
            sc.clear()
        }
    }

    @Test
    fun detailActivity_lookaheadCoverRangeBounds() {
        val fn = com.bililitetv.ui.DetailActivity.Companion::computeLookaheadCoverRange
        assertEquals(1..8, fn(0, 20, 4))
        assertEquals(15..19, fn(14, 20, 4))
        assertTrue(fn(19, 20, 4).isEmpty())
        assertTrue(fn(-1, 20, 4).isEmpty())
        assertTrue(fn(0, 0, 4).isEmpty())
    }

    @Test
    fun wbiSigner_persistentKeyFreshnessAndUtc8MidnightBoundary() {
        val validKey = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6"
        // 2027-01-01 23:30:00 CST (UTC+8) = 2027-01-01 15:30:00 UTC
        val beforeMidnightUtcMs = java.time.Instant.parse("2027-01-01T15:30:00Z").toEpochMilli()
        val sameDayLaterMs = java.time.Instant.parse("2027-01-01T15:59:59Z").toEpochMilli()
        val afterMidnightCstMs = java.time.Instant.parse("2027-01-01T16:00:01Z").toEpochMilli()
        val morningCstMs = java.time.Instant.parse("2027-01-01T02:00:00Z").toEpochMilli()
        val withinTtlMs = morningCstMs + 5L * 60L * 60L * 1000L
        val expiredTtlMs = morningCstMs + com.bililitetv.network.WbiSigner.KEY_TTL_MS

        // Same UTC+8 day and within 6h TTL -> fresh (reused in 0ms on cold start)
        assertTrue(com.bililitetv.network.WbiSigner.isFreshKey(validKey, beforeMidnightUtcMs, sameDayLaterMs))
        assertTrue(com.bililitetv.network.WbiSigner.isFreshKey(validKey, morningCstMs, withinTtlMs))
        // Crossed 00:00 CST even though only 30m elapsed -> stale (must refresh)
        assertFalse(com.bililitetv.network.WbiSigner.isFreshKey(validKey, beforeMidnightUtcMs, afterMidnightCstMs))
        // Exceeded 6h TTL on same day -> stale
        assertFalse(com.bililitetv.network.WbiSigner.isFreshKey(validKey, morningCstMs, expiredTtlMs))
        // Clock skew backwards or malformed key -> stale
        assertFalse(com.bililitetv.network.WbiSigner.isFreshKey(validKey, sameDayLaterMs, beforeMidnightUtcMs))
        assertFalse(com.bililitetv.network.WbiSigner.isFreshKey("short_key", morningCstMs, withinTtlMs))
        assertFalse(com.bililitetv.network.WbiSigner.isFreshKey(null, morningCstMs, withinTtlMs))

        // Retryable WBI signature error codes
        assertTrue(com.bililitetv.network.WbiSigner.isWbiRetryableCode(-403))
        assertTrue(com.bililitetv.network.WbiSigner.isWbiRetryableCode(-400))
        assertTrue(com.bililitetv.network.WbiSigner.isWbiRetryableCode(-352))
        assertFalse(com.bililitetv.network.WbiSigner.isWbiRetryableCode(0))
        assertFalse(com.bililitetv.network.WbiSigner.isWbiRetryableCode(-101))
    }

    @Test
    fun biliLiveApi_ranksOfficialCdnOverPcdnAndInterleavesProtocols() {
        val raw = listOf(
            "https://xy123x45x67x89xy.mcdn.bilivideo.cn:8082/live-bvc/1.flv",
            "https://d1--cn-gotcha04.bilivideo.com/live-bvc/1.flv",
            "https://d1--cn-gotcha05.bilivideo.com/live-bvc/2.flv",
            "https://d1--cn-gotcha04.bilivideo.com/live-bvc/1.m3u8?expires=1",
            "https://d1--cn-gotcha05.bilivideo.com/live-bvc/2.m3u8?expires=1",
            "https://abc.szbdyd.com/live-bvc/pcdn.m3u8",
            "https://d1--cn-gotcha04.bilivideo.com/live-bvc/1.m3u8?expires=1" // duplicate
        )
        assertTrue(com.bililitetv.network.BiliLiveApi.isLivePcdnUrl(raw[0]))
        assertTrue(com.bililitetv.network.BiliLiveApi.isLivePcdnUrl(raw[5]))
        assertFalse(com.bililitetv.network.BiliLiveApi.isLivePcdnUrl(raw[1]))
        assertFalse(com.bililitetv.network.BiliLiveApi.isLivePcdnUrl(raw[3]))

        val ranked = com.bililitetv.network.BiliLiveApi.rankLiveStreamUrls(raw, maxCount = 8)
        assertEquals(6, ranked.size)
        // Official CDN nodes strictly precede PCDN nodes, with HLS & FLV interleaved for cross-protocol failover
        assertEquals("https://d1--cn-gotcha04.bilivideo.com/live-bvc/1.m3u8?expires=1", ranked[0])
        assertEquals("https://d1--cn-gotcha04.bilivideo.com/live-bvc/1.flv", ranked[1])
        assertEquals("https://d1--cn-gotcha05.bilivideo.com/live-bvc/2.m3u8?expires=1", ranked[2])
        assertEquals("https://d1--cn-gotcha05.bilivideo.com/live-bvc/2.flv", ranked[3])
        // PCDN lines kept strictly as last-resort fallbacks
        assertTrue(com.bililitetv.network.BiliLiveApi.isLivePcdnUrl(ranked[4]))
        assertTrue(com.bililitetv.network.BiliLiveApi.isLivePcdnUrl(ranked[5]))

        // Adjacent live channel prefetch covers both next (+1) and previous (-1) without duplicates
        assertEquals(emptyList<Int>(), com.bililitetv.ui.LivePlayerActivity.adjacentRoomIndices(0, 1))
        assertEquals(listOf(1), com.bililitetv.ui.LivePlayerActivity.adjacentRoomIndices(0, 2))
        assertEquals(listOf(1, 4), com.bililitetv.ui.LivePlayerActivity.adjacentRoomIndices(0, 5))
        assertEquals(listOf(0, 3), com.bililitetv.ui.LivePlayerActivity.adjacentRoomIndices(4, 5))
        assertEquals(6_000L, com.bililitetv.ui.LivePlayerActivity.LIVE_BUFFERING_WATCHDOG_MS)
    }

    @Test
    fun liveStreamPrefetchCache_hitTtlOfflineGuardLruAndPrewarmHook() {
        val cache = com.bililitetv.util.LiveStreamPrefetchCache
        val prevHook = cache.onLiveStreamCached
        val warmed = mutableListOf<String>()
        try {
            cache.clear()
            cache.onLiveStreamCached = { info -> warmed += info.url }

            val liveInfo = com.bililitetv.model.LiveStreamInfo(
                url = "https://d1--cn-gotcha04.bilivideo.com/live-bvc/1.m3u8",
                currentQn = 10000,
                availableQns = listOf(10000, 400),
                uid = 100L,
                uname = "主播A",
                title = "直播中",
                urls = listOf("https://d1--cn-gotcha04.bilivideo.com/live-bvc/1.m3u8"),
                liveStatus = 1
            )
            // Offline rooms or blank URLs must NOT be cached or trigger prewarm
            cache.put(1001L, 10000, liveInfo.copy(liveStatus = 0), nowMs = 1_000L)
            cache.put(1002L, 10000, liveInfo.copy(url = "", urls = emptyList()), nowMs = 1_000L)
            assertFalse(cache.containsFresh(1001L, 10000, nowMs = 1_000L))
            assertFalse(cache.containsFresh(1002L, 10000, nowMs = 1_000L))
            assertTrue(warmed.isEmpty())

            // Valid room caches, triggers prewarm hook, hits within TTL, and consumes on take()
            cache.put(2001L, 10000, liveInfo, nowMs = 10_000L)
            assertEquals(listOf(liveInfo.url), warmed)
            assertTrue(cache.containsFresh(2001L, 10000, nowMs = 50_000L))
            assertFalse(cache.containsFresh(2001L, 400, nowMs = 50_000L))
            val hit = cache.take(2001L, 10000, nowMs = 50_000L)
            assertNotNull(hit)
            assertEquals(liveInfo.url, hit!!.url)
            assertNull(cache.take(2001L, 10000, nowMs = 50_000L))

            // Expired entry returns null
            cache.put(2002L, 10000, liveInfo, nowMs = 10_000L)
            assertNull(cache.take(2002L, 10000, nowMs = 10_000L + cache.DEFAULT_TTL_MS + 1L))
        } finally {
            cache.onLiveStreamCached = prevHook
            cache.clear()
        }
    }

    @Test
    fun miniRelatedAdapter_disjointSwapFastPathDetection() {
        assertTrue(com.bililitetv.ui.MiniRelatedAdapter.isDisjointSwap(emptyList(), listOf("BV1a:1")))
        assertTrue(com.bililitetv.ui.MiniRelatedAdapter.isDisjointSwap(listOf("BV1a:1"), emptyList()))
        // Switching tabs (Related -> Episodes -> UP Videos) has zero overlap -> skip O(N^2) DiffUtil
        assertTrue(com.bililitetv.ui.MiniRelatedAdapter.isDisjointSwap(listOf("BV1a:1", "BV1b:2"), listOf("BV1c:3", "BV1d:4")))
        // Refreshing / updating same tab with shared item -> run DiffUtil
        assertFalse(com.bililitetv.ui.MiniRelatedAdapter.isDisjointSwap(listOf("BV1a:1", "BV1b:2"), listOf("BV1b:2", "BV1c:3")))
    }

    @Test
    fun livePlayer_nextLiveLineIndexWrapsAndHandlesSingleLine() {
        assertEquals(-1, com.bililitetv.ui.LivePlayerActivity.nextLiveLineIndex(0, 0))
        assertEquals(-1, com.bililitetv.ui.LivePlayerActivity.nextLiveLineIndex(0, 1))
        assertEquals(1, com.bililitetv.ui.LivePlayerActivity.nextLiveLineIndex(0, 3))
        assertEquals(2, com.bililitetv.ui.LivePlayerActivity.nextLiveLineIndex(1, 3))
        assertEquals(0, com.bililitetv.ui.LivePlayerActivity.nextLiveLineIndex(2, 3))
    }

    @Test
    fun mainActivity_nextSectionOrdinalWrapsBothWays() {
        assertEquals(0, com.bililitetv.ui.MainActivity.nextSectionOrdinal(0, 1, +1))
        assertEquals(1, com.bililitetv.ui.MainActivity.nextSectionOrdinal(0, 6, +1))
        assertEquals(0, com.bililitetv.ui.MainActivity.nextSectionOrdinal(5, 6, +1))
        assertEquals(5, com.bililitetv.ui.MainActivity.nextSectionOrdinal(0, 6, -1))
        assertEquals(4, com.bililitetv.ui.MainActivity.nextSectionOrdinal(5, 6, -1))
    }

    @Test
    fun searchActivity_nextTypeIndexWrapsBothWays() {
        assertEquals(0, com.bililitetv.ui.SearchActivity.nextTypeIndex(0, 1, +1))
        assertEquals(1, com.bililitetv.ui.SearchActivity.nextTypeIndex(0, 4, +1))
        assertEquals(0, com.bililitetv.ui.SearchActivity.nextTypeIndex(3, 4, +1))
        assertEquals(3, com.bililitetv.ui.SearchActivity.nextTypeIndex(0, 4, -1))
        assertEquals(2, com.bililitetv.ui.SearchActivity.nextTypeIndex(3, 4, -1))
    }

    @Test
    fun biliVideoApi_rankVodStreamUrlsPrefersOfficialMirrorOverPcdn() {
        val pcdn1 = "https://xy112x34x56x78xy.mcdn.bilivideo.cn:4480/v1/resource/demo.m4s"
        val pcdn2 = "https://112.45.67.89:8082/upgcxcode/demo.m4s"
        val overseas = "https://upos-sz-mirrorakam.akamaized.net/upgcxcode/demo.m4s"
        val mirrorCos = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/demo.m4s"
        val mirrorAli = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/demo.m4s"

        val ranked = com.bililitetv.network.BiliVideoApi.rankVodStreamUrls(
            listOf(pcdn1, overseas, pcdn2, mirrorCos, mirrorAli)
        )
        assertEquals(listOf(mirrorCos, mirrorAli, overseas, pcdn1, pcdn2), ranked)
        assertTrue(com.bililitetv.network.BiliVideoApi.isPcdnUrl(pcdn1))
        assertTrue(com.bililitetv.network.BiliVideoApi.isPcdnUrl(pcdn2))
        assertFalse(com.bililitetv.network.BiliVideoApi.isPcdnUrl(mirrorCos))
    }

    @Test
    fun playerActivity_resolveAutoPlayStartDefersDuringOnCreate() {
        // Cached stream resolved in onCreate before onStart (isStarted=false) MUST defer to onStart
        assertEquals(false to true, com.bililitetv.ui.PlayerActivity.resolveAutoPlayStart(autoPlay = true, isStarted = false))
        // Normal started state plays immediately without deferral
        assertEquals(true to false, com.bililitetv.ui.PlayerActivity.resolveAutoPlayStart(autoPlay = true, isStarted = true))
        // Explicit autoPlay=false never auto-starts or defers
        assertEquals(false to false, com.bililitetv.ui.PlayerActivity.resolveAutoPlayStart(autoPlay = false, isStarted = false))
        assertEquals(false to false, com.bililitetv.ui.PlayerActivity.resolveAutoPlayStart(autoPlay = false, isStarted = true))
    }

    @Test
    fun mainActivity_refreshFocusRestoreAndUndoVisibility() {
        assertEquals(-1, com.bililitetv.ui.MainActivity.clampRestoreFocusPos(0, 0))
        assertEquals(0, com.bililitetv.ui.MainActivity.clampRestoreFocusPos(-2, 10))
        assertEquals(5, com.bililitetv.ui.MainActivity.clampRestoreFocusPos(5, 10))
        assertEquals(9, com.bililitetv.ui.MainActivity.clampRestoreFocusPos(25, 10))
        assertFalse(com.bililitetv.ui.MainActivity.shouldShowUndoButton(0))
        assertTrue(com.bililitetv.ui.MainActivity.shouldShowUndoButton(1))
    }

    @Test
    fun detailActivity_resolveResumeProgressAndFormatHint() {
        val midProgress = com.bililitetv.util.WatchProgressStore.WatchProgress(progressSec = 325, durationSec = 900, isFinished = false)
        val finished = com.bililitetv.util.WatchProgressStore.WatchProgress(progressSec = -1, durationSec = 900, isFinished = true)
        val tiny = com.bililitetv.util.WatchProgressStore.WatchProgress(progressSec = 2, durationSec = 900, isFinished = false)

        assertEquals(325, com.bililitetv.ui.DetailActivity.resolveResumeProgressSec(0, midProgress))
        assertEquals("继续播放 05:25", com.bililitetv.ui.DetailActivity.formatPlayActionHint(325, isFinished = false))
        assertEquals("继续播放 1:02:05", com.bililitetv.ui.DetailActivity.formatPlayActionHint(3725, isFinished = false))

        assertEquals(0, com.bililitetv.ui.DetailActivity.resolveResumeProgressSec(120, finished))
        assertEquals("已看完 · 重新播放", com.bililitetv.ui.DetailActivity.formatPlayActionHint(0, isFinished = true))

        assertEquals(0, com.bililitetv.ui.DetailActivity.resolveResumeProgressSec(60, tiny))
        assertEquals(85, com.bililitetv.ui.DetailActivity.resolveResumeProgressSec(85, null))
        assertEquals("立即播放", com.bililitetv.ui.DetailActivity.formatPlayActionHint(0, isFinished = false))
    }

    @Test
    fun biliHttpClient_collectDistinctPrewarmUrlsDeduplicatesByHost() {
        val prefix = "https" + "://"
        val vSame = prefix + "cdn-a.local" + "/video.m4s"
        val aSame = prefix + "cdn-a.local" + "/audio.m4s"
        val aDiff = prefix + "cdn-b.local" + "/audio.m4s"

        assertEquals(listOf(vSame), com.bililitetv.network.BiliHttpClient.collectDistinctPrewarmUrls(vSame, aSame))
        assertEquals(listOf(vSame, aDiff), com.bililitetv.network.BiliHttpClient.collectDistinctPrewarmUrls(vSame, aDiff))
        assertEquals(listOf(aDiff), com.bililitetv.network.BiliHttpClient.collectDistinctPrewarmUrls(null, aDiff))
        assertEquals(emptyList<String>(), com.bililitetv.network.BiliHttpClient.collectDistinctPrewarmUrls("not-a-url", ""))
    }

    @Test
    fun playerActivity_shouldUseRightSheetForSpeed() {
        assertTrue(com.bililitetv.ui.PlayerActivity.shouldUseRightSheetForSpeed(fromQuickMenu = true, isControllerVisible = false))
        assertTrue(com.bililitetv.ui.PlayerActivity.shouldUseRightSheetForSpeed(fromQuickMenu = true, isControllerVisible = true))
        assertTrue(com.bililitetv.ui.PlayerActivity.shouldUseRightSheetForSpeed(fromQuickMenu = false, isControllerVisible = false))
        assertFalse(com.bililitetv.ui.PlayerActivity.shouldUseRightSheetForSpeed(fromQuickMenu = false, isControllerVisible = true))
    }

    @Test
fun spaceActivity_focusClampAndHeaderNavigation() {
assertEquals(-1, com.bililitetv.ui.SpaceActivity.clampSpaceFocusPos(0, 0))
assertEquals(0, com.bililitetv.ui.SpaceActivity.clampSpaceFocusPos(-3, 8))
assertEquals(4, com.bililitetv.ui.SpaceActivity.clampSpaceFocusPos(4, 8))
assertEquals(7, com.bililitetv.ui.SpaceActivity.clampSpaceFocusPos(20, 8))

assertEquals(0, com.bililitetv.ui.SpaceActivity.nextVisibleHeaderIndex(0, 3, -1))
assertEquals(1, com.bililitetv.ui.SpaceActivity.nextVisibleHeaderIndex(0, 3, +1))
assertEquals(2, com.bililitetv.ui.SpaceActivity.nextVisibleHeaderIndex(2, 3, +1))
assertEquals(-1, com.bililitetv.ui.SpaceActivity.nextVisibleHeaderIndex(0, 0, +1))
}

    @Test
    fun videoCardAdapter_fastFormatters() {
        assertEquals("", com.bililitetv.ui.VideoCardAdapter.formatDurationFast(0))
        assertEquals("00:05", com.bililitetv.ui.VideoCardAdapter.formatDurationFast(5))
        assertEquals("01:05", com.bililitetv.ui.VideoCardAdapter.formatDurationFast(65))
        assertEquals("1:01:05", com.bililitetv.ui.VideoCardAdapter.formatDurationFast(3665))
        assertEquals("", com.bililitetv.ui.VideoCardAdapter.formatViewsFast(0))
        assertEquals("▶ 999", com.bililitetv.ui.VideoCardAdapter.formatViewsFast(999))
        assertEquals("▶ 1.0万", com.bililitetv.ui.VideoCardAdapter.formatViewsFast(10_000))
        assertEquals("▶ 1.3万", com.bililitetv.ui.VideoCardAdapter.formatViewsFast(12_540))
        assertEquals("▶ 1.0亿", com.bililitetv.ui.VideoCardAdapter.formatViewsFast(100_000_000))
        assertEquals("▶ 1.3亿", com.bililitetv.ui.VideoCardAdapter.formatViewsFast(125_000_000))
    }

    @Test
    fun searchActivity_shouldFocusResultsAfterReset() {
        assertTrue(com.bililitetv.ui.SearchActivity.shouldFocusResultsAfterReset(autoFocusResults = false, pendingFocusResults = true, focusOnTabBar = true))
        assertTrue(com.bililitetv.ui.SearchActivity.shouldFocusResultsAfterReset(autoFocusResults = true, pendingFocusResults = false, focusOnTabBar = false))
        assertFalse(com.bililitetv.ui.SearchActivity.shouldFocusResultsAfterReset(autoFocusResults = true, pendingFocusResults = false, focusOnTabBar = true))
        assertFalse(com.bililitetv.ui.SearchActivity.shouldFocusResultsAfterReset(autoFocusResults = false, pendingFocusResults = false, focusOnTabBar = false))
    }

    @Test
    fun livePlayer_shouldReloadOnOkKeyHandlesErrorAndIdle() {
        assertFalse(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = false, hasStreamUrls = true))
        assertTrue(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = true, hasStreamUrls = true))
        assertTrue(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = false, hasStreamUrls = false))
        assertTrue(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = false, hasStreamUrls = true, hasPlayerError = true))
        assertTrue(com.bililitetv.ui.LivePlayerActivity.shouldReloadOnOkKey(isRoomOffline = false, hasStreamUrls = true, isPlayerIdle = true))
    }

    @Test
    fun settingsActivity_nextPartitionFocusIndex() {
        assertEquals(4, com.bililitetv.ui.SettingsActivity.nextPartitionFocusIndex(editedIndex = 4, action = 0))
        assertEquals(0, com.bililitetv.ui.SettingsActivity.nextPartitionFocusIndex(editedIndex = 4, action = 1))
        assertEquals(0, com.bililitetv.ui.SettingsActivity.nextPartitionFocusIndex(editedIndex = -2, action = 0))
    }

    @Test
    fun playerActivity_danmakuLookaheadSegment() {
        assertNull(com.bililitetv.ui.PlayerActivity.danmakuLookaheadSegment(-1.0, 900.0))
        assertNull(com.bililitetv.ui.PlayerActivity.danmakuLookaheadSegment(120.0, 900.0))
        assertNull(com.bililitetv.ui.PlayerActivity.danmakuLookaheadSegment(329.9, 900.0))
        assertEquals(2, com.bililitetv.ui.PlayerActivity.danmakuLookaheadSegment(330.0, 900.0))
        assertEquals(2, com.bililitetv.ui.PlayerActivity.danmakuLookaheadSegment(359.0, 900.0))
        assertEquals(3, com.bililitetv.ui.PlayerActivity.danmakuLookaheadSegment(690.0, 1200.0))
        // Near end of a 350s video (no segment 2 exists) -> null
        assertNull(com.bililitetv.ui.PlayerActivity.danmakuLookaheadSegment(340.0, 350.0))
    }

    @Test
    fun danmakuBitmapPoolBestFitReuse() {
        assertEquals(48, com.bililitetv.ui.DanmakuOverlayView.MAX_POOLED_BITMAPS)
        // Exact match takes precedence over slightly oversized candidates
        val pool1 = listOf(384 to 64, 256 to 64, 320 to 64)
        assertEquals(1, com.bililitetv.ui.DanmakuOverlayView.selectReusableBitmapIndex(pool1, 256, 64))
        // Best-fit smallest area within slack (width +128, height +16)
        val pool2 = listOf(384 to 80, 320 to 64, 384 to 64)
        assertEquals(1, com.bililitetv.ui.DanmakuOverlayView.selectReusableBitmapIndex(pool2, 256, 64))
        // Reject smaller than required or exceeding slack
        val pool3 = listOf(192 to 64, 256 to 48, 448 to 64, 256 to 96)
        assertEquals(-1, com.bililitetv.ui.DanmakuOverlayView.selectReusableBitmapIndex(pool3, 256, 64))
        // Empty pool or invalid dims
        assertEquals(-1, com.bililitetv.ui.DanmakuOverlayView.selectReusableBitmapIndex(emptyList(), 256, 64))
        assertEquals(-1, com.bililitetv.ui.DanmakuOverlayView.selectReusableBitmapIndex(pool1, 0, 64))
    }

    @Test
fun tvChannelFeedLookaheadTargets() {
val feed = com.bililitetv.util.TvChannelFeed()
assertTrue(feed.peekPrefetchTargets(2).isEmpty())
val items = listOf(
com.bililitetv.model.VideoItem("BV1a", 1L, 10L, "t1", "", "up", 60, 100L),
com.bililitetv.model.VideoItem("BV1b", 2L, 20L, "t2", "", "up", 60, 100L),
com.bililitetv.model.VideoItem("BV1c", 3L, 30L, "t3", "", "up", 60, 100L),
com.bililitetv.model.VideoItem("BV1d", 4L, 40L, "t4", "", "up", 60, 100L)
)
feed.seed(items, startIndex = 0, shuffleAll = false)
val first2 = feed.peekPrefetchTargets(2)
assertEquals(2, first2.size)
assertEquals(2, first2.map { it.bvid }.toSet().size)
assertTrue(first2.none { it.bvid == "BV1a" })
assertTrue(feed.peekPrefetchTargets(0).isEmpty())
// Advance to index 2 (only 1 item remains ahead)
feed.step(+1)
feed.step(+1)
assertEquals(1, feed.peekPrefetchTargets(2).size)
// Advance to last index (0 items remain ahead)
feed.step(+1)
assertTrue(feed.peekPrefetchTargets(2).isEmpty())
}

    @Test
    fun ambientBackdropColorDeltaThreshold() {
        assertEquals(128, com.bililitetv.util.AmbientBackdropHelper.MAX_COLOR_CACHE_SIZE)
        assertFalse(com.bililitetv.util.AmbientBackdropHelper.shouldAnimateGlow(0xFF121214.toInt(), 0xFF121214.toInt()))
        assertFalse(com.bililitetv.util.AmbientBackdropHelper.shouldAnimateGlow(0xFF121214.toInt(), 0xFF151618.toInt()))
        assertTrue(com.bililitetv.util.AmbientBackdropHelper.shouldAnimateGlow(0xFF121214.toInt(), 0xFF181214.toInt()))
        assertTrue(com.bililitetv.util.AmbientBackdropHelper.shouldAnimateGlow(0xFF121214.toInt(), 0xFF121A14.toInt()))
        assertTrue(com.bililitetv.util.AmbientBackdropHelper.shouldAnimateGlow(0xFF121214.toInt(), 0xFF121220.toInt()))
    }

    @Test
    fun videoshotSheetLocationAndCommentCount() {
        assertEquals(3, com.bililitetv.util.VideoshotPreviewer.MAX_CACHED_SHEETS)
        assertNull(com.bililitetv.util.VideoshotPreviewer.resolveSheetLocation(intArrayOf(), 10, 10, 10))
        assertNull(com.bililitetv.util.VideoshotPreviewer.resolveSheetLocation(intArrayOf(0, 5), 5, 0, 10))
        val ts = IntArray(12) { it * 10 } // 0, 10, 20, ..., 110; 2x2=4 frames per sheet
        val loc0 = com.bililitetv.util.VideoshotPreviewer.resolveSheetLocation(ts, 25, 2, 2)
        assertEquals(0, loc0?.sheetIdx)
        assertEquals(0, loc0?.col)
        assertEquals(1, loc0?.row)
        val loc1 = com.bililitetv.util.VideoshotPreviewer.resolveSheetLocation(ts, 55, 2, 2)
        assertEquals(1, loc1?.sheetIdx)
        assertEquals(1, loc1?.col)
        assertEquals(0, loc1?.row)
        val loc2 = com.bililitetv.util.VideoshotPreviewer.resolveSheetLocation(ts, 200, 2, 2)
        assertEquals(2, loc2?.sheetIdx)
        assertEquals(1, loc2?.col)
        assertEquals(1, loc2?.row)

        assertEquals("9999", com.bililitetv.ui.CommentAdapter.formatCompactCount(9999))
        assertEquals("1万", com.bililitetv.ui.CommentAdapter.formatCompactCount(10_000))
        assertEquals("1.3万", com.bililitetv.ui.CommentAdapter.formatCompactCount(12_600))
        assertEquals("2万", com.bililitetv.ui.CommentAdapter.formatCompactCount(19_950))
    }

    @Test
    fun commentEmoteRenderer_findsMultipleEmotesAndDefinesCacheBound() {
        assertEquals(64, com.bililitetv.util.CommentEmoteRenderer.MAX_EMOTE_CACHE_SIZE)
        val emotes = mapOf(
            "[doge]" to "emote_doge.png",
            "[打call]" to "emote_call.png",
            "" to "emote_blank.png",
            "[empty]" to " "
        )
        val matches = com.bililitetv.util.CommentEmoteRenderer.findEmoteMatches("好耶[doge][打call][doge]", emotes)
        assertEquals(3, matches.size)
        val dogeMatches = matches.filter { it.url == "emote_doge.png" }
        assertEquals(2, dogeMatches.size)
        assertEquals(2, dogeMatches[0].start)
        assertEquals(8, dogeMatches[0].end)
        assertTrue(com.bililitetv.util.CommentEmoteRenderer.findEmoteMatches("纯文本无表情", emotes).isEmpty())
    }

    @Test
    fun danmakuFilter_shouldAllowLiveChecksLocalAndCloudKeywordsCaseInsensitively() {
        val clean = DanmakuItem(1.0, 1, 0xFFFFFFFF.toInt(), "太强了")
        val cloudHit = DanmakuItem(2.0, 1, 0xFFFFFFFF.toInt(), "这是 SPAM 广告")
        val localHit = DanmakuItem(3.0, 1, 0xFFFFFFFF.toInt(), "剧透慎入")
        assertTrue(DanmakuFilter.shouldAllowLive(clean, listOf(" ", "剧透"), listOf("spam"), blockColorful = true))
        assertFalse(DanmakuFilter.shouldAllowLive(cloudHit, listOf("剧透"), listOf("spam"), blockColorful = false))
        assertFalse(DanmakuFilter.shouldAllowLive(localHit, listOf("剧透"), listOf("spam"), blockColorful = false))
    }

    @Test
    fun miniRelatedAdapter_formatDurationFastFormatsMinutesAndHours() {
        assertEquals("", com.bililitetv.ui.MiniRelatedAdapter.formatDurationFast(0))
        assertEquals("", com.bililitetv.ui.MiniRelatedAdapter.formatDurationFast(-5))
        assertEquals("00:09", com.bililitetv.ui.MiniRelatedAdapter.formatDurationFast(9))
        assertEquals("05:42", com.bililitetv.ui.MiniRelatedAdapter.formatDurationFast(342))
        assertEquals("1:02:05", com.bililitetv.ui.MiniRelatedAdapter.formatDurationFast(3725))
    }

    @Test
    fun searchResultCache_cachesHotWordsWithinTtlAndExpires() {
        com.bililitetv.util.SearchResultCache.clear()
        val now = 1_000_000L
        assertNull(com.bililitetv.util.SearchResultCache.getHotWords(now))
        com.bililitetv.util.SearchResultCache.putHotWords(listOf("黑神话", "4K评测"), now)
        assertEquals(listOf("黑神话", "4K评测"), com.bililitetv.util.SearchResultCache.getHotWords(now + 60_000L))
        assertNull(
            com.bililitetv.util.SearchResultCache.getHotWords(
                now + com.bililitetv.util.SearchResultCache.HOT_WORDS_TTL_MS + 1L
            )
        )
        com.bililitetv.util.SearchResultCache.clear()
    }

    @Test
    fun detailActivity_formatCompactStatAndStreamCacheCapacity() {
        assertEquals(16, com.bililitetv.util.StreamPrefetchCache.MAX_ENTRIES)
        assertEquals("0", com.bililitetv.ui.DetailActivity.formatCompactStat(-10L))
        assertEquals("9999", com.bililitetv.ui.DetailActivity.formatCompactStat(9999L))
        assertEquals("1.0万", com.bililitetv.ui.DetailActivity.formatCompactStat(10_000L))
        assertEquals("12.9万", com.bililitetv.ui.DetailActivity.formatCompactStat(128_540L))
        assertEquals("1.0亿", com.bililitetv.ui.DetailActivity.formatCompactStat(100_000_000L))
        assertEquals("2.4亿", com.bililitetv.ui.DetailActivity.formatCompactStat(235_000_000L))
    }

    @Test
    fun ipPreferenceDns_appliesModeAndCacheTtlAndLiveCacheCapacity() {
        assertEquals(16, com.bililitetv.util.LiveStreamPrefetchCache.MAX_ENTRIES)
        assertTrue(com.bililitetv.network.IpPreferenceDns.isCacheFresh(1_000L, 60_999L))
        assertFalse(com.bililitetv.network.IpPreferenceDns.isCacheFresh(1_000L, 61_000L))
        assertFalse(com.bililitetv.network.IpPreferenceDns.isCacheFresh(2_000L, 1_999L))

        val ipv4 = java.net.InetAddress.getByAddress("demo", byteArrayOf(127, 0, 0, 1))
        val ipv6 = java.net.InetAddress.getByAddress("demo", ByteArray(16) { if (it == 15) 1 else 0 })
        val mixed = listOf(ipv6, ipv4)
        assertEquals(listOf(ipv6, ipv4), com.bililitetv.network.IpPreferenceDns.applyIpPreference(mixed, 0))
        assertEquals(listOf(ipv4, ipv6), com.bililitetv.network.IpPreferenceDns.applyIpPreference(mixed, 1))
        assertEquals(listOf(ipv4), com.bililitetv.network.IpPreferenceDns.applyIpPreference(mixed, 2))
        assertEquals(listOf(ipv6), com.bililitetv.network.IpPreferenceDns.applyIpPreference(listOf(ipv6), 2))
    }

    @Test
    fun subtitleManager_resolveCueAtHandlesNoneSingleAndOverlapping() {
        assertEquals(8, com.bililitetv.util.SubtitleManager.MAX_CACHED_TRACKS)
        val cues = listOf(
            com.bililitetv.model.SubtitleCue(1.0, 4.0, "第一行"),
            com.bililitetv.model.SubtitleCue(2.5, 5.0, "第二行"),
            com.bililitetv.model.SubtitleCue(7.0, 9.0, "第三行")
        )
        assertNull(com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 0.5, maxDurationSec = 4.0))
        assertEquals("第一行", com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 1.5, maxDurationSec = 4.0))
        assertEquals("第一行\n第二行", com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 3.0, maxDurationSec = 4.0))
        assertNull(com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 6.0, maxDurationSec = 4.0))
        assertEquals("第三行", com.bililitetv.util.SubtitleManager.resolveCueAt(cues, 8.0, maxDurationSec = 4.0))
    }

@Test
fun commentLinkParserAndHtmlParser_fastPathPreservesPlainAndEntityOutput() {
assertTrue(CommentLinkParser.parse("普通热评没有任何链接或时间点", null).isEmpty())
val plain = "4K 60fps 实拍评测"
assertEquals(plain, BiliHtmlParser.unescapeHtml(plain))
assertEquals("A&B <C> 'D'", BiliHtmlParser.unescapeHtml("&#65;&amp;&#x42; &lt;C&gt; &#39;D&#39;"))
}

    @Test
    fun protobufDanmakuParser_parsesMultipleUnsortedElemsInChronologicalOrder() {
        assertTrue(ProtobufDanmakuParser.parseSegment(ByteArray(0)).isEmpty())
        fun makeElem(progressMs: Int, text: String): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(0x10)
            var v = progressMs
            while (v >= 0x80) {
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            out.write(v)
            out.write(0x18); out.write(0x01)
            val utf8 = text.toByteArray(Charsets.UTF_8)
            out.write(0x3A); out.write(utf8.size); out.write(utf8)
            return out.toByteArray()
        }
        val late = makeElem(5000, "second")
        val early = makeElem(1200, "first")
        val packet = ByteArrayOutputStream().apply {
            write(0x0A); write(late.size); write(late)
            write(0x0A); write(early.size); write(early)
        }.toByteArray()
        val parsed = ProtobufDanmakuParser.parseSegment(packet)
        assertEquals(2, parsed.size)
        assertEquals("first", parsed[0].text)
        assertEquals(1.2, parsed[0].timeSec, 0.001)
        assertEquals("second", parsed[1].text)
        assertEquals(5.0, parsed[1].timeSec, 0.001)
    }

@Test
fun playerActivity_formatMsFast_handlesEdgeCases() {
assertEquals("00:00", com.bililitetv.ui.PlayerActivity.formatMsFast(-500L))
assertEquals("00:00", com.bililitetv.ui.PlayerActivity.formatMsFast(0L))
assertEquals("00:05", com.bililitetv.ui.PlayerActivity.formatMsFast(5_000L))
assertEquals("01:05", com.bililitetv.ui.PlayerActivity.formatMsFast(65_000L))
assertEquals("1:01:01", com.bililitetv.ui.PlayerActivity.formatMsFast(3_661_000L))
}

    @Test
    fun liveDanmakuClient_preFilterAndHeaderReaders_workCorrectly() {
        assertTrue(com.bililitetv.network.LiveDanmakuClient.isLikelyDanmuCommand("""{"cmd":"DANMU_MSG","info":[]}"""))
        assertTrue(com.bililitetv.network.LiveDanmakuClient.isLikelyDanmuCommand("""{"cmd": "DANMU_MSG:4:0:2:2:2:0","info":[]}"""))
        assertFalse(com.bililitetv.network.LiveDanmakuClient.isLikelyDanmuCommand("""{"cmd":"INTERACT_WORD","data":{}}"""))
        assertFalse(com.bililitetv.network.LiveDanmakuClient.isLikelyDanmuCommand("""{"cmd":"SEND_GIFT","data":{}}"""))
        assertEquals(258, com.bililitetv.network.LiveDanmakuClient.readIntBE(byteArrayOf(0x00, 0x00, 0x01, 0x02), 0))
        assertEquals(16, com.bililitetv.network.LiveDanmakuClient.readShortBE(byteArrayOf(0x00, 0x10, 0x00, 0x02), 0))
        assertEquals(2, com.bililitetv.network.LiveDanmakuClient.readShortBE(byteArrayOf(0x00, 0x10, 0x00, 0x02), 2))
    }

@Test
fun danmakuOverlayView_canFitScrollTail_checksCollisionAndCatchUp() {
assertTrue(com.bililitetv.ui.DanmakuOverlayView.canFitScrollTail(-1f, 0f, 1920f, 300f))
assertFalse(com.bililitetv.ui.DanmakuOverlayView.canFitScrollTail(1920f, 200f, 1920f, 200f))
assertTrue(com.bililitetv.ui.DanmakuOverlayView.canFitScrollTail(1000f, 200f, 1920f, 180f))
assertFalse(com.bililitetv.ui.DanmakuOverlayView.canFitScrollTail(1600f, 100f, 1920f, 300f))
assertTrue(com.bililitetv.ui.DanmakuOverlayView.canFitScrollTail(200f, 200f, 1920f, 250f))
}

@Test
fun playerDanmakuCoordinator_mergeSortedDanmaku_mergesAndCapsCorrectly() {
fun dm(t: Double) = com.bililitetv.model.DanmakuItem(t, 1, 0xFFFFFFFF.toInt(), "t$t")
val appended = com.bililitetv.ui.player.PlayerDanmakuCoordinator.mergeSortedDanmaku(
listOf(dm(1.0), dm(2.0)),
listOf(dm(3.0), dm(4.0)),
maxCount = 3
)
assertEquals(listOf(2.0, 3.0, 4.0), appended.map { it.timeSec })

val merged = com.bililitetv.ui.player.PlayerDanmakuCoordinator.mergeSortedDanmaku(
listOf(dm(1.0), dm(5.0)),
listOf(dm(4.0), dm(2.0)),
maxCount = 10
)
assertEquals(listOf(1.0, 2.0, 4.0, 5.0), merged.map { it.timeSec })

val capped = com.bililitetv.ui.player.PlayerDanmakuCoordinator.mergeSortedDanmaku(
listOf(dm(1.0), dm(5.0)),
listOf(dm(2.0), dm(4.0), dm(6.0)),
maxCount = 3
)
assertEquals(listOf(4.0, 5.0, 6.0), capped.map { it.timeSec })
}

    @Test
    fun danmakuFilter_mergeAndNormalize_behaveEquivalently() {
        assertEquals(
            "hahahaha66",
            com.bililitetv.util.LiveAntiSpamFilter.normalizeForSpam("  HaHaHaha!!! 【6666】 ")
        )
        assertEquals(
            "打卡",
            com.bililitetv.util.LiveAntiSpamFilter.normalizeForSpam("打卡！！！")
        )
        val merged = com.bililitetv.util.DanmakuFilter.filterAndMerge(
            items = listOf(
                DanmakuItem(10.0, 1, 0xFFFFFFFF.toInt(), "666"),
                DanmakuItem(1.0, 1, 0xFFFFFFFF.toInt(), "666"),
                DanmakuItem(3.0, 1, 0xFFFFFFFF.toInt(), "666"),
                DanmakuItem(4.0, 1, 0xFFFFFFFF.toInt(), " 666 ")
            ),
            localKeywords = emptyList(),
            cloudKeywords = emptyList(),
            blockColorful = false,
            mergeRepeats = true
        )
        assertEquals(2, merged.size)
        assertEquals(1.0, merged[0].timeSec, 0.0)
        assertEquals("666 ×3", merged[0].text)
        assertEquals(10.0, merged[1].timeSec, 0.0)
        assertEquals("666", merged[1].text)
    }

@Test
fun tvChannelFeed_shouldReusePrefetch_checksQnAndTtl() {
    assertTrue(TvChannelFeed.shouldReusePrefetch(120, 120, 1_000L, 61_000L, 300_000L))
    assertFalse(TvChannelFeed.shouldReusePrefetch(80, 120, 1_000L, 61_000L, 300_000L))
    assertTrue(TvChannelFeed.shouldReusePrefetch(80, 0, 1_000L, 61_000L, 300_000L))
    assertFalse(TvChannelFeed.shouldReusePrefetch(120, 120, 1_000L, 301_001L, 300_000L))
    assertFalse(TvChannelFeed.shouldReusePrefetch(120, 120, 5_000L, 4_999L, 300_000L))
}

    @Test
    fun detailActivity_shouldStartDetailStreamPrefetch_deduplicatesInFlight() {
    assertFalse(com.bililitetv.ui.DetailActivity.shouldStartDetailStreamPrefetch("BV1a:10:120", "BV1a:10:120", true, false))
    assertTrue(com.bililitetv.ui.DetailActivity.shouldStartDetailStreamPrefetch("BV1a:10:120", "BV1a:10:120", false, false))
    assertTrue(com.bililitetv.ui.DetailActivity.shouldStartDetailStreamPrefetch("BV1a:20:120", "BV1a:10:120", true, false))
    assertFalse(com.bililitetv.ui.DetailActivity.shouldStartDetailStreamPrefetch("BV1a:10:120", "", false, true))
    }

    @Test
    fun wbiSigner_stripAndEncode_preserveExpectedOutput() {
        assertEquals("BV1ab2C3d", com.bililitetv.network.WbiSigner.stripWbiChars("BV1ab2C3d"))
        assertEquals("abcdef", com.bililitetv.network.WbiSigner.stripWbiChars("a!b'c(d)e*f"))
        assertEquals("BV1_a-b.c~1", com.bililitetv.network.WbiSigner.encodeUri("BV1_a-b.c~1"))
        assertEquals("hello%20world", com.bililitetv.network.WbiSigner.encodeUri("hello world"))
    }

@Test
fun mainActivity_shouldRefreshMetaCache_handlesTtlAndEmptyState() {
assertTrue(com.bililitetv.ui.MainActivity.shouldRefreshMetaCache(false, 1_000L, 2_000L, 300_000L))
assertTrue(com.bililitetv.ui.MainActivity.shouldRefreshMetaCache(true, 0L, 2_000L, 300_000L))
assertFalse(com.bililitetv.ui.MainActivity.shouldRefreshMetaCache(true, 1_000L, 60_000L, 300_000L))
assertTrue(com.bililitetv.ui.MainActivity.shouldRefreshMetaCache(true, 1_000L, 301_000L, 300_000L))
assertTrue(com.bililitetv.ui.MainActivity.shouldRefreshMetaCache(true, 5_000L, 4_000L, 300_000L))
}

    @Test
    fun mainActivity_limitPrefetchTargets_deduplicatesAndCaps() {
        assertEquals(
            listOf(1 to 0, 2 to 0, 4 to 0),
            com.bililitetv.ui.MainActivity.limitPrefetchTargets(listOf(1 to 0, 2 to 0, 1 to 0, 4 to 0, 5 to 0), 3)
        )
        assertEquals(
            emptyList<Pair<Int, Int>>(),
            com.bililitetv.ui.MainActivity.limitPrefetchTargets(listOf(1 to 0, 2 to 0), 0)
        )
    }

    @Test
    fun biliVideoApi_isDetailCacheFresh_checksTtlAndBounds() {
        assertTrue(com.bililitetv.network.BiliVideoApi.isDetailCacheFresh(1_000L, 61_000L, 60_000L))
        assertFalse(com.bililitetv.network.BiliVideoApi.isDetailCacheFresh(1_000L, 61_001L, 60_000L))
        assertFalse(com.bililitetv.network.BiliVideoApi.isDetailCacheFresh(0L, 1_000L, 60_000L))
        assertFalse(com.bililitetv.network.BiliVideoApi.isDetailCacheFresh(5_000L, 4_999L, 60_000L))
    }

    @Test
    fun biliVideoApi_coalesceInFlight_sharesConcurrentCallAndRecoversAfterError() {
        kotlinx.coroutines.runBlocking {
            val scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
            )
            val inFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<String>>()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val calls = java.util.concurrent.atomic.AtomicInteger(0)

            val first = async {
                com.bililitetv.network.BiliVideoApi.coalesceInFlight(scope, inFlight, "k1") {
                    calls.incrementAndGet()
                    gate.await()
                    "ok"
                }
            }
            val second = async {
                while (!inFlight.containsKey("k1")) {
                    kotlinx.coroutines.delay(5L)
                }
                com.bililitetv.network.BiliVideoApi.coalesceInFlight(scope, inFlight, "k1") {
                    calls.incrementAndGet()
                    "duplicate"
                }
            }
            while (!inFlight.containsKey("k1")) {
                kotlinx.coroutines.delay(5L)
            }
            gate.complete(Unit)
            assertEquals("ok", first.await())
            assertEquals("ok", second.await())
            assertEquals(1, calls.get())
            assertTrue(inFlight.isEmpty())

            var failed = false
            try {
                com.bililitetv.network.BiliVideoApi.coalesceInFlight(scope, inFlight, "k_err") {
                    throw IllegalStateException("boom")
                }
            } catch (_: IllegalStateException) {
                failed = true
            }
            assertTrue(failed)
            assertTrue(inFlight.isEmpty())
            val recovered = com.bililitetv.network.BiliVideoApi.coalesceInFlight(scope, inFlight, "k_err") {
                "recovered"
            }
            assertEquals("recovered", recovered)
        }
    }

    @Test
    fun biliLiveApi_roomMetaWaitTimeoutMs_capsWhenPlayableStreamReady() {
        assertEquals(120L, com.bililitetv.network.BiliLiveApi.roomMetaWaitTimeoutMs(hasPlayableUrls = true, hasUid = true))
        assertEquals(2_500L, com.bililitetv.network.BiliLiveApi.roomMetaWaitTimeoutMs(hasPlayableUrls = false, hasUid = true))
        assertEquals(2_500L, com.bililitetv.network.BiliLiveApi.roomMetaWaitTimeoutMs(hasPlayableUrls = true, hasUid = false))
        assertEquals(2_500L, com.bililitetv.network.BiliLiveApi.roomMetaWaitTimeoutMs(hasPlayableUrls = false, hasUid = false))
    }

    @Test
    fun searchActivity_neighborSearchTypes_wrapsAndDeduplicates() {
        val types = listOf("video", "article", "media_ft", "media_bangumi", "bili_user", "live_room")
        assertEquals(listOf("article", "live_room"), com.bililitetv.ui.SearchActivity.neighborSearchTypes("video", types))
        assertEquals(listOf("media_ft", "video"), com.bililitetv.ui.SearchActivity.neighborSearchTypes("article", types))
        assertEquals(listOf("video", "bili_user"), com.bililitetv.ui.SearchActivity.neighborSearchTypes("live_room", types))
        assertEquals(listOf("video"), com.bililitetv.ui.SearchActivity.neighborSearchTypes("article", listOf("video", "article")))
        assertEquals(emptyList<String>(), com.bililitetv.ui.SearchActivity.neighborSearchTypes("video", listOf("video")))
        assertEquals(emptyList<String>(), com.bililitetv.ui.SearchActivity.neighborSearchTypes("video", types, maxCount = 0))
    }

@Test
fun videoCardAdapter_scrollBindHelpers_formatAndDeduplicateCorrectly() {
assertTrue(com.bililitetv.ui.VideoCardAdapter.shouldTriggerNearEnd(14, 20, -1))
assertFalse(com.bililitetv.ui.VideoCardAdapter.shouldTriggerNearEnd(15, 20, 20))
assertFalse(com.bililitetv.ui.VideoCardAdapter.shouldTriggerNearEnd(10, 20, -1))
assertFalse(com.bililitetv.ui.VideoCardAdapter.shouldTriggerNearEnd(0, 0, -1))

val utc = java.util.TimeZone.getTimeZone("UTC")
assertEquals(
"影视飓风 · 2024-01-01",
com.bililitetv.ui.VideoCardAdapter.formatAuthorWithDate("影视飓风", 1_704_067_200L, utc)
)
assertEquals("影视飓风", com.bililitetv.ui.VideoCardAdapter.formatAuthorWithDate("影视飓风", 0L, utc))

assertEquals("影", com.bililitetv.ui.VideoCardAdapter.firstAvatarLetter("  影视飓风"))
assertEquals("B", com.bililitetv.ui.VideoCardAdapter.firstAvatarLetter("   "))
}

    @Test
    fun spaceActivity_spacePrefetchTargetKeys_mapsNeighborsAndPopularSort() {
        assertEquals(listOf("DYNAMICS", "VIDEOS_1"), com.bililitetv.ui.SpaceActivity.spacePrefetchTargetKeys("VIDEOS_0"))
        assertEquals(listOf("DYNAMICS", "VIDEOS_2"), com.bililitetv.ui.SpaceActivity.spacePrefetchTargetKeys("VIDEOS_1"))
        assertEquals(listOf("ARTICLES", "VIDEOS_0"), com.bililitetv.ui.SpaceActivity.spacePrefetchTargetKeys("DYNAMICS"))
        assertEquals(listOf("DYNAMICS", "VIDEOS_0"), com.bililitetv.ui.SpaceActivity.spacePrefetchTargetKeys("ARTICLES"))
    }

    @Test
    fun commentAdapter_scrollHelpers_deduplicateNearEndAndExtractInitial() {
        assertTrue(com.bililitetv.ui.CommentAdapter.shouldTriggerNearEnd(16, 20, -1))
        assertFalse(com.bililitetv.ui.CommentAdapter.shouldTriggerNearEnd(17, 20, 20))
        assertFalse(com.bililitetv.ui.CommentAdapter.shouldTriggerNearEnd(15, 20, -1))
        assertFalse(com.bililitetv.ui.CommentAdapter.shouldTriggerNearEnd(0, 0, -1))
        assertEquals("A", com.bililitetv.ui.CommentAdapter.firstAuthorInitial("  alice"))
        assertEquals("U", com.bililitetv.ui.CommentAdapter.firstAuthorInitial("   "))
    }
}
