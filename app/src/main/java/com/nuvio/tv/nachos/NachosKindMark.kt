package com.nuvio.tv.nachos

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.AddonCatalogCollectionSource
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.CollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TraktCollectionSource

/** What a list holds, by the kind of its titles (never by its name): "movie", "series", or null when not said. */
fun nachosKindOf(source: CollectionSource): String? = when (source) {
    is AddonCatalogCollectionSource -> source.type.lowercase().takeIf { it == "movie" || it == "series" }
    is TmdbCollectionSource -> if (source.mediaType == TmdbCollectionMediaType.TV) "series" else "movie"
    is TraktCollectionSource -> if (source.mediaType == TmdbCollectionMediaType.TV) "series" else "movie"
}

/** The one kind a card opens, with the cards inside it; null when it opens both (or doesn't say). */
fun nachosKindOf(folder: CollectionFolder): String? {
    val kinds = nachosKindsOf(folder)
    return kinds.singleOrNull()
}

private fun nachosKindsOf(folder: CollectionFolder): Set<String?> =
    folder.sources.mapTo(mutableSetOf(), ::nachosKindOf).also { all -> folder.folders.forEach { all += nachosKindsOf(it) } }

/** "Movies" / "Shows" in the corner of a collection's card: two cards can have the same name. */
@Composable
fun BoxScope.NachosKindMark(kind: String?) {
    val word = when (kind) {
        "movie" -> R.string.nachos_tab_movies
        "series" -> R.string.nachos_tab_shows
        else -> return
    }
    Box(
        Modifier
            .align(Alignment.TopStart)
            .padding(8.dp)
            .background(Color(0xB30A1020), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(stringResource(word), fontSize = 10.sp, lineHeight = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
    }
}
