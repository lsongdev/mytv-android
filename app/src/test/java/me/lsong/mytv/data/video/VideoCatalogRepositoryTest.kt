package me.lsong.mytv.data.video

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import me.lsong.mytv.domain.identity.*
import me.lsong.mytv.domain.provider.*
import me.lsong.mytv.domain.video.*
import org.junit.Assert.*
import org.junit.Test

class VideoCatalogRepositoryTest {
    private val movie = VideoBrowseKey("category:MOVIE")
    private val series = VideoBrowseKey("category:SERIES")
    private class Configuration : ProviderConfigRepository {
        override val providers = MutableStateFlow(listOf("a","b","disabled").map {
            ProviderConfig(it,it,"https://$it.example/api",ProviderKind.MAC_CMS,it != "disabled")
        })
        override fun save(source: ProviderConfig) { providers.value = providers.value.map { if (it.id == source.id) source else it } }
        override fun delete(id: String) { providers.value = providers.value.filterNot { it.id == id } }
        override fun replace(providers: List<ProviderConfig>) { this.providers.value = providers }
    }
    private class Identities : CatalogIdentityStore {
        val calls = AtomicInteger()
        val threads = CopyOnWriteArrayList<String>()
        private val delegate = InMemoryCatalogIdentityStore()
        override fun resolveAll(namespace: String,requests: List<CatalogIdentityRequest>): List<String> {
            calls.incrementAndGet(); threads += Thread.currentThread().name
            return delegate.resolveAll(namespace,requests)
        }
    }
    private class Client(
        val gate: CompletableDeferred<Unit>? = null,
        val cachedMovieGate: CompletableDeferred<Unit>? = null,
        val pages: Int = 2,
    ) : VideoCatalogProvider {
        val reads = AtomicInteger()
        val delayedReads = AtomicInteger()
        val requests = CopyOnWriteArrayList<Pair<String,VideoCatalogQuery>>()
        val cancelled = AtomicInteger()
        @Volatile var version = 0
        @Volatile var networkGate: CompletableDeferred<Unit>? = null
        @Volatile var failedPage: Pair<String,Int>? = null
        override suspend fun cachedCategories(source: ProviderConfig) = listOf(
            ProviderVideoCategory(ProviderRecordRef(source.id,if (source.id == "a") "10" else "90"),"电影"),
            ProviderVideoCategory(ProviderRecordRef(source.id,if (source.id == "a") "20" else "100"),"连续剧"),
        )
        override suspend fun categories(source: ProviderConfig,force: Boolean) = cachedCategories(source)
        private fun result(source: ProviderConfig,query: VideoCatalogQuery,edition: Int): VideoPage {
            val title = when (query.categoryId) { "10","90" -> "电影"; "20","100" -> "剧集"; else -> "最近" }
            return VideoPage(listOf(ProviderVideoRecord(ProviderRecordRef(source.id,"${query.categoryId}:${query.page}"),
                source.name,"${query.keyword}$title-v$edition-${query.page}","2024",VideoKind.MOVIE)),query.page,pages)
        }
        override suspend fun cachedPage(source: ProviderConfig,query: VideoCatalogQuery): VideoPage {
            reads.incrementAndGet()
            if (query.categoryId in setOf("10","90") && cachedMovieGate != null) { delayedReads.incrementAndGet(); cachedMovieGate.await() }
            return result(source,query,0)
        }
        override suspend fun page(source: ProviderConfig,query: VideoCatalogQuery,force: Boolean): VideoPage {
            requests += source.id to query
            try { (networkGate ?: gate)?.await(); delay(10) }
            catch (error: CancellationException) { cancelled.incrementAndGet(); throw error }
            if (failedPage == (source.id to query.page)) error("offline")
            return result(source,query,version)
        }
        override suspend fun details(source: ProviderConfig,remoteId: String): ProviderVideoRecord = error("unused")
    }
    private suspend fun ready(repo: VideoCatalogRepository, key: VideoBrowseKey = VideoBrowseKey()) = withTimeout(5000) {
        repo.state.first { it.key == key && it.refreshedAt > 0 && !it.loading }
    }

    private suspend fun visit(repo: VideoCatalogRepository, key: VideoBrowseKey) {
        repo.selectCategory(key.categoryId)
        ready(repo,key)
    }

    @Test fun onlyRestoresLatestUntilAnotherCatalogueIsVisited() = runBlocking {
        val gate = CompletableDeferred<Unit>(); val ids = Identities(); val client = Client(gate)
        val repo = VideoCatalogRepository(Configuration(),client,ids)
        try {
            assertEquals(listOf("a","b","disabled"),repo.configured.value.map { it.id })
            assertEquals(0,client.reads.get())
            repo.menuOpened()
            withTimeout(5000) { repo.state.first { it.works.isNotEmpty() } }
            assertEquals(VideoBrowseKey(),repo.state.value.key)
            assertNull(repo.snapshot(movie)); assertNull(repo.snapshot(series))
            assertEquals(2,client.reads.get())
            assertTrue(ids.threads.all { it.contains("DefaultDispatcher") })
            assertTrue(client.requests.all { it.first != "disabled" && it.second.categoryId == null })
            gate.complete(Unit)
            ready(repo)
            visit(repo,movie)
            assertNotNull(repo.snapshot(movie))
            assertNull(repo.snapshot(series))
        } finally { gate.complete(Unit); repo.close() }
    }

    @Test fun repeatedSwitchesReuseExactPreparedResultsWithoutReadsRequestsOrMerges() = runBlocking {
        val client = Client(); val ids = Identities(); val repo = VideoCatalogRepository(Configuration(),client,ids)
        try {
            repo.start(); ready(repo); visit(repo,movie); visit(repo,series)
            val movies = repo.snapshot(movie)!!.works; val shows = repo.snapshot(series)!!.works
            val merges = ids.calls.get(); val reads = client.reads.get(); val requests = client.requests.size
            repeat(30) {
                repo.selectCategory(movie.categoryId); assertSame(movies,repo.state.value.works)
                repo.selectCategory(series.categoryId); assertSame(shows,repo.state.value.works)
            }
            delay(200)
            assertEquals(merges,ids.calls.get()); assertEquals(reads,client.reads.get()); assertEquals(requests,client.requests.size)
        } finally { repo.close() }
    }

    @Test fun switchingAwayPreservesLoadedPages() = runBlocking {
        val client = Client(); val repo = VideoCatalogRepository(Configuration(),client,Identities())
        try {
            repo.start(); ready(repo); visit(repo,movie); repo.loadMore()
            val expanded = withTimeout(5000) { repo.state.first { !it.loading && it.works.size == 2 } }.works
            visit(repo,series)
            val requests = client.requests.size
            repo.selectCategory(movie.categoryId)
            assertSame(expanded,repo.state.value.works)
            assertTrue(repo.state.value.providers.all { it.page == 2 })
            delay(150); assertEquals(requests,client.requests.size)
        } finally { repo.close() }
    }

    @Test fun unchangedRefreshReusesAggregateAndChangedPagesMergeAsOneBatch() = runBlocking {
        val client = Client(); val ids = Identities(); val repo = VideoCatalogRepository(Configuration(),client,ids)
        try {
            repo.start(); ready(repo); visit(repo,movie)
            val works = repo.state.value.works; val merges = ids.calls.get()
            val before = client.requests.size
            repo.refresh()
            withTimeout(5000) { while (client.requests.size < before+2 || repo.snapshot(movie)!!.loading) delay(10) }
            assertSame(works,repo.state.value.works); assertEquals(merges,ids.calls.get())
            client.version = 1
            repo.refresh()
            assertSame(works,repo.state.value.works)
            withTimeout(5000) { repo.state.first { !it.loading && it.works.all { work -> "v1" in work.title } } }
            assertEquals(merges+1,ids.calls.get())
        } finally { repo.close() }
    }

    @Test fun disablingProviderInvalidatesItsPreparedResults() = runBlocking {
        val config = Configuration(); val repo = VideoCatalogRepository(config,Client(),Identities())
        try {
            repo.start(); ready(repo); visit(repo,movie)
            config.delete("a")
            withTimeout(5000) { repo.state.first { it.key == movie && !it.loading && it.works.isNotEmpty() && it.works.all { work -> work.variants.all { variant -> variant.ref.providerId == "b" } } } }
            assertTrue(repo.snapshot(movie)!!.providers.all { it.source.id == "b" })
        } finally { repo.close() }
    }
    @Test fun disabledSourceInvalidatesItsPreparedResults() = runBlocking {
        val config = Configuration(); val repo = VideoCatalogRepository(config,Client(),Identities())
        try {
            repo.start(); ready(repo); visit(repo,movie)
            assertEquals(2,repo.state.value.works.single().providerCount)
            config.delete("a")
            withTimeout(5000) { repo.state.first { snapshot -> snapshot.key == movie && !snapshot.loading &&
                snapshot.works.isNotEmpty() && snapshot.works.all { work -> work.variants.all { it.ref.providerId == "b" } } } }
            repo.selectCategory(series.categoryId); repo.selectCategory(movie.categoryId)
            assertTrue(repo.state.value.works.all { work -> work.variants.all { it.ref.providerId == "b" } })
        } finally { repo.close() }
    }

    @Test fun lateDiskRestorationCannotOverwriteNewerNetworkResults() = runBlocking {
        val gate = CompletableDeferred<Unit>(); val client = Client(cachedMovieGate = gate).apply { version = 1 }
        val repo = VideoCatalogRepository(Configuration(),client,Identities())
        try {
            repo.start(); ready(repo); repo.selectCategory(movie.categoryId)
            withTimeout(5000) { while (client.delayedReads.get() < 2) delay(10) }
            repo.refresh()
            val fresh = withTimeout(5000) { repo.state.first { it.key == movie && !it.loading && it.works.isNotEmpty() && it.works.all { work -> "v1" in work.title } } }.works
            gate.complete(Unit)
            delay(200)
            assertSame(fresh,repo.state.value.works)
            assertTrue(repo.state.value.works.all { "v1" in it.title })
        } finally { gate.complete(Unit); repo.close() }
    }

    @Test fun restoringPlaybackBrowseContextUsesCachedResultsAndFallsBackWhenCategoryIsGone() = runBlocking {
        val client = Client(); val ids = Identities(); val repo = VideoCatalogRepository(Configuration(),client,ids)
        try {
            repo.start(); ready(repo); visit(repo,movie); visit(repo,series)
            val movies = repo.snapshot(movie)!!.works
            repo.selectCategory(series.categoryId)
            val requests = client.requests.size; val merges = ids.calls.get()
            repo.restoreBrowse(movie)
            assertEquals(movie,repo.state.value.key)
            assertSame(movies,repo.state.value.works)
            repo.restoreBrowse(VideoBrowseKey("removed","removed-filter"))
            assertEquals(VideoBrowseKey(),repo.state.value.key)
            delay(100)
            assertEquals(requests,client.requests.size); assertEquals(merges,ids.calls.get())
        } finally { repo.close() }
    }

    @Test fun rapidFocusChangesOnlyLoadTheSettledCategory() = runBlocking {
        val client = Client()
        val repo = VideoCatalogRepository(Configuration(),client,Identities())
        try {
            repo.start(); ready(repo)
            repeat(20) {
                repo.selectCategory(movie.categoryId)
                repo.selectCategory(series.categoryId)
            }
            ready(repo,series)
            assertNull(repo.snapshot(movie))
            assertTrue(client.requests.none { it.second.categoryId in setOf("10","90") })
        } finally { repo.close() }
    }

    @Test fun switchingCancelsObsoleteRequestsAndReentryCanComplete() = runBlocking {
        val client = Client()
        val repo = VideoCatalogRepository(Configuration(),client,Identities())
        try {
            repo.start(); ready(repo)
            val gate = CompletableDeferred<Unit>()
            client.networkGate = gate
            repo.selectCategory(movie.categoryId)
            withTimeout(5000) { repo.state.first { it.key == movie && it.providers.any { cursor -> cursor.loading } } }
            visit(repo,VideoBrowseKey())
            withTimeout(5000) { while (client.cancelled.get() == 0) delay(10) }
            assertFalse(repo.snapshot(movie)!!.providers.any { it.loading })
            gate.complete(Unit)
            visit(repo,movie)
            assertTrue(repo.state.value.providers.all { it.page == 1 && it.error == null })
        } finally { repo.close() }
    }

    @Test fun paginationRetainsAWindowAndLruReentryKeepsStableIds() = runBlocking {
        val client = Client(pages = 32)
        val repo = VideoCatalogRepository(Configuration(),client,Identities())
        try {
            repo.start(); val first = ready(repo).works.single().id
            for (page in 2..32) {
                repo.loadMore()
                val snapshot = withTimeout(5000) { repo.state.first { !it.loading && it.providers.all { cursor -> cursor.page == page } } }
                assertTrue(snapshot.works.size <= 24)
                assertTrue(snapshot.works.any { it.title.endsWith("-$page") })
            }
            assertTrue(repo.state.value.providers.all { it.page == it.pages })
            repeat(12) { index ->
                val key = VideoBrowseKey(query = "search$index")
                repo.search(key.query); ready(repo,key)
            }
            assertNull(repo.snapshot(VideoBrowseKey()))
            visit(repo,VideoBrowseKey())
            assertEquals(first,repo.state.value.works.single().id)
            assertTrue(repo.state.value.providers.all { it.page == 1 })
        } finally { repo.close() }
    }

    @Test fun retryOnlyRequestsThePageThatFailedWithoutResettingOtherSources() = runBlocking {
        val client = Client()
        val repo = VideoCatalogRepository(Configuration(),client,Identities())
        try {
            repo.start(); ready(repo)
            client.failedPage = "a" to 2
            repo.loadMore()
            val partial = withTimeout(5000) { repo.state.first { !it.loading &&
                it.providers.any { cursor -> cursor.source.id == "a" && cursor.error != null } &&
                it.providers.any { cursor -> cursor.source.id == "b" && cursor.page == 2 }
            } }
            assertEquals(2,partial.works.size)
            assertEquals(1,partial.works.last().providerCount)
            val before = client.requests.size
            client.failedPage = null
            repo.retryFailed()
            val recovered = withTimeout(5000) { repo.state.first { !it.loading &&
                it.providers.all { cursor -> cursor.page == 2 && cursor.error == null }
            } }
            assertEquals(listOf("a" to VideoCatalogQuery(page = 2)),client.requests.drop(before))
            assertEquals(2,recovered.works.last().providerCount)
        } finally { repo.close() }
    }

}
