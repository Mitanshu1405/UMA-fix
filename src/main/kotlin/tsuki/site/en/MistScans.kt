package tsuki.site.en

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaParserSource
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.parsers.KeyoApp
import tsuki.util.generateUid
import tsuki.util.parseHtml

@MangaSourceParser("MISTSCANS", "Mist Scans", "en")
internal class MistScans(context: MangaLoaderContext) :
    KeyoApp(context, MangaParserSource.MISTSCANS, "mistscans.org", pageSize = 20) {

    override fun popularMangaSelector(): String = ".series-slider-track > a"

    override fun searchMangaSelector(): String = "#series-grid > a"

    override fun popularMangaFromElement(element: Element): Manga = cardToManga(element)

    override fun searchMangaFromElement(element: Element): Manga = cardToManga(element)

    override fun Element.matchesQuery(query: String): Boolean =
        (selectFirst("h2, h3")?.text() ?: text()).contains(query, ignoreCase = true)

    override val descriptionSelector: String = "#series-desc"

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.takeIf { it.isNotBlank() }
        if (query != null && page == 1 && filter.tags.isEmpty() && filter.states.isEmpty() && filter.types.isEmpty()) {
            val url = "$baseUrl/".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .build()
                .toString()
            return webClient.httpGet(url).parseHtml()
                .select(searchMangaSelector())
                .map { searchMangaFromElement(it) }
        }
        return super.getListPage(page, order, filter)
    }

    private fun cardToManga(element: Element): Manga {
        val url = element.attr("abs:href")
        val title = element.selectFirst("h2, h3")?.text()?.trim().orEmpty()
        val cover = element.selectFirst("img")?.let { img ->
            img.absUrl("data-src").ifEmpty { img.absUrl("src") }
        }.orEmpty()
        return Manga(
            id = generateUid(url),
            title = title,
            altTitles = emptySet(),
            url = url,
            publicUrl = url,
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            largeCoverUrl = null,
            description = null,
            source = source,
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val details = super.getDetails(manga)
        val doc = webClient.httpGet(manga.publicUrl).parseHtml()
        val list = doc.selectFirst("#chapters-list") ?: return details
        val uid = list.attr("data-series-uid")
        val slug = list.attr("data-series-slug").ifEmpty {
            manga.publicUrl.toHttpUrl().pathSegments.firstOrNull().orEmpty()
        }
        if (uid.isEmpty() || slug.isEmpty()) return details
        return details.copy(chapters = fetchChapters(uid, slug))
    }

    private suspend fun fetchChapters(uid: String, slug: String): List<MangaChapter> {
        val found = LinkedHashMap<String, MangaChapter>()
        for (part in 0 until 50) {
            val url = "$baseUrl/$slug?_chapters_html=1&series_uid=$uid&series_slug=$slug&part=$part"
            val links = webClient.httpGet(url).parseHtml()
                .select("a[href*=\"$slug-chapter-\"]")
            var added = false
            for (link in links) {
                val href = link.attr("abs:href")
                if (href.isEmpty() || href in found) continue
                val number = CHAPTER_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                val label = link.text().trim().ifEmpty { "Chapter ${number.toString().removeSuffix(".0")}" }
                found[href] = MangaChapter(
                    id = generateUid(href),
                    title = label,
                    number = number,
                    volume = 0,
                    url = href,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source,
                )
                added = true
            }
            if (!added) break
        }
        return found.values.sortedBy { it.number }
    }

    private companion object {
        val CHAPTER_NUMBER_REGEX = Regex("""-chapter-(\d+(?:\.\d+)?)/?$""")
    }
}
