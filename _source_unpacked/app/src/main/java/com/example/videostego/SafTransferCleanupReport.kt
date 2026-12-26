package com.example.videostego

/** Truthful summary of rollback attempts for outputs owned by one SAF transfer task. */
internal data class SafTransferCleanupReport(
    val inspected: Int,
    val deleted: Int,
    val failed: Int
) {
    data class Outcome(val label: String, val confirmedDeleted: Boolean)

    companion object {
        val EMPTY = SafTransferCleanupReport(0, 0, 0)

        fun from(outcomes: List<Outcome>): SafTransferCleanupReport = SafTransferCleanupReport(
            inspected = outcomes.size,
            deleted = outcomes.count { it.confirmedDeleted },
            failed = outcomes.count { !it.confirmedDeleted }
        )
    }
}
