package keiyoushi.source

import eu.kanade.tachiyomi.source.SourceTracker
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.toCore
import eu.kanade.tachiyomi.source.model.SChapter as LibSChapter
import eu.kanade.tachiyomi.source.model.SManga as LibSManga

/** [SourceTracker] on the core models, for [KeiSource] sources. */
interface KeiSourceTracker : SourceTracker {

    suspend fun onChaptersRead(manga: SManga, changedChapters: List<SChapter>, allChapters: List<SChapter>, categories: List<String>) = Unit

    suspend fun onChaptersUnread(manga: SManga, changedChapters: List<SChapter>, allChapters: List<SChapter>, categories: List<String>) = Unit

    suspend fun onFavorited(manga: SManga, categories: List<String>) = Unit

    suspend fun onUnfavorited(manga: SManga, categories: List<String>) = Unit

    override suspend fun onChaptersRead(manga: LibSManga, changedChapters: List<LibSChapter>, allChapters: List<LibSChapter>, categories: List<String>) =
        onChaptersRead(manga.toCore(), changedChapters.map { it.toCore() }, allChapters.map { it.toCore() }, categories)

    override suspend fun onChaptersUnread(manga: LibSManga, changedChapters: List<LibSChapter>, allChapters: List<LibSChapter>, categories: List<String>) =
        onChaptersUnread(manga.toCore(), changedChapters.map { it.toCore() }, allChapters.map { it.toCore() }, categories)

    override suspend fun onFavorited(manga: LibSManga, categories: List<String>) = onFavorited(manga.toCore(), categories)

    override suspend fun onUnfavorited(manga: LibSManga, categories: List<String>) = onUnfavorited(manga.toCore(), categories)
}
