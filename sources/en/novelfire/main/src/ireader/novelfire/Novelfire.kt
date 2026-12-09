package ireader.novelfire

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import ireader.core.http.forceRefresh
import ireader.core.log.Log
import ireader.core.source.Dependencies
import ireader.core.source.SourceFactory
import ireader.core.source.asJsoup
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.Command
import ireader.core.source.model.CommandList
import ireader.core.source.model.Filter
import ireader.core.source.model.FilterList
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.Page
import ireader.core.source.model.Text
import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Element
import kotlinx.coroutines.delay
import tachiyomix.annotations.Extension
import tachiyomix.annotations.AutoSourceId

internal const val NOVELFIRE_POPULAR_ENDPOINT =
    "/search-adv?ctgcon=and&totalchapter=0&ratcon=min&rating=0&status=-1&sort=rank-top&page={page}"
internal const val NOVELFIRE_LATEST_ENDPOINT =
    "/search-adv?ctgcon=and&totalchapter=0&ratcon=min&rating=0&status=-1&sort=date&tagcon=and&page={page}"
internal const val NOVELFIRE_SEARCH_ENDPOINT = "/search?keyword={query}&page={page}"

internal const val NOVELFIRE_CHAPTERS_PER_PAGE = 100
internal const val NOVELFIRE_MAX_ATTEMPTS = 4
internal const val NOVELFIRE_DEFAULT_RETRY_MS = 10_000L
internal const val NOVELFIRE_MAX_RETRY_MS = 30_000L
internal const val NOVELFIRE_PAGE_DELAY_MS = 300L

// Novel Fire renders real cover URLs in `src`. It only uses `data-src` for
// the lazy footer logo, so reading `data-src` left every cover blank.
internal const val NOVELFIRE_COVER_SELECTOR = ".novel-cover img"
internal const val NOVELFIRE_COVER_ATT = "src"
internal const val NOVELFIRE_DETAIL_COVER_SELECTOR = ".cover > img"
internal const val NOVELFIRE_DETAIL_COVER_ATT = "src"

// Cover images are static files behind the same Cloudflare edge. Coil fetches
// them with a raw OkHttp call that ignores Ktor's browser plugins, so without
// these headers the request looks like a bot and the image never loads.
internal const val NOVELFIRE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.6478.71 Mobile Safari/537.36"
internal const val NOVELFIRE_COVER_ACCEPT =
    "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"

// The site lazy-loads covers: raw HTML has a 1x1 gif in `src` and the real
// image in `data-src`. Browser-rendered HTML swaps it into `src`, so read the
// first real URL instead of trusting one attribute.
internal fun novelfireRealCoverUrl(container: Element): String? {
    val image = container.selectFirst("img") ?: return null
    return listOf("data-src", "data-lazy-src", "data-original", "src")
        .asSequence()
        .map { image.attr(it).trim() }
        .firstOrNull { it.isNotBlank() && !it.startsWith("data:", ignoreCase = true) }
}

internal fun novelfireChapterPages(totalChapters: Int): Int =
    (totalChapters + NOVELFIRE_CHAPTERS_PER_PAGE - 1) / NOVELFIRE_CHAPTERS_PER_PAGE

internal fun novelfireChapterPageUrl(baseUrl: String, novelPath: String, page: Int): String =
    "${baseUrl.trimEnd('/')}/${novelPath.trim('/')}/chapters?page=$page"

internal fun novelfireChapterPageUrls(baseUrl: String, novelPath: String, totalChapters: Int): List<String> =
    (novelfireChapterPages(totalChapters) downTo 1).map { page ->
        novelfireChapterPageUrl(baseUrl, novelPath, page)
    }

internal fun novelfireRetryDelayMs(retryAfter: String?, defaultMs: Long, maxMs: Long): Long {
    val seconds = retryAfter?.trim()?.toLongOrNull()
    return (seconds?.times(1_000L) ?: defaultMs).coerceIn(1_000L, maxMs)
}

/**
 * Reads the total chapter count from a novel detail page.
 * Returns 0 when the counter is missing, which callers treat as "discover by pagination".
 */
internal fun parseNovelfireChapterCount(html: String): Int =
    Ksoup.parse(html)
        .selectFirst(".header-stats .icon-book-open")
        ?.parent()
        ?.text()
        ?.replace("[^\\d]".toRegex(), "")
        ?.toIntOrNull() ?: 0

/**
 * Finds the highest chapter-list page from a chapter listing page. Uses the
 * pagination links first, then the chapter number input as a fallback.
 */
internal fun novelfireLastPage(html: String): Int {
    val doc = Ksoup.parse(html)
    val paginationPages = doc.select(".pagination a[href]")
        .mapNotNull { link ->
            Regex("[?&]page=(\\d+)").find(link.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
        }
        .maxOrNull() ?: 0
    val chapterInput = doc.selectFirst("#gotochapno")?.attr("max")?.toIntOrNull() ?: 0
    return maxOf(paginationPages, novelfireChapterPages(chapterInput), 1)
}

/**
 * NovelFire is behind a Cloudflare managed challenge that returns a 403 page
 * with no novel markup. Plain Ktor requests cannot solve it, so callers use
 * this to decide whether to retry through the browser engine.
 */
internal fun isNovelfireChallenge(html: String): Boolean {
    val lower = html.lowercase()
    return lower.contains("cf-challenge") ||
        lower.contains("challenges.cloudflare.com") ||
        lower.contains("_cf_chl_opt") ||
        lower.contains("<title>just a moment") ||
        lower.contains("attention required")
}

internal fun parseNovelfireChapters(html: String, baseUrl: String): List<ChapterInfo> =
    Ksoup.parse(html).select(".chapter-list li").mapNotNull { element ->
        val link = element.selectFirst("a") ?: return@mapNotNull null
        val href = link.attr("href").takeIf { it.isNotBlank() && it != "#" } ?: return@mapNotNull null
        val name = link.attr("title").takeIf { it.isNotBlank() } ?: "No Title Found"
        val key = when {
            href.startsWith("http", ignoreCase = true) -> href
            href.startsWith("/") -> "$baseUrl$href"
            else -> "$baseUrl/$href"
        }
        ChapterInfo(name = name, key = key)
    }

/**
 * 🔥 NovelFire Source - Declarative with SourceFactory
 *
 * Uses @AutoSourceId for automatic ID generation.
 * Uses SourceFactory's declarative fetchers for minimal boilerplate.
 */
@Extension
@AutoSourceId(seed = "Novel Fire")
abstract class Novelfire(private val deps: Dependencies) : SourceFactory(deps = deps) {

    // ═══════════════════════════════════════════════════════════════
    // 📋 BASIC SOURCE INFO
    // ═══════════════════════════════════════════════════════════════
    override val lang: String get() = "en"
    override val baseUrl: String get() = "https://novelfire.net"
    override val id: Long get() = 7165539527173321330L
    override val name: String get() = "Novel Fire"

    // ═══════════════════════════════════════════════════════════════
    // 🌐 NETWORK
    // ═══════════════════════════════════════════════════════════════

    /**
     * Use the plain client and drive the WebView ourselves. The app's
     * CloudflareInterceptor only treats a challenge as solved when it sees a
     * new cf_clearance cookie. Novel Fire can render the page without setting
     * one, so the interceptor reports "Can't bypass the cloudflare" even while
     * its WebView is showing the chapter. The browser engine captures the
     * rendered HTML instead, so it does not depend on that cookie.
     */
    override val client: HttpClient
        get() = deps.httpClients.default

    override fun requestBuilder(url: String, block: HeadersBuilder.() -> Unit): HttpRequestBuilder {
        return super.requestBuilder(url, block).apply {
            headers {
                // Cloudflare answers 403 to requests without browser-like headers.
                append(
                    HttpHeaders.Accept,
                    "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
                )
                append(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
                // Chapter pages change as soon as a chapter is released.
                append(HttpHeaders.CacheControl, "no-cache")
            }
        }
    }

    /**
     * Coil loads covers outside the Ktor pipeline, so neither the browser user
     * agent nor the source headers above are applied. Novel Fire serves the
     * images from the same protected host and expects a browser-like request
     * with its own site as the referrer.
     */
    override fun getCoverRequest(url: String): Pair<HttpClient, HttpRequestBuilder> {
        return client to HttpRequestBuilder().apply {
            url(url)
            headers {
                append(HttpHeaders.UserAgent, NOVELFIRE_USER_AGENT)
                append(HttpHeaders.Accept, NOVELFIRE_COVER_ACCEPT)
                append(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
                append(HttpHeaders.Referrer, "$baseUrl/")
            }
        }
    }

    /**
     * Detail pages are behind the same challenge. Without this override the
     * default request goes through CloudflareInterceptor and can surface
     * "Can't bypass the cloudflare" before the chapter list is even requested.
     */
    override suspend fun getMangaDetailsRequest(
        manga: MangaInfo,
        commands: List<Command<*>>,
    ): Document {
        val html = fetchHtml(manga.key)
            ?: throw Exception("Unable to fetch ${manga.key}. The site may be blocking requests.")
        return Ksoup.parse(html)
    }

    /**
     * Raw listing HTML keeps the real cover in `data-src`, so the configured
     * `src` attribute yields the lazy placeholder data URI.
     */
    override fun parseMangaFromElement(element: Element, fetcher: BaseExploreFetcher): MangaInfo {
        val manga = super.parseMangaFromElement(element, fetcher)
        val realCover = novelfireRealCoverUrl(element) ?: return manga
        return manga.copy(cover = getAbsoluteUrl(realCover))
    }

    /**
     * Detail pages have the same lazy placeholder. If the configured cover is
     * a data URI, recover the real URL from the image attributes or the
     * page's Open Graph image.
     */
    override fun detailParse(document: Document): MangaInfo {
        val manga = super.detailParse(document)
        if (manga.cover.isNotBlank() && !manga.cover.startsWith("data:", ignoreCase = true)) {
            return manga
        }
        val realCover = novelfireRealCoverUrl(document.selectFirst(".cover") ?: document)
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: return manga
        return manga.copy(cover = getAbsoluteUrl(realCover))
    }

    // ═══════════════════════════════════════════════════════════════
    // 🔍 FILTERS
    // ═══════════════════════════════════════════════════════════════
    override fun getFilters(): FilterList = listOf(
        Filter.Title(),
        Filter.Sort("Sort By:", arrayOf("Latest", "Popular")),
    )

    // ═══════════════════════════════════════════════════════════════
    // ⚡ COMMANDS
    // ═══════════════════════════════════════════════════════════════
    override fun getCommands(): CommandList = listOf(
        Command.Detail.Fetch(),
        Command.Chapter.Fetch(),
        Command.Content.Fetch(),
    )

    // ═══════════════════════════════════════════════════════════════
    // 📚 EXPLORE FETCHERS (Declarative)
    // ═══════════════════════════════════════════════════════════════
    override val exploreFetchers: List<BaseExploreFetcher>
        get() = listOf(
            BaseExploreFetcher(
                "Popular",
                endpoint = NOVELFIRE_POPULAR_ENDPOINT,
                selector = ".novel-item",
                nameSelector = "h4.novel-title",
                linkSelector = "a",
                linkAtt = "href",
                coverSelector = NOVELFIRE_COVER_SELECTOR,
                coverAtt = NOVELFIRE_COVER_ATT,
                addBaseUrlToLink = true,
                addBaseurlToCoverLink = true
            ),
            BaseExploreFetcher(
                "Latest",
                endpoint = NOVELFIRE_LATEST_ENDPOINT,
                selector = ".novel-item",
                nameSelector = "h4.novel-title",
                linkSelector = "a",
                linkAtt = "href",
                coverSelector = NOVELFIRE_COVER_SELECTOR,
                coverAtt = NOVELFIRE_COVER_ATT,
                addBaseUrlToLink = true,
                addBaseurlToCoverLink = true
            ),
            BaseExploreFetcher(
                "Search",
                endpoint = NOVELFIRE_SEARCH_ENDPOINT,
                selector = ".novel-list.chapters .novel-item",
                nameSelector = "a",
                nameAtt = "title",
                linkSelector = "a",
                linkAtt = "href",
                coverSelector = NOVELFIRE_COVER_SELECTOR,
                coverAtt = NOVELFIRE_COVER_ATT,
                addBaseUrlToLink = true,
                addBaseurlToCoverLink = true,
                type = SourceFactory.Type.Search
            ),
        )

    // ═══════════════════════════════════════════════════════════════
    // 📖 DETAIL FETCHER (Declarative)
    // ═══════════════════════════════════════════════════════════════
    override val detailFetcher: Detail
        get() = SourceFactory.Detail(
            nameSelector = ".novel-title",
            coverSelector = NOVELFIRE_DETAIL_COVER_SELECTOR,
            coverAtt = NOVELFIRE_DETAIL_COVER_ATT,
            addBaseurlToCoverLink = true,
            descriptionSelector = ".summary .content",
            authorBookSelector = ".author .property-item > span",
            categorySelector = ".categories .property-item",
            statusSelector = ".header-stats .ongoing, .header-stats .completed, .header-stats .hiatus, .header-stats span:last-child strong",
            onStatus = { status ->
                when {
                    status.contains("ongoing", ignoreCase = true) -> MangaInfo.ONGOING
                    status.contains("hiatus", ignoreCase = true) -> MangaInfo.ON_HIATUS
                    status.contains("cancelled", ignoreCase = true) ||
                        status.contains("canceled", ignoreCase = true) -> MangaInfo.CANCELLED
                    status.contains("complete", ignoreCase = true) -> MangaInfo.COMPLETED
                    else -> MangaInfo.UNKNOWN
                }
            }
        )

    // ═══════════════════════════════════════════════════════════════
    // 📚 CHAPTER FETCHER (Declarative)
    // ═══════════════════════════════════════════════════════════════
    override val chapterFetcher: Chapters
        get() = SourceFactory.Chapters(
            selector = ".chapter-list li",
            nameSelector = "a",
            nameAtt = "title",
            linkSelector = "a",
            linkAtt = "href",
            addBaseUrlToLink = true
        )

    // ═══════════════════════════════════════════════════════════════
    // 📄 CONTENT FETCHER (Declarative)
    // ═══════════════════════════════════════════════════════════════
    override val contentFetcher: Content
        get() = SourceFactory.Content(
            pageContentSelector = "#content"
        )

    /**
     * Chapter pages are behind the same Cloudflare challenge as the chapter
     * list, so use the challenge-aware fetcher instead of the default client.
     * Without this a WebView can open the chapter while the reader still gets
     * an empty page.
     */
    override suspend fun getContentRequest(
        chapter: ChapterInfo,
        commands: List<Command<*>>,
    ): Document {
        val html = fetchHtml(chapter.key)
            ?: throw Exception("Unable to fetch ${chapter.key}. The site may be blocking requests.")
        return Ksoup.parse(html)
    }

    // ═══════════════════════════════════════════════════════════════
    // 📚 CUSTOM: Paginated Chapter Fetching
    // ═══════════════════════════════════════════════════════════════
    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> {
        val novelPath = manga.key.removePrefix(baseUrl).removePrefix("/")

        val detailHtml = fetchHtml(manga.key)
        val totalChapters = detailHtml?.let { parseNovelfireChapterCount(it) } ?: 0

        // When the detail page is missing or challenge-blocked, start at page 1
        // and let the pagination links on the first chapter page reveal the real
        // page count. The old code simply stopped with zero pages in that case.
        var pages = maxOf(novelfireChapterPages(totalChapters), 1)
        val chaptersByPage = mutableMapOf<Int, List<ChapterInfo>>()
        var page = pages

        while (page >= 1) {
            if (chaptersByPage.containsKey(page)) {
                page--
                continue
            }

            val html = fetchHtml(novelfireChapterPageUrl(baseUrl, novelPath, page))
            if (html == null) {
                // Keep this below error level: the app treats the last error log
                // as a rate-limit signal and would discard the chapters we did
                // fetch.
                Log.warn { "Skipping unavailable chapter page $page" }
                page--
                continue
            }

            chaptersByPage[page] = parseNovelfireChapters(html, baseUrl)

            val discoveredPages = novelfireLastPage(html)
            if (discoveredPages > pages) {
                // The chapter count was stale (or unknown). Restart from the new
                // highest page so the newest chapters are still fetched first.
                pages = discoveredPages
                page = pages
                continue
            }

            // The site throttles bursts of chapter-page requests. A small pause
            // keeps a refresh from tripping its rate limit and losing pages.
            if (page > 1) delay(NOVELFIRE_PAGE_DELAY_MS)
            page--
        }

        val ascending = (1..pages).flatMap { chaptersByPage[it].orEmpty() }
        if (ascending.isEmpty()) {
            throw Exception(
                "Novelfire returned no chapters for ${manga.key}. " +
                    "The site may be blocking requests with a Cloudflare challenge."
            )
        }
        return applyChapterSorting(ascending)
    }

    private suspend fun fetchHtml(url: String): String? {
        val ktorHtml = try {
            fetchHtmlWithRetry(url)
        } catch (e: Exception) {
            Log.warn { "Error requesting $url: ${e.message}" }
            null
        }
        if (ktorHtml != null && !isNovelfireChallenge(ktorHtml)) {
            return ktorHtml
        }

        val browserHtml = fetchHtmlViaBrowser(url)
        if (browserHtml != null && !isNovelfireChallenge(browserHtml)) {
            return browserHtml
        }

        if (ktorHtml != null && isNovelfireChallenge(ktorHtml)) {
            Log.warn { "Cloudflare challenge was not solved for $url" }
        }
        return null
    }

    private suspend fun fetchHtmlWithRetry(url: String): String? {
        repeat(NOVELFIRE_MAX_ATTEMPTS) { attempt ->
            // List pages change whenever a chapter is released. Serving a cached
            // copy made a refresh show the old chapter list even after the
            // WebView displayed the new chapter.
            val response = client.get(requestBuilder(url).apply { forceRefresh() })
            val body = response.bodyAsText()

            // A bare 403/503 is Cloudflare's block even when the body has none
            // of the usual challenge markers. Let the browser engine render it.
            if (response.status.value == 403 || response.status.value == 503) return null
            val rateLimited = response.status.value == 429 ||
                body.contains("you are being rate limited", ignoreCase = true)
            if (!rateLimited) return body

            // Warn, not error: a retry that succeeds must not leave the shared
            // "last error" poisoned with a rate-limit message, because the app
            // treats that as a failed refresh and drops every fetched chapter.
            Log.warn { "Rate limited by Novelfire for $url (attempt ${attempt + 1})" }
            if (attempt == NOVELFIRE_MAX_ATTEMPTS - 1) return null
            delay(
                novelfireRetryDelayMs(
                    response.headers["Retry-After"],
                    NOVELFIRE_DEFAULT_RETRY_MS,
                    NOVELFIRE_MAX_RETRY_MS,
                )
            )
        }
        return null
    }

    /**
     * Last resort for Cloudflare challenges: render the page in the WebView
     * backed browser engine, which can execute the challenge JavaScript.
     */
    private suspend fun fetchHtmlViaBrowser(url: String): String? {
        return try {
            if (!deps.httpClients.browser.isAvailable()) return null
            val result = deps.httpClients.browser.fetch(
                url = url,
                selector = ".chapter-list, .header-stats, #content",
                timeout = 45_000L,
            )
            if (result.isSuccess && result.responseBody.isNotBlank()) {
                result.responseBody
            } else {
                Log.warn { "Browser engine failed for $url: ${result.error ?: result.statusCode}" }
                null
            }
        } catch (e: Exception) {
            Log.warn { "Browser engine error for $url: ${e.message}" }
            null
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 📄 CUSTOM: Content Parsing (Remove bloat)
    // ═══════════════════════════════════════════════════════════════
    override fun pageContentParse(document: Document): List<Page> {
        document.select(".box-ads, .box-notification").remove()
        document.select("*").forEach { if (it.tagName().startsWith("nf")) it.remove() }
        return document.select("#content p").map { Text(it.text()) }
    }
}
