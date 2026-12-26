package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SafTransferTraversalBudgetTest {
    @Test
    fun acceptsRootAndMaximumDepth() {
        val budget = SafTransferTraversalBudget(maxDepth = 3, maxNodes = 4)
        budget.visit(0)
        budget.visit(1)
        budget.visit(2)
        budget.visit(3)
        assertEquals(4, budget.visitedNodes)
    }

    @Test
    fun rejectsNodeBeyondMaximumDepth() {
        val budget = SafTransferTraversalBudget(maxDepth = 2, maxNodes = 10)
        assertThrows(IllegalStateException::class.java) { budget.visit(3) }
        assertEquals(0, budget.visitedNodes)
    }

    @Test
    fun rejectsEveryNodeAfterSharedBudgetIsExhausted() {
        val budget = SafTransferTraversalBudget(maxDepth = 10, maxNodes = 2)
        budget.visit(0)
        budget.visit(1)
        assertThrows(IllegalStateException::class.java) { budget.visit(1) }
        assertEquals(2, budget.visitedNodes)
    }


    @Test
    fun reservesFrontierNodesBeforeTheyAreQueued() {
        val budget = SafTransferTraversalBudget(maxDepth = 4, maxNodes = 3)
        budget.reserve(0) // root
        budget.reserve(1) // first child
        budget.reserve(1) // second child
        assertThrows(IllegalStateException::class.java) {
            budget.reserve(1) // reject before caller can enqueue an unbounded fourth child
        }
        assertEquals(3, budget.visitedNodes)
    }

    @Test
    fun resetAllowsNextIndependentTraversal() {
        val budget = SafTransferTraversalBudget(maxDepth = 1, maxNodes = 1)
        budget.visit(0)
        budget.reset()
        budget.visit(0)
        assertEquals(1, budget.visitedNodes)
    }
}
