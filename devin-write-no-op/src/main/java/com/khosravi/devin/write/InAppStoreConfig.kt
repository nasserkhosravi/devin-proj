package com.khosravi.devin.write

/**
 * Enables client-owned storage with a one-day retention period by default.
 * A null [maxLogCount] leaves the count unrestricted.
 */
data class InAppStoreConfig(
    val mirrorToPresenter: Boolean = true,
    val maxAgeDays: Int = 1,
    val maxLogCount: Int? = null,
) {
    init {
        require(maxAgeDays > 0) { "maxAgeDays must be positive" }
        require(maxLogCount == null || maxLogCount > 0) { "maxLogCount must be positive" }
    }
}
