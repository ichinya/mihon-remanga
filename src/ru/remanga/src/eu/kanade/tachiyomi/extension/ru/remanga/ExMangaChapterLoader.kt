package eu.kanade.tachiyomi.extension.ru.remanga

import android.os.SystemClock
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

    private val locks = KeyedMutex<Key>()
    private val recent = object : LinkedHashMap<Key, ExMangaChapterLoader.Entry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ExMangaChapterLoader.Entry>?) = size > 32
    }

    suspend fun load(chapter: HttpUrl, session: () -> String?, download: suspend () -> List<HttpUrl>): List<HttpUrl> {
        // A request already queued when a download failed must not become a retry just by waiting.
        val requestedAt = nowMillis()
        val key = Key(chapter, session())
        return locks.withLock(key) {
            val previous = synchronized(recent) { recent[key] }
            if (previous is Ready && previous.pages.isNotEmpty() && previous.pages.all(isCached)) return@withLock previous.pages
            if (previous is Failed && requestedAt < previous.retryAt) throw previous.error

            try {
                val pages = download()
                if (session() == key.session) synchronized(recent) { recent[key] = Ready(pages) }
                pages
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val delay = if (e is ExMangaChapterMissingException) 60L else nextRetryDelaySeconds((previous as? Failed)?.delaySeconds ?: 0L)
                synchronized(recent) { recent[key] = Failed(e, delay, nowMillis() + delay * 1000) }
                throw e
            }
        }
    }
}

internal class KeyedMutex<K> {
    private class Slot(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val active = mutableMapOf<K, Slot>()

    suspend fun <T> withLock(key: K, action: suspend () -> T): T {
        val slot = synchronized(active) { active.getOrPut(key) { Slot() }.also { it.users++ } }
        try {
            return slot.mutex.withLock { action() }
        } finally {
            synchronized(active) {
                if (--slot.users == 0) active.remove(key)
            }
        }
    }
}
