package com.bililitetv.util

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.widget.TextView
import coil.Coil
import coil.request.ImageRequest

/**
 * Renders Bilibili inline comment emotes (e.g., [doge], [打call]) as crisp ImageSpans
 * inside a TextView using Coil's memory/disk cache, guarded against RecyclerView recycling.
 */
object CommentEmoteRenderer {

    fun bind(textView: TextView, text: String, emotes: Map<String, String>, tagId: Long) {
        textView.tag = tagId
        if (emotes.isEmpty() || !text.contains('[')) {
            textView.text = text
            return
        }

        val matches = mutableListOf<Triple<Int, Int, String>>()
        for ((token, url) in emotes) {
            if (token.isBlank() || url.isBlank()) continue
            var start = text.indexOf(token)
            while (start >= 0) {
                matches.add(Triple(start, start + token.length, url))
                start = text.indexOf(token, start + token.length)
            }
        }
        if (matches.isEmpty()) {
            textView.text = text
            return
        }

        val ssb = SpannableStringBuilder(text)
        textView.text = ssb

        val iconSize = (textView.textSize * 1.32f).toInt().coerceAtLeast(24)
        val appContext = textView.context.applicationContext
        val imageLoader = Coil.imageLoader(appContext)
        val textRef = java.lang.ref.WeakReference(textView)
        val uniqueUrls = matches.map { it.third }.distinct()

        for (url in uniqueUrls) {
            val req = ImageRequest.Builder(appContext)
                .data(url)
                .size(iconSize, iconSize)
                .target { drawable ->
                    val tv = textRef.get() ?: return@target
                    if (tv.tag != tagId || !tv.isAttachedToWindow) return@target
                    drawable.setBounds(0, 0, iconSize, iconSize)
                    val cur = SpannableStringBuilder(tv.text)
                    var changed = false
                    for ((s, e, mUrl) in matches) {
                        if (mUrl == url && e <= cur.length) {
                            cur.setSpan(
                                ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM),
                                s,
                                e,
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
