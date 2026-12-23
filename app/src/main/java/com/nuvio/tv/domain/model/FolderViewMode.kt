package com.nuvio.tv.domain.model

enum class FolderViewMode {
    TABBED_GRID,
    ROWS,
    FOLLOW_LAYOUT;

    companion object {
        fun fromString(value: String?): FolderViewMode = when (value?.lowercase()) {
            "rows" -> ROWS
            // A grid only where it was asked for. A collection that said nothing became a grid here, while
            // the dashboard showed "Rows, like Home" for the same collection.
            "tabbed_grid" -> TABBED_GRID
            else -> FOLLOW_LAYOUT
        }
    }
}
