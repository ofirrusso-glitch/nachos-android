package com.nuvio.tv.nachos

/**
 * The place of a title in a Top 10 (collection rows whose key has "_top10"): 1-based, or null
 * for any other row. Longer lists (Home's "Top 100 today") have no numbers.
 */
fun nachosRank(rowKey: String, index: Int): Int? = when {
    index < 0 -> null
    rowKey.contains("_top10") && !rowKey.contains("_top100") && index < 10 -> index + 1
    else -> null
}
