package com.example.tapreader.accessibility

import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.util.LinkedHashMap

/** Short-lived, in-memory snapshots used to recover the original clicked node after a popup opens. */
internal class RecentNodeSnapshotCache {
    data class Match(
        val text: String,
        val bounds: Rect,
        val capturedAtUptimeMillis: Long,
    )

    private data class WindowKey(val packageName: String, val windowId: Int)

    private data class NodeEntry(
        val identityNode: AccessibilityNodeInfo,
        val uniqueId: String?,
        val text: String,
        val bounds: Rect,
    )

    private data class WindowSnapshot(
        val eventTime: Long,
        val capturedAtUptimeMillis: Long,
        val entries: List<NodeEntry>,
    )

    private data class NodeSummary(
        val text: String,
        val bounds: Rect,
        val textLike: Boolean,
    )

    private val snapshotsByWindow = LinkedHashMap<WindowKey, MutableList<WindowSnapshot>>(16, 0.75f, true)
    private val lastCaptureAt = HashMap<WindowKey, Long>()
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryRunnable = Runnable {
        synchronized(this) {
            pruneExpired(SystemClock.uptimeMillis())
        }
    }

    @Synchronized
    fun capture(
        packageName: String,
        root: AccessibilityNodeInfo,
        density: Float,
        screenBounds: Rect,
        eventTime: Long,
        now: Long,
        force: Boolean = false,
    ) {
        if (packageName.isBlank()) return
        pruneExpired(now)

        val windowId = try {
            root.windowId
        } catch (_: RuntimeException) {
            return
        }
        val key = WindowKey(packageName, windowId)
        val previousCapture = lastCaptureAt[key] ?: 0L
        if (!force && now - previousCapture < MIN_CAPTURE_INTERVAL_MS) return

        val entries = ArrayList<NodeEntry>()
        val visited = intArrayOf(0)
        captureNode(
            node = root,
            density = density,
            screenBounds = screenBounds,
            inheritedBounds = null,
            inheritedText = null,
            depth = 0,
            visited = visited,
            entries = entries,
        )
        if (entries.isEmpty()) return

        val snapshots = snapshotsByWindow.getOrPut(key) { ArrayList() }
        snapshots += WindowSnapshot(eventTime, now, entries)
        lastCaptureAt[key] = now
        while (snapshots.size > MAX_SNAPSHOTS_PER_WINDOW) release(snapshots.removeAt(0))
        trimWindowCount()
        scheduleExpiry(now)
    }

    @Synchronized
    fun find(
        packageName: String,
        source: AccessibilityNodeInfo,
        clickEventTime: Long,
        now: Long,
    ): Match? {
        pruneExpired(now)
        val key = WindowKey(packageName, try {
            source.windowId
        } catch (_: RuntimeException) {
            return null
        })
        val snapshots = snapshotsByWindow[key] ?: return null
        val sourceUniqueId = getUniqueId(source)
        var boundsOnlyMatch: Match? = null

        for (snapshot in snapshots.asReversed()) {
            if (clickEventTime > 0L && snapshot.eventTime > clickEventTime) continue
            val matches = snapshot.entries.filter { entry ->
                if (sourceUniqueId != null) {
                    entry.uniqueId == sourceUniqueId
                } else {
                    sameNode(entry.identityNode, source)
                }
            }
            if (matches.size != 1) continue

            val entry = matches.single()
            val match = Match(entry.text, Rect(entry.bounds), snapshot.capturedAtUptimeMillis)
            if (entry.text.isNotBlank()) return match
            if (boundsOnlyMatch == null) boundsOnlyMatch = match
        }
        return boundsOnlyMatch
    }

    @Synchronized
    fun clear() {
        expiryHandler.removeCallbacks(expiryRunnable)
        snapshotsByWindow.values.flatten().forEach(::release)
        snapshotsByWindow.clear()
        lastCaptureAt.clear()
    }

    private fun captureNode(
        node: AccessibilityNodeInfo,
        density: Float,
        screenBounds: Rect,
        inheritedBounds: Rect?,
        inheritedText: String?,
        depth: Int,
        visited: IntArray,
        entries: MutableList<NodeEntry>,
    ): NodeSummary {
        if (depth > MAX_DEPTH || visited[0] >= MAX_NODES_PER_SNAPSHOT) {
            return NodeSummary("", Rect(), false)
        }
        visited[0]++

        // Reserve identity before descending so a wide node cannot fill the cap
        // with children and evict the clicked container itself.
        val identityNode = try {
            AccessibilityNodeInfo.obtain(node)
        } catch (_: RuntimeException) {
            null
        }
        val entryIndex = if (identityNode != null && entries.size < MAX_NODES_PER_SNAPSHOT) {
            entries.add(NodeEntry(identityNode, getUniqueId(node), "", Rect()))
            entries.lastIndex
        } else {
            if (identityNode != null) recycleNode(identityNode)
            -1
        }

        val ownLabels = listOfNotNull(
            safeNodeText(node),
            safeContentDescription(node),
            safeHintText(node),
        )
        val ownText = NodeTextCollector.collectEventText(ownLabels, null)
        val ownBounds = safeBounds(node)
        val usefulOwnBounds = ownBounds.takeIf { isUsefulBounds(it, density, screenBounds) }
        val nextInheritedBounds = usefulOwnBounds ?: inheritedBounds
        val nextInheritedText = inheritedText ?: ownText.takeIf(String::isNotBlank)
        val childSummaries = ArrayList<NodeSummary>()

        val childCount = try {
            node.childCount
        } catch (_: RuntimeException) {
            0
        }
        for (index in 0 until childCount) {
            if (visited[0] >= MAX_NODES_PER_SNAPSHOT) break
            val child = try {
                node.getChild(index)
            } catch (_: RuntimeException) {
                null
            } ?: continue
            try {
                childSummaries += captureNode(
                    node = child,
                    density = density,
                    screenBounds = screenBounds,
                    inheritedBounds = nextInheritedBounds,
                    inheritedText = nextInheritedText,
                    depth = depth + 1,
                    visited = visited,
                    entries = entries,
                )
            } finally {
                recycleNode(child)
            }
        }

        val allLabels = LinkedHashSet<String>()
        if (ownText.isNotBlank()) ownText.lineSequence().forEach(allLabels::add)
        childSummaries.forEach { summary ->
            if (summary.text.isNotBlank()) summary.text.lineSequence().forEach(allLabels::add)
        }
        val subtreeText = NodeTextCollector.collectEventText(allLabels.toList(), null)
            .take(MAX_TEXT_CHARS_PER_NODE)
        val matchedText = subtreeText.ifBlank { inheritedText.orEmpty() }
        val descendantTextBounds = childSummaries
            .filter { it.text.isNotBlank() && !it.bounds.isEmpty }
            .maxWithOrNull(
                compareBy<NodeSummary> { it.textLike }
                    .thenBy { it.bounds.width().toLong() * it.bounds.height().toLong() }
            )
            ?.bounds
        val selectedBounds = descendantTextBounds
            ?: usefulOwnBounds
            ?: inheritedBounds
            ?: Rect()
        val className = try {
            node.className?.toString().orEmpty()
        } catch (_: RuntimeException) {
            ""
        }
        val textLike = className.contains("text", ignoreCase = true)
        if (entryIndex >= 0) {
            entries[entryIndex] = NodeEntry(
                identityNode = identityNode ?: return NodeSummary(subtreeText, Rect(selectedBounds), textLike),
                uniqueId = getUniqueId(node),
                text = matchedText.take(MAX_TEXT_CHARS_PER_NODE),
                bounds = Rect(selectedBounds),
            )
        }

        return NodeSummary(subtreeText, Rect(selectedBounds), textLike)
    }

    private fun isUsefulBounds(candidate: Rect, density: Float, screenBounds: Rect): Boolean {
        if (candidate.isEmpty || candidate.width() < 64 * density || candidate.height() < 22 * density) {
            return false
        }

        val clipped = Rect(candidate)
        if (!clipped.intersect(screenBounds)) return false
        val screenArea = screenBounds.width().toLong() * screenBounds.height().toLong()
        val candidateArea = clipped.width().toLong() * clipped.height().toLong()
        if (screenArea > 0L && candidateArea > screenArea * 0.60) return false

        val ratio = clipped.width().toFloat() / clipped.height().coerceAtLeast(1)
        val smallSquare = clipped.width() < 104 * density && ratio in 0.78f..1.28f
        return !smallSquare
    }

    private fun pruneExpired(now: Long) {
        val windowIterator = snapshotsByWindow.entries.iterator()
        while (windowIterator.hasNext()) {
            val windowEntry = windowIterator.next()
            val snapshotIterator = windowEntry.value.iterator()
            while (snapshotIterator.hasNext()) {
                val snapshot = snapshotIterator.next()
                if (now - snapshot.capturedAtUptimeMillis > CACHE_TTL_MS) {
                    release(snapshot)
                    snapshotIterator.remove()
                }
            }
            if (windowEntry.value.isEmpty()) {
                lastCaptureAt.remove(windowEntry.key)
                windowIterator.remove()
            }
        }
        scheduleExpiry(now)
    }

    private fun scheduleExpiry(now: Long) {
        expiryHandler.removeCallbacks(expiryRunnable)
        val nextExpiry = snapshotsByWindow.values
            .asSequence()
            .flatten()
            .minOfOrNull { it.capturedAtUptimeMillis + CACHE_TTL_MS }
            ?: return
        expiryHandler.postDelayed(expiryRunnable, (nextExpiry - now).coerceAtLeast(1L))
    }

    private fun trimWindowCount() {
        while (snapshotsByWindow.size > MAX_WINDOWS) {
            val oldest = snapshotsByWindow.entries.iterator().next()
            oldest.value.forEach(::release)
            snapshotsByWindow.remove(oldest.key)
            lastCaptureAt.remove(oldest.key)
        }
    }

    private fun sameNode(cached: AccessibilityNodeInfo, source: AccessibilityNodeInfo): Boolean =
        try {
            cached.windowId == source.windowId && cached == source
        } catch (_: RuntimeException) {
            false
        }

    private fun getUniqueId(node: AccessibilityNodeInfo): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return try {
            node.uniqueId?.takeIf(String::isNotBlank)
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun safeNodeText(node: AccessibilityNodeInfo): String? = try {
        node.text?.toString()
    } catch (_: RuntimeException) {
        null
    }

    private fun safeContentDescription(node: AccessibilityNodeInfo): String? = try {
        node.contentDescription?.toString()
    } catch (_: RuntimeException) {
        null
    }

    private fun safeHintText(node: AccessibilityNodeInfo): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                node.hintText?.toString()
            } catch (_: RuntimeException) {
                null
            }
        } else {
            null
        }

    private fun safeBounds(node: AccessibilityNodeInfo): Rect = try {
        Rect().also(node::getBoundsInScreen)
    } catch (_: RuntimeException) {
        Rect()
    }

    private fun release(snapshot: WindowSnapshot) {
        snapshot.entries.forEach { recycleNode(it.identityNode) }
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) node.recycle()
    }

    companion object {
        private const val CACHE_TTL_MS = 2_000L
        private const val MIN_CAPTURE_INTERVAL_MS = 250L
        private const val MAX_SNAPSHOTS_PER_WINDOW = 3
        private const val MAX_WINDOWS = 6
        private const val MAX_DEPTH = 24
        private const val MAX_NODES_PER_SNAPSHOT = 320
        private const val MAX_TEXT_CHARS_PER_NODE = 1_024
    }
}
