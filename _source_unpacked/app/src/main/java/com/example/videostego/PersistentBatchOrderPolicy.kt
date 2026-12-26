package com.example.videostego

/**
 * Keeps asynchronous task observations aligned with the caller's original request order.
 * LiveData/WorkManager result collections are not used as an implicit source-index contract.
 */
internal object PersistentBatchOrderPolicy {
    fun <K, V> ordered(
        requestedKeys: List<K>,
        availableValues: Collection<V>,
        keyOf: (V) -> K
    ): List<V?> {
        if (requestedKeys.isEmpty()) return emptyList()
        val byKey = HashMap<K, V>(availableValues.size)
        availableValues.forEach { value -> byKey[keyOf(value)] = value }
        return requestedKeys.map(byKey::get)
    }
}
