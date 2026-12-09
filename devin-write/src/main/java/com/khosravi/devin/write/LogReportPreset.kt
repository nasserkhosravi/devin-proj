package com.khosravi.devin.write

/** A fixed export preset. An empty whitelist exports all tags and the index. */
data class LogReportPreset(
    val tagWhitelist: Set<String> = emptySet(),
    val upToDays: Int? = null,
) {
    init {
        require(upToDays == null || upToDays > 0) { "upToDays must be positive" }
    }
}
