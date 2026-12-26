package com.bililitetv.util

/**
 * Pure boundary-detection helper for TV D-pad horizontal navigation inside a tab.
 * Returns -1 when pressing Left at the left boundary, +1 when pressing Right at
 * the right boundary (or last item), and 0 when normal intra-list navigation applies.
 */
object TabBoundaryHelper {

    fun gridBoundaryDelta(
        isLeft: Boolean,
        isRight: Boolean,
        position: Int,
        itemCount: Int,
        spanCount: Int
    ): Int {
        if (position < 0 || itemCount <= 0 || spanCount <= 0) return 0
        val col = position % spanCount
        if (isLeft && col == 0) return -1
        if (isRight && (col == spanCount - 1 || position == itemCount - 1)) return 1
        return 0
    }

    fun linearBoundaryDelta(
        isLeft: Boolean,
        isRight: Boolean,
        position: Int,
        itemCount: Int
    ): Int {
        if (position < 0 || itemCount <= 0) return 0
        if (isLeft && position == 0) return -1
        if (isRight && position == itemCount - 1) return 1
        return 0
    }
}
