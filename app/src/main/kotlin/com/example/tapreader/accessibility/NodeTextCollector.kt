package com.example.tapreader.accessibility

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.util.LinkedHashSet

/**
 * Reads labels exposed by an app's accessibility tree and chooses a useful
 * rectangle if those labels are missing.
 */
object NodeTextCollector {
    private const val MAX_DEPTH = 24
    private const val MAX_NODES = 320
    private const val MAX_ANCESTORS = 8

    data class Result(
        val text: String,
        val bounds: Rect,
        val textSource: TextSource,
    )

    enum class TextSource { NODE_TREE, EVENT, ANCESTOR, NONE }

    fun collect(
        root: AccessibilityNodeInfo,
        density: Float,
        screenBounds: Rect? = null,
        eventText: List<String> = emptyList(),
        eventContentDescription: String? = null,
    ): Result {
        val strings = LinkedHashSet<String>()
        val candidates = ArrayList<BoundsCandidate>()
        val rootBounds = Rect().also(root::getBoundsInScreen)
        val nodeCounter = intArrayOf(0)

        visit(root, rootBounds, density, 0, strings, candidates, nodeCounter)

        val nodeText = strings.joinToString("\n").trim()
        val eventStrings = LinkedHashSet<String>().apply {
            eventText.forEach { addIfUseful(this, it) }
            addIfUseful(this, eventContentDescription)
        }
        val eventLabel = eventStrings.joinToString("\n").trim()
        val childBounds = candidates
            .filter { it.area > 0L && !it.bounds.isEmpty }
            .maxWithOrNull(
                compareBy<BoundsCandidate> { it.textLike }
                    .thenBy { it.area }
                    .thenBy { it.depth }
            )
            ?.bounds

        val rootIsAvatarLike = isSmallSquare(rootBounds, density)
        val ancestorInfo = findNearestUsefulAncestorInfo(
            root = root,
            density = density,
            screenBounds = screenBounds,
            findBounds = childBounds == null && !rootIsAvatarLike,
            findText = nodeText.isBlank() && eventLabel.isBlank() && !rootIsAvatarLike,
        )
        val textSource = when {
            nodeText.isNotBlank() -> TextSource.NODE_TREE
            eventLabel.isNotBlank() -> TextSource.EVENT
            ancestorInfo.text.isNotBlank() -> TextSource.ANCESTOR
            else -> TextSource.NONE
        }
        val text = when (textSource) {
            TextSource.NODE_TREE -> nodeText
            TextSource.EVENT -> eventLabel
            TextSource.ANCESTOR -> ancestorInfo.text
            TextSource.NONE -> ""
        }
        val selectedBounds = childBounds
            ?: ancestorInfo.bounds
            ?: if (isPlausibleStandaloneArea(rootBounds, density, screenBounds)) rootBounds else Rect()

        // Some WeChat text leaves expose no label or bounds. The fallback reads
        // only direct labels and geometry on the clicked node's ancestor chain.
        return Result(text, Rect(selectedBounds), textSource)
    }

    /**
     * A clicked container may expose its label only on an accessibility ancestor.
     * Read direct ancestor labels only; never walk ancestor children, which could
     * include neighboring rows and unrelated controls.
     */
    private fun findNearestUsefulAncestorInfo(
        root: AccessibilityNodeInfo,
        density: Float,
        screenBounds: Rect?,
        findBounds: Boolean,
        findText: Boolean,
    ): AncestorInfo {
        var ancestor = try {
            root.parent
        } catch (_: RuntimeException) {
            null
        }
        var depth = 0
        var text = ""
        var bounds: Rect? = null
        while (ancestor != null && depth < MAX_ANCESTORS) {
            var next: AccessibilityNodeInfo? = null
            try {
                if (findText && text.isBlank()) {
                    val ancestorStrings = LinkedHashSet<String>()
                    addIfUseful(ancestorStrings, ancestor.text?.toString())
                    addIfUseful(ancestorStrings, ancestor.contentDescription?.toString())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        addIfUseful(ancestorStrings, ancestor.hintText?.toString())
                    }
                    text = ancestorStrings.joinToString("\n").trim()
                }

                if (findBounds && bounds == null) {
                    val candidate = try {
                        Rect().also(ancestor::getBoundsInScreen)
                    } catch (_: RuntimeException) {
                        Rect()
                    }
                    if (isPlausibleStandaloneArea(candidate, density, screenBounds)) {
                        bounds = Rect(candidate)
                    }
                }

                val textFound = text.isNotBlank() || !findText
                val boundsFound = bounds != null || !findBounds
                if (!textFound || !boundsFound) {
                    next = try {
                        ancestor.parent
                    } catch (_: RuntimeException) {
                        null
                    }
                }
            } finally {
                recycleNode(ancestor)
            }
            if ((text.isNotBlank() || !findText) && (bounds != null || !findBounds)) break
            ancestor = next
            depth++
        }
        return AncestorInfo(text, bounds)
    }

    private data class AncestorInfo(val text: String, val bounds: Rect?)

    private data class BoundsCandidate(
        val bounds: Rect,
        val textLike: Boolean,
        val depth: Int,
        val area: Long,
    )

    private fun visit(
        node: AccessibilityNodeInfo,
        rootBounds: Rect,
        density: Float,
        depth: Int,
        strings: LinkedHashSet<String>,
        candidates: MutableList<BoundsCandidate>,
        nodeCounter: IntArray,
    ) {
        if (depth > MAX_DEPTH || nodeCounter[0] >= MAX_NODES) return
        nodeCounter[0]++

        addIfUseful(strings, node.text?.toString())
        addIfUseful(strings, node.contentDescription?.toString())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            addIfUseful(strings, node.hintText?.toString())
        }

        val bounds = Rect().also(node::getBoundsInScreen)
        val area = bounds.width().toLong() * bounds.height().toLong()
        if (depth > 0 && isPlausibleTextArea(bounds, rootBounds, density)) {
            val className = node.className?.toString().orEmpty()
            candidates += BoundsCandidate(
                bounds = Rect(bounds),
                textLike = className.contains("text", ignoreCase = true),
                depth = depth,
                area = area,
            )
        }

        for (index in 0 until node.childCount) {
            if (nodeCounter[0] >= MAX_NODES) break
            val child = try {
                node.getChild(index)
            } catch (_: RuntimeException) {
                null
            } ?: continue
            try {
                visit(child, rootBounds, density, depth + 1, strings, candidates, nodeCounter)
            } finally {
                recycleNode(child)
            }
        }
    }

    private fun isPlausibleTextArea(candidate: Rect, root: Rect, density: Float): Boolean {
        if (candidate.isEmpty || root.isEmpty) return false
        val intersection = Rect(candidate)
        if (!intersection.intersect(root)) return false
        if (intersection.width() < 64 * density || intersection.height() < 22 * density) return false

        val rootArea = root.width().toLong() * root.height().toLong()
        val candidateArea = intersection.width().toLong() * intersection.height().toLong()
        if (rootArea > 0L && candidateArea > rootArea * 0.96) return false

        // Ignore small square children, which are commonly avatars or icons.
        return !isSmallSquare(intersection, density)
    }

    private fun isPlausibleStandaloneArea(candidate: Rect, density: Float, screenBounds: Rect?): Boolean {
        if (candidate.isEmpty) return false
        if (candidate.width() < 64 * density || candidate.height() < 22 * density) return false

        val bounds = Rect(candidate)
        if (screenBounds != null && !screenBounds.isEmpty) {
            if (!bounds.intersect(screenBounds)) return false
            val screenArea = screenBounds.width().toLong() * screenBounds.height().toLong()
            val candidateArea = bounds.width().toLong() * bounds.height().toLong()
            if (screenArea > 0L && candidateArea > screenArea * 0.60) return false
        }
        return !isSmallSquare(bounds, density)
    }

    private fun isSmallSquare(bounds: Rect, density: Float): Boolean {
        if (bounds.isEmpty) return false
        val ratio = bounds.width().toFloat() / bounds.height().coerceAtLeast(1)
        return bounds.width() < 104 * density && ratio in 0.78f..1.28f
    }

    private fun addIfUseful(destination: LinkedHashSet<String>, raw: String?) {
        val value = raw?.replace(WHITESPACE, " ")?.trim().orEmpty()
        if (value.isBlank()) return
        if (value.equals("null", ignoreCase = true)) return
        if (value in PLACEHOLDERS) return
        if (value in NON_CONTENT_LABELS) return
        if (TIME_ONLY.matches(value)) return
        destination += value
    }

    fun collectEventText(eventText: List<String>, eventContentDescription: String?): String {
        val strings = LinkedHashSet<String>()
        eventText.forEach { addIfUseful(strings, it) }
        addIfUseful(strings, eventContentDescription)
        return strings.joinToString("\n").trim()
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) node.recycle()
    }

    private val WHITESPACE = Regex("\\s+")
    private val TIME_ONLY = Regex("^(?:[01]?\\d|2[0-3]):[0-5]\\d$")
    private val PLACEHOLDERS = setOf(
        "暂无内容",
        "正在加载",
        "加载中",
        "点击重试",
        "未命名",
    )
    private val NON_CONTENT_LABELS = setOf(
        "头像",
        "用户头像",
        "群聊头像",
        "图片",
        "图片消息",
        "语音",
        "语音消息",
        "表情",
        "视频消息",
        "文件消息",
    )
}
