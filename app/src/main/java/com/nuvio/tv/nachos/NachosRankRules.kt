package com.nuvio.tv.nachos

/**
 * The place of a title in a Top 10 (collection rows whose key has "_top10") or a Top 100 (Home's
 * "Top 100 today" rows): 1-based, or null for any other row.
 */
fun nachosRank(rowKey: String, index: Int): Int? = when {
    index < 0 -> null
    rowKey.contains("_top10") && index < 10 -> index + 1
    (rowKey.contains("top100_movies") || rowKey.contains("top100_series")) && index < 100 -> index + 1
    else -> null
}
