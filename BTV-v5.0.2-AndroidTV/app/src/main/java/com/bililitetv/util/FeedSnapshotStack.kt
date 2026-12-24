package com.bililitetv.util

/**
 * Bounded undo stack for backtracking recommendation feeds to prior refreshes.
 */
class FeedSnapshotStack<T>(private val maxDepth: Int = 10) {

    private val stack = ArrayDeque<List<T>>()

    val size: Int
        get() = stack.size

    fun isEmpty(): Boolean = stack.isEmpty()

    fun push(snapshot: List<T>) {
        if (snapshot.isEmpty()) return
        if (stack.size >= maxDepth) stack.removeFirst()
        stack.addLast(snapshot.toList())
    }

    fun pop(): List<T>? = if (stack.isEmpty()) null else stack.removeLast()

    fun clear() = stack.clear()
}
