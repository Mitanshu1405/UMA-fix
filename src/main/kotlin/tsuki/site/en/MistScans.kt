package tsuki.site.en

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.parsers.KeyoApp
import tsuki.util.generateUid
import tsuki.util.parseHtml
import tsuki.util.parseJson

@MangaSourceParser("MISTSCANS", "Mist Scans", "en")
internal class MistScans(context: MangaLoaderContext) :
    KeyoApp(context, MangaParserSource.MISTSCANS, "mistscans.to", pageSize = 20) {

    // Same HTTP client as the app, used so the chapter request can carry htmx headers.
    private val chapterHttp = context.httpClient

    override val descriptionSelector: String = "#series-desc"

    // Popular list and search both use the site's own search endpoint, which returns
    // { "html": "<a class=\"group\" ...>...", "has_more": true/false } and pages with offset.
    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }
        val hasOtherFilters = filter.tags.isNotEmpty() || filter.states.isNotEmpty() || filter.types.isNotEmpty()
        if (!hasOtherFilters) {
            if (query != null) return searchPage(page, query, null)
            if (order == SortOrder.POPULARITY) return searchPage(page, null, "popular")
        }
        return super.getListPage(page, order, filter)
    }

    private val ajaxHeaders: Headers
        get() = Headers.Builder()
            .add("Accept", "application/json")
            .add("Referer", baseUrl)
            .add("X-Requested-With", "XMLHttpRequest")
            .add("HX-Request", "true")
            .build()

    private suspend fun searchPage(page: Int, query: String?, sort: String?): List<Manga> {
        val url = "$baseUrl/".toHttpUrl().newBuilder()
            .addQueryParameter("_ajax", "search")
            .apply {
                query?.let { addQueryParameter("q", it) }
                sort?.let { addQueryParameter("sort", it) }
            }
            .addQueryParameter("offset", ((page - 1) * 20).toString())
            .build()
        val json = webClient.httpGet(url.toString(), ajaxHeaders).parseJson()
        val html = json.optString("html")
        return Jsoup.parse(html, baseUrl).select("a.group[href]").map { cardToManga(it) }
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

    // Chapters come from a JSON response. The chapter list is HTML inside the "rows_html" field.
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
        var lastBody = ""
        for (part in 0 until 50) {
            val url = "$baseUrl/?_chapters_html=1&series_uid=$uid&series_slug=$slug&part=$part"
            val body = fetchChapterBody(url, "$baseUrl/$slug")
            lastBody = body
            // Some series return JSON with the chapter list in "rows_html".
            // Others return an HTML page, so parse that page directly.
            val doc = if (body.trimStart().startsWith("{")) {
                val rows = JSONObject(body).optString("rows_html")
                if (rows.isBlank()) break
                Jsoup.parse(rows, baseUrl)
            } else {
                Jsoup.parse(body, baseUrl)
            }
            val links = doc.select("a[href*=\"$slug-chapter-\"]")
            var added = false
            for (link in links) {
                val href = link.attr("abs:href")
                if (href.isEmpty() || href in found) continue
                val number = CHAPTER_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                val label = link.attr("data-ch-label")
                    .ifEmpty { "Chapter ${number.toString().removeSuffix(".0")}" }
                val uploadDate = (link.attr("data-ch-date").toLongOrNull() ?: 0L) * 1000L
                found[href] = MangaChapter(
                    id = generateUid(href),
                    title = label,
                    number = number,
                    volume = 0,
                    url = href,
                    scanlator = null,
                    uploadDate = uploadDate,
                    branch = null,
                    source = source,
                )
                added = true
            }
            if (!added) break
        }
        if (found.isEmpty()) {
            throw IllegalStateException(
                "No chapter links found. Response starts: " + lastBody.take(300).replace('\n', ' ')
            )
        }
        return found.values.sortedBy { it.number }
    }

    // The site's own page sends htmx headers with this request. Without them the server
    // can return the full HTML page instead of the chapter JSON.
    private suspend fun fetchChapterBody(url: String, referer: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("HX-Request", "true")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "*/*")
            .header("Referer", referer)
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Site", "same-origin")
            .build()
        chapterHttp.newCall(request).execute().use { it.body?.string().orEmpty() }
    }

    // Chapter pages are listed in the JSON block <script id="chapter-offline-data">, under "pages".
    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet(chapter.url).parseHtml()
        val json = doc.selectFirst("script#chapter-offline-data")?.data()
        val pages = json?.let { JSONObject(it).optJSONArray("pages") }
        if (pages == null || pages.length() == 0) return super.getPages(chapter)
        return List(pages.length()) { index ->
            MangaPage(
                id = generateUid("${chapter.id}-$index"),
                url = pages.getString(index),
                preview = null,
                source = source,
            )
        }
    }

    private companion object {
        val CHAPTER_NUMBER_REGEX = Regex("""-chapter-(\d+(?:\.\d+)?)/?$""")
    }
}
