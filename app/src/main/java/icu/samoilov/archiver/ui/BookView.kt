package icu.samoilov.archiver.ui

import android.content.Context
import android.graphics.Canvas
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.runtime.*
import icu.samoilov.archiver.R
import icu.samoilov.archiver.read.*
import kotlinx.coroutines.*
import java.io.ByteArrayInputStream
import kotlin.math.abs
import kotlin.math.roundToInt

private const val origin = "https://book.invalid"
private const val policy = "default-src 'none'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; font-src 'self' data:"

internal class BookView(context: Context, private val book: Book, private val outline: Outline, start: Place,
    private val fail: (Int) -> Unit, private val toggle: () -> Unit, private val outside: (String) -> Unit,
    private val image: (String) -> Unit) : WebView(context) {
    var place by mutableStateOf(start)
        private set
    var address by mutableStateOf(book.parts[start.part].address)
        private set
    var end by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    @Volatile private var style = ""
    @Volatile private var target = ""
    private var serial = 0L
    private var restore: Float? = start.fraction
    private val requests = SupervisorJob()
    private var term: String? = null
    private var wanted = 0
    private var active = 0
    private var matches = 0

    init {
        settings.apply {
            javaScriptEnabled = false
            blockNetworkLoads = true
            // The image filter also blocks our intercepted https URLs.
            blockNetworkImage = false
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        setFindListener { index, count, done ->
            if (done && term != null && requests.isActive) {
                active = index
                matches = count
                select()
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val url = request.url.toString()
                fun missing() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                if (!url.startsWith("$origin/") || request.method != "GET") return missing()
                val path = request.url.encodedPath ?: return missing()
                val main = request.isForMainFrame
                return try {
                    val (mime, bytes) = runBlocking(requests) {
                        if (!main) return@runBlocking book.file(path)
                        if (outline.part(path) == null) return@runBlocking null
                        val body = book.page(path)
                        val lang = resources.configuration.locales[0].language
                        val html = """<!doctype html><html lang="$lang"><head><meta charset="utf-8">
                            <meta name="viewport" content="width=device-width,initial-scale=1"></head>
                            <body>$body<style>$style</style></body></html>"""
                        "text/html" to html.toByteArray()
                    } ?: return missing()
                    WebResourceResponse(mime, if (mime.startsWith("text/")) "utf-8" else null, 200, "OK",
                        mapOf("Content-Security-Policy" to policy, "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"),
                        ByteArrayInputStream(bytes))
                } catch (e: Exception) {
                    if (main && e !is CancellationException) post { if (requests.isActive && url.substringBefore('#') == target) fail(readError(e)) }
                    missing()
                } catch (_: OutOfMemoryError) {
                    post { if (requests.isActive) fail(R.string.read_large) }
                    missing()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return true
                val url = request.url.toString()
                if (url.startsWith("$origin/")) {
                    val path = request.url.encodedPath ?: return true
                    if (outline.part(path) != null) go(path + request.url.encodedFragment?.let { "#$it" }.orEmpty())
                } else if (request.url.scheme in listOf("http", "https") && !request.url.host.isNullOrEmpty()) outside(url)
                return true
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // A link to a footnote on this page can skip shouldOverrideUrlLoading.
                if (url.substringBefore('#') == target && '#' in url)
                    address = book.parts[place.part].address + "#" + url.substringAfter('#')
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url.substringBefore('#') != target || !requests.isActive) return
                postVisualStateCallback(serial, object : VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (requestId != serial || !requests.isActive) return
                        ready = true
                        invalidate()
                    }
                })
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (requests.isActive) {
                    (parent as? ViewGroup)?.removeView(view)
                    release()
                    fail(R.string.read_crashed)
                }
                return true
            }
        }
    }

    private fun select() {
        if (matches == 0) return
        val step = (wanted.coerceAtMost(matches - 1) - active).mod(matches)
        if (step != 0) findNext(step <= matches / 2)
    }

    fun highlight(query: String?, index: Int) {
        if (!requests.isActive || !ready) return
        wanted = index
        if (term == query) select() else {
            term = query
            matches = 0
            if (query == null) clearMatches() else findAllAsync(query)
        }
    }

    fun appearance(css: String, size: Int) {
        if (!requests.isActive || css == style && settings.textZoom == size) return
        style = css
        settings.textZoom = size
        go(address, place.fraction)
    }

    fun go(destination: String, fraction: Float? = null) {
        val part = outline.part(destination) ?: return
        ready = false
        term = null
        matches = 0
        end = false
        restore = fraction
        address = destination
        place = Place(part, fraction ?: 0f)
        target = origin + book.parts[part].address + "?v=" + ++serial
        loadUrl(target + if ('#' in destination) "#" + destination.substringAfter('#') else "")
    }

    fun turn(by: Int, bottom: Boolean = false) {
        book.parts.getOrNull(place.part + by)?.let { go(it.address, if (bottom) 1f else 0f) }
    }

    private fun range() = (computeVerticalScrollRange() - height).coerceAtLeast(0)

    private fun position(drawn: Boolean = false) {
        if (!ready || height == 0) return
        val limit = range()
        restore?.let {
            if (!drawn) return
            restore = null
            scrollTo(0, (limit * it).roundToInt())
        }
        end = scrollY >= limit - 1
        place = place.scrolled(scrollY, limit, drawn)
    }

    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
        super.onScrollChanged(x, y, oldX, oldY)
        position()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // WebView can update the scroll range without scrolling or resizing the view.
        position(drawn = true)
    }

    fun move(command: Command) {
        when (command) {
            Command.Left -> turn(-1)
            Command.Right -> turn(1)
            Command.Home -> if (place.part == 0) scrollTo(0, 0) else go(book.parts.first().address, 0f)
            Command.End -> if (place.part == book.parts.lastIndex) pageDown(true) else go(book.parts.last().address, 1f)
            Command.Up, Command.PageUp -> if (!canScrollVertically(-1)) turn(-1, true)
                else if (command == Command.Up) scrollBy(0, -height / 8) else pageUp(false)
            Command.Down, Command.PageDown -> if (!canScrollVertically(1)) turn(1)
                else if (command == Command.Down) scrollBy(0, height / 8) else pageDown(false)
            else -> Unit
        }
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!requests.isActive) return false
            val hit = hitTestResult
            if (hit.type == HitTestResult.IMAGE_TYPE) {
                hit.extra?.takeIf { it.startsWith("$origin/") }?.let { image(it.removePrefix(origin)) }
            } else if (hit.type == HitTestResult.UNKNOWN_TYPE && e.x in width * .2f..width * .8f) performClick()
            return false
        }
    })
    private var top = false
    private var bottom = false
    private var down = 0f

    override fun performClick(): Boolean {
        super.performClick()
        toggle()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                top = !canScrollVertically(-1)
                bottom = !canScrollVertically(1)
                down = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> { top = false; bottom = false }
            MotionEvent.ACTION_UP -> {
                val dy = event.y - down
                if (abs(dy) > 84 * resources.displayMetrics.density) {
                    if (top && dy > 0) turn(-1, true)
                    if (bottom && dy < 0) turn(1)
                }
            }
        }
        return super.onTouchEvent(event)
    }

    fun release() {
        requests.cancel()
        destroy()
    }
}
