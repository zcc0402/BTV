package com.bililitetv.util

import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.widget.TextView
import coil.Coil
import coil.request.ImageRequest

/**
 * Renders Bilibili inline comment emotes (e.g., [doge], [打call]) as crisp ImageSpans
 * inside a TextView using an in-memory LRU drawable cache plus Coil fallback,
 * guarded against RecyclerView recycling.
 */
object CommentEmoteRenderer {

    internal const val MAX_EMOTE_CACHE_SIZE = 64

    internal data class EmoteMatch(val start: Int, val end: Int, val url: String)

    private val emoteCache = object : LinkedHashMap<String, Drawable>(MAX_EMOTE_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Drawable>?): Boolean =
            size > MAX_EMOTE_CACHE_SIZE
    }

    @Synchronized
    private fun getCachedDrawable(key: String): Drawable? = emoteCache[key]

    @Synchronized
    private fun putCachedDrawable(key: String, drawable: Drawable) {
        emoteCache[key] = drawable
    }

    internal fun findEmoteMatches(text: String, emotes: Map<String, String>): List<EmoteMatch> {
        if (emotes.isEmpty() || !text.contains('[')) return emptyList()
        val matches = ArrayList<EmoteMatch>()
        for ((token, url) in emotes) {
            if (token.isBlank() || url.isBlank()) continue
            var start = text.indexOf(token)
            while (start >= 0) {
                matches.add(EmoteMatch(start, start + token.length, url))
                start = text.indexOf(token, start + token.length)
            }
        }
        return matches
    }

    fun bind(textView: TextView, text: String, emotes: Map<String, String>, tagId: Long) {
        textView.tag = tagId
        val matches = findEmoteMatches(text, emotes)
        if (matches.isEmpty()) {
            textView.text = text
            return
        }

        val iconSize = (textView.textSize * 1.32f).toInt().coerceAtLeast(24)
        val ssb = SpannableStringBuilder(text)
        val missingUrls = LinkedHashSet<String>()

        for (match in matches) {
            val cached = getCachedDrawable("${match.url}|$iconSize")
            if (cached != null) {
                val drawable = cached.constantState?.newDrawable()?.mutate() ?: cached
                drawable.setBounds(0, 0, iconSize, iconSize)
                ssb.setSpan(
                    ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM),
                    match.start,
                    match.end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else {
                missingUrls.add(match.url)
            }
        }

        textView.text = ssb
        if (missingUrls.isEmpty()) return

        val appContext = textView.context.applicationContext
        val imageLoader = Coil.imageLoader(appContext)
        val textRef = java.lang.ref.WeakReference(textView)

        for (url in missingUrls) {
            val cacheKey = "$url|$iconSize"
            val req = ImageRequest.Builder(appContext)
                .data(url)
                .size(iconSize, iconSize)
                .target { drawable ->
                    putCachedDrawable(cacheKey, drawable)
                    val tv = textRef.get() ?: return@target
                    if (tv.tag != tagId || !tv.isAttachedToWindow) return@target
                    drawable.setBounds(0, 0, iconSize, iconSize)
                    val cur = SpannableStringBuilder(tv.text)
                    var changed = false
                    for (m in matches) {
                        if (m.url == url && m.end <= cur.length) {
                            cur.setSpan(
                                ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM),
                                m.start,
                                m.end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                            changed = true
                        }
                    }
                    if (changed) tv.text = cur
                }
                .build()
            imageLoader.enqueue(req)
        }
    }
}
