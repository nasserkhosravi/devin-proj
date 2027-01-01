package com.khosravi.devin.write

enum class LogReportFormat {
    JSON,
    JSONL,
}

/** A fixed export preset. An empty whitelist exports all tags (and the index when separated). */
data class LogReportPreset(
    val tagWhitelist: Set<String> = emptySet(),
    val upToDays: Int? = null,
    val format: LogReportFormat = LogReportFormat.JSONL,
    val separateTagFiles: Boolean = false,
) {
    init {
        require(upToDays == null || upToDays > 0) { "upToDays must be positive" }
    }
}
