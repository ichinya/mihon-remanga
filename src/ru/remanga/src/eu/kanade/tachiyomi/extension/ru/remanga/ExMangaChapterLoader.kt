package eu.kanade.tachiyomi.extension.ru.remanga

import android.os.SystemClock
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl

internal class ExMangaChapterLoader(
    private val isCached: (HttpUrl) -> Boolean,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Key(val chapter: HttpUrl, val session: String?)
    private sealed interface Entry
    private class Ready(val pages: List<HttpUrl>) : Entry
    private class Failed(val error: Exception, val delaySeconds: Long, val retryAt: Long) : Entry

    private val lock = Mutex()
    private val recent = LruCache<Key, Entry>(32)

    suspend fun load(chapter: HttpUrl, session: () -> String?, download: suspend () -> List<HttpUrl>): List<HttpUrl> {
        // A request already queued when a download failed must not become a retry just by waiting.
        val requestedAt = nowMillis()
        return lock.withLock {
            val key = Key(chapter, session())
            val previous = recent.get(key)
            if (previous is Ready && previous.pages.firstOrNull()?.let(isCached) == true) return@withLock previous.pages
            if (previous is Failed && requestedAt < previous.retryAt) throw previous.error

            try {
                val pages = download()
                if (session() == key.session) recent.put(key, Ready(pages))
                pages
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val delay = if (e is ExMangaChapterMissingException) 60L else nextRetryDelaySeconds((previous as? Failed)?.delaySeconds ?: 0L)
                recent.put(key, Failed(e, delay, nowMillis() + delay * 1000))
                throw e
            }
        }
    }
}
