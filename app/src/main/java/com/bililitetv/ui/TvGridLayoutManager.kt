package com.bililitetv.ui

import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * TV-optimized GridLayoutManager that keeps the focused row comfortably centered
 * inside the viewport when navigating with D-pad, while skipping redundant scrolls
 * at the top/bottom edges.
 */
class TvGridLayoutManager(
    context: Context,
    spanCount: Int
) : GridLayoutManager(context, spanCount) {

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean
    ): Boolean {
        val parentCenterY = parent.paddingTop + (parent.height - parent.paddingTop - parent.paddingBottom) / 2
        val childCenterY = child.top + child.height / 2
        val dy = childCenterY - parentCenterY
        if (kotlin.math.abs(dy) <= 12) return false
        // Skip useless smoothScroll calls when already at the top or bottom scroll boundary.
        if (!parent.canScrollVertically(if (dy > 0) 1 else -1)) return false

        if (immediate) {
            parent.scrollBy(0, dy)
        } else {
            parent.smoothScrollBy(0, dy)
        }
        return true
    }
}
