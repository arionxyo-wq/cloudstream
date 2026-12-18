package com.lagradost.cloudstream3.utils

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.PluginManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class ExtractorApisSynchronizationTest {
    private val testPrefix = "https://cs47-sync-test-"

    @After
    fun removeTestPlugins() {
        val paths = PluginManager.plugins.keys.filter { it.startsWith(testPrefix) }
        paths.forEach(PluginManager::unloadPlugin)
        synchronized(extractorApis) {
            extractorApis.removeAll { it.sourcePlugin?.startsWith(testPrefix) == true }
        }
    }

    @Test
    fun unloadingSeveralEntriesDuringPausedTraversalDoesNotInvalidateIndices() = runBlocking {
        val filename = "${testPrefix}paused-traversal"
        val plugin = object : BasePlugin() {}
        plugin.filename = filename
        val enteredMainUrl = CountDownLatch(1)
        val resumeMainUrl = CountDownLatch(1)
        val pauseOnce = AtomicBoolean(false)

        plugin.registerExtractorAPI(TestExtractor("paused-1", "https://cs47-paused-1.invalid"))
        plugin.registerExtractorAPI(TestExtractor("paused-2", "https://cs47-paused-2.invalid"))
        plugin.registerExtractorAPI(
            TestExtractor(
                name = "paused-3",
                configuredMainUrl = "https://cs47-paused-3.invalid",
                beforeMainUrl = {
                    if (pauseOnce.compareAndSet(true, false)) {
                        enteredMainUrl.countDown()
                        assertTrue(resumeMainUrl.await(5, TimeUnit.SECONDS))
                    }
                }
            )
        )
        PluginManager.plugins[filename] = plugin
        pauseOnce.set(true)

        val activeTraversal = async(Dispatchers.IO) {
            loadExtractor(
                url = "https://zzqjvwxnzzqjvwxnzzqjvwxn.invalid/video",
                subtitleCallback = {},
                callback = {}
            )
        }

        assertTrue(enteredMainUrl.await(5, TimeUnit.SECONDS))
        PluginManager.unloadPlugin(filename)
        assertTrue(synchronized(extractorApis) {
            extractorApis.none { it.sourcePlugin == filename }
        })
        resumeMainUrl.countDown()

        // With a live indexed ArrayList, removing three entries while the first index is paused
        // makes the next index exceed the shortened list. A traversal snapshot remains valid.
        assertFalse(activeTraversal.await())
    }

    @Test
    fun pausedTraversalInvokesRemovedTargetFromCapturedSnapshot() = runBlocking {
        val filename = "${testPrefix}captured-snapshot"
        val plugin = object : BasePlugin() {}
        plugin.filename = filename
        val targetUrl = "https://cs47-snapshot-target.invalid"
        val targetInvoked = CountDownLatch(1)
        val enteredGate = CountDownLatch(1)
        val resumeGate = CountDownLatch(1)
        val pauseGateOnce = AtomicBoolean(false)
        val target = TestExtractor("snapshot-target", targetUrl) {
            targetInvoked.countDown()
        }
        val gate = TestExtractor(
            name = "snapshot-gate",
            configuredMainUrl = "https://cs47-snapshot-gate.invalid",
            beforeMainUrl = {
                if (pauseGateOnce.compareAndSet(true, false)) {
                    enteredGate.countDown()
                    assertTrue(resumeGate.await(5, TimeUnit.SECONDS))
                }
            }
        )

        // Reverse traversal encounters the gate first, then the target.
        plugin.registerExtractorAPI(target)
        plugin.registerExtractorAPI(gate)
        PluginManager.plugins[filename] = plugin
        pauseGateOnce.set(true)

        val activeLoad = async(Dispatchers.IO) {
            loadExtractor(
                url = "$targetUrl/watch",
                subtitleCallback = {},
                callback = {}
            )
        }

        // Reaching the gate proves loadExtractor has captured its snapshot and begun traversal;
        // target invocation has not happened yet because the gate is later in reverse order.
        assertTrue(enteredGate.await(5, TimeUnit.SECONDS))
        PluginManager.unloadPlugin(filename)
        val afterUnloadSnapshot = synchronized(extractorApis) { extractorApis.toList() }
        assertFalse(afterUnloadSnapshot.any { it === target })
        assertFalse(afterUnloadSnapshot.any { it === gate })

        resumeGate.countDown()

        // The active traversal still owns the earlier snapshot and invokes the removed target.
        assertTrue(activeLoad.await())
        assertTrue(targetInvoked.await(5, TimeUnit.SECONDS))
        assertTrue(synchronized(extractorApis) {
            extractorApis.none { it.sourcePlugin == filename }
        })
    }

    private class TestExtractor(
        override val name: String,
        private val configuredMainUrl: String,
        private val beforeMainUrl: (() -> Unit)? = null,
        private val onLoad: suspend () -> Unit = {}
    ) : ExtractorApi() {
        override val mainUrl: String
            get() {
                beforeMainUrl?.invoke()
                return configuredMainUrl
            }

        override val requiresReferer: Boolean = false

        override suspend fun getUrl(
            url: String,
            referer: String?,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit
        ) {
            onLoad()
        }
    }
}
