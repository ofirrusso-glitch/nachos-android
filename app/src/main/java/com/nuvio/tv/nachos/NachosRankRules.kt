package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.AddonCatalogCollectionSource
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.CollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TraktCollectionSource

/** The place (1 to 10) of a title in a row marked as a Top 10; null anywhere else. */
fun nachosRank(ranked: Boolean, index: Int): Int? = if (ranked && index in 0..9) index + 1 else null

/**
 * Is this list of a card a Top 10? The list's own mark decides, then the card's. A list made before
 * there was a mark is one when it's set to exactly ten titles or to an official weekly chart. Its
 * name never matters.
 */
fun nachosIsRanked(source: CollectionSource?, folder: CollectionFolder?): Boolean {
    val own = when (source) {
        is TmdbCollectionSource -> source.ranked
        is AddonCatalogCollectionSource -> source.ranked
        is TraktCollectionSource -> source.ranked
        null -> return false
    }
    return own ?: folder?.ranked ?: ((source as? TmdbCollectionSource)?.let { it.limit == 10 || it.top != null } ?: false)
}

/** The card with this id, wherever it is among [folders]. */
fun nachosFindFolder(folders: List<CollectionFolder>, id: String): CollectionFolder? {
    for (f in folders) {
        if (f.id == id) return f
        nachosFindFolder(f.folders, id)?.let { return it }
    }
    return null
}
