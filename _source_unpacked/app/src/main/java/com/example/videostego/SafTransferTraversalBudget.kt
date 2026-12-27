package com.example.videostego

/** Shared depth/node guard for SAF and local-tree preflight plus transfer traversal. */
internal class SafTransferTraversalBudget(
    private val maxDepth: Int = DEFAULT_MAX_DEPTH,
    private val maxNodes: Int = DEFAULT_MAX_NODES
) {
    var visitedNodes: Int = 0
        private set

    init {
        require(maxDepth >= 0) { "maxDepth must not be negative" }
        require(maxNodes > 0) { "maxNodes must be positive" }
    }

    /** Reserve a node before adding it to a traversal frontier or processing it. */
    fun reserve(depth: Int) {
        if (depth < 0 || depth > maxDepth) {
            throw IllegalStateException("文件树目录层级超过安全限制（$maxDepth 层）")
        }
        if (visitedNodes >= maxNodes) {
            throw IllegalStateException("文件树节点数量超过安全限制（$maxNodes 项）")
        }
        visitedNodes++
    }

    /** Compatibility name for depth-first transfer walkers that process nodes immediately. */
    fun visit(depth: Int) = reserve(depth)

    fun reset() {
        visitedNodes = 0
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 128
        const val DEFAULT_MAX_NODES = 100_000
    }
}
