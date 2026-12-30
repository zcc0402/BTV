package com.bililitetv.ui

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * TV-optimized GridLayoutManager:
 * 1. Keeps the focused row comfortably centered with a snappy 140ms TV scroll instead of sluggish default scrolling.
 * 2. Prevents D-pad focus escape on incomplete last rows, rapid scrolling, and (optionally) horizontal edges.
 */
class TvGridLayoutManager(
    context: Context,
    spanCount: Int,
    private val trapHorizontalEdges: Boolean = false
) : GridLayoutManager(context, spanCount) {

    companion object {
        private val SCROLL_INTERPOLATOR = DecelerateInterpolator(1.6f)
    }

    init {
        isItemPrefetchEnabled = true
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        val count = itemCount
        if (count <= 0) return super.onInterceptFocusSearch(focused, direction)
        val itemRoot = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
        val pos = getPosition(itemRoot)
        if (pos == RecyclerView.NO_POSITION) return super.onInterceptFocusSearch(focused, direction)

        val span = spanCount.coerceAtLeast(1)
        val col = pos % span

        when (direction) {
            View.FOCUS_LEFT -> {
                if (trapHorizontalEdges && col == 0) return focused
            }
            View.FOCUS_RIGHT -> {
                if (trapHorizontalEdges && (col == span - 1 || pos == count - 1)) return focused
            }
            View.FOCUS_UP -> {
                if (pos >= span) {
                    val targetPos = pos - span
                    val targetView = findViewByPosition(targetPos)
                    if (targetView != null) {
                        return targetView
                    }
                    scrollToPosition(targetPos)
                    return focused
                }
            }
            View.FOCUS_DOWN -> {
                val lastRowStart = ((count - 1) / span) * span
                if (pos >= lastRowStart) {
                    return focused
                }
                val targetPos = (pos + span).coerceAtMost(count - 1)
                val targetView = findViewByPosition(targetPos)
                if (targetView != null) {
                    return targetView
                }
                scrollToPosition(targetPos)
                return focused
            }
        }
        return super.onInterceptFocusSearch(focused, direction)
    }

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
        if (kotlin.math.abs(dy) <= 16) return false
        if (!parent.canScrollVertically(if (dy > 0) 1 else -1)) return false

        if (immediate || kotlin.math.abs(dy) > parent.height) {
            parent.scrollBy(0, dy)
        } else {
            parent.smoothScrollBy(0, dy, SCROLL_INTERPOLATOR, 140)
        }
        return true
    }
}
