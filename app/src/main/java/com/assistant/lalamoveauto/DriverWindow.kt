package com.assistant.lalamoveauto

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal data class DriverFrame(val window: Int, val root: VisibleBlock, val viaShizuku: Boolean = false)
internal class IncompleteTree : RuntimeException()

@Suppress("DEPRECATION")
internal class DriverWindow(
    private val service: AccessibilityService,
    private val target: String,
    private val nowMs: () -> Long = SystemClock::uptimeMillis
) {
    private val power = requireNotNull(service.getSystemService(PowerManager::class.java))
    private val lock = requireNotNull(service.getSystemService(KeyguardManager::class.java))
    private val displays = requireNotNull(service.getSystemService(DisplayManager::class.java))

    fun unlocked() = power.isInteractive && !lock.isKeyguardLocked

    private fun rect(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen).let {
        Box(it.left, it.top, it.right, it.bottom)
    }

    fun display(): Box? {
        val display = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val size = Point()
        display.getRealSize(size)
        return Box(0, 0, size.x, size.y)
    }

    private fun focused(): AccessibilityNodeInfo? {
        if (!unlocked()) return null
        val active = service.rootInActiveWindow
        if (active?.packageName?.toString() == target) return active
        var hadReadableRoot = active != null
        active?.recycle()

        val windows = service.windows
        try {
            val ranked = windows.sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.isFocused || it.isActive }
                    .thenByDescending { it.layer }
            )
            for (window in ranked) {
                val root = window.root ?: continue
                hadReadableRoot = true
                if (root.packageName?.toString() == target &&
                    (window.isFocused || window.isActive || root.isVisibleToUser)) return root
                root.recycle()
            }
            if (!hadReadableRoot && windows.isNotEmpty()) throw IncompleteTree()
            return null
        } finally { windows.forEach { it.recycle() } }
    }

    fun capture(): DriverFrame? {
        if (!unlocked()) return null
        if (ShizukuBridge.isConnected()) {
            val shizukuFrame = ShizukuBridge.captureDriverFrame(target)
            if (shizukuFrame != null) return shizukuFrame.copy(viaShizuku = true)
        }
        val root = focused() ?: return null
        try {
            val data = Snapshot(screen = display()).read(root) ?: throw IncompleteTree()
            return DriverFrame(root.windowId, data, viaShizuku = false)
        } finally { root.recycle() }
    }

    private fun locate(root: AccessibilityNodeInfo, path: List<Int>): AccessibilityNodeInfo? {
        var node = AccessibilityNodeInfo.obtain(root)
        for (index in path) {
            val next = node.getChild(index)
            node.recycle()
            node = next ?: return null
        }
        return node
    }

    private fun isActiveDriverFrame(frame: DriverFrame): Boolean {
        val active = service.rootInActiveWindow ?: return false
        return try {
            active.windowId == frame.window && active.packageName?.toString() == target
        } finally { active.recycle() }
    }

    fun open(frame: DriverFrame, card: OrderCard, options: Options): Boolean {
        if (frame.viaShizuku && ShizukuBridge.isConnected()) {
            val targetBlock = card.block.walk().lastOrNull {
                it.enabled && it.bounds.width > 0 && it.bounds.height > 0 &&
                    it.fields.any { field -> OrderRules.immediate(field.value) }
            } ?: card.block.takeIf { it.enabled && it.bounds.width > 0 && it.bounds.height > 0 } ?: return false
            val x = targetBlock.bounds.x(0.5f)
            val y = targetBlock.bounds.y(0.5f)
            val point = SwipeLane(x, x, y, 0f)
            if (FloatingWidgetService.covers(point.envelope)) return false
            return ShizukuBridge.tap(x, y)
        }

        val root = focused() ?: return false
        try {
            if (root.windowId != frame.window || !root.isVisibleToUser) return false
            val row = locate(root, card.block.path) ?: return false
            try {
                if (!row.refresh()) return false
                val fresh = Snapshot(budgetMs = 500L, screen = display()).read(row) ?: return false
                val paymentResolver: ((VisibleBlock) -> PaymentMethod?)? =
                    if (ShizukuBridge.isConnected()) { blk -> ShizukuBridge.classifyCardPayment(blk.bounds) } else null
                val visualPay = if (options.paymentFilter != PaymentFilter.ALL &&
                    OrderRules.payment(fresh.allFields()) == null) {
                    paymentResolver?.invoke(fresh)
                } else null
                if (OrderIdentity.from(fresh).key != card.identity.key ||
                    ScreenOrderCheck.evaluate(fresh, options, visualPay) != ReadingVerdict.MATCH) return false
                val clickable = if (fresh.interactive) fresh else fresh.walk().filter {
                    it.interactive && it.enabled &&
                        (it.allFields().any { field -> OrderRules.immediate(field.value) } ||
                         (fresh.bounds.width > 0 && it.bounds.width >= fresh.bounds.width * 0.85 &&
                          it.bounds.height >= fresh.bounds.height * 0.8))
                }.firstOrNull()
                if (clickable != null) {
                    val button = locate(row, clickable.path) ?: return false
                    try {
                        if (button.packageName?.toString() == target && button.isVisibleToUser && button.isEnabled) {
                            val bounds = rect(button)
                            val center = SwipeLane(bounds.x(0.5f), bounds.x(0.5f), bounds.y(0.5f), 0f)
                            if (button.isClickable && (isActiveDriverFrame(frame) || permitsSwipe(frame, center)) &&
                                button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                        }
                    } finally { button.recycle() }
                }
                val targetBlock = fresh.walk().lastOrNull {
                    it.enabled && it.bounds.width > 0 && it.bounds.height > 0 &&
                        it.fields.any { field -> OrderRules.immediate(field.value) }
                } ?: fresh.takeIf { it.enabled && it.bounds.width > 0 && it.bounds.height > 0 } ?: return false
                val x = targetBlock.bounds.x(0.5f)
                val y = targetBlock.bounds.y(0.5f)
                val point = SwipeLane(x, x, y, 0f)
                if (!fresh.enabled || !fresh.bounds.contains(x, y) || !permitsSwipe(frame, point)) return false
                val tap = Path().apply { moveTo(x, y) }
                return service.dispatchGesture(GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(tap, 0L, 70L)).build(), null, null)
            } finally { row.recycle() }
        } finally { root.recycle() }
    }

    fun permitsSwipe(frame: DriverFrame, lane: SwipeLane): Boolean {
        if (FloatingWidgetService.covers(lane.envelope)) return false
        if (frame.viaShizuku) {
            val scr = display() ?: return true
            return lane.inside(scr)
        }
        val root = focused() ?: return false
        try {
            if (root.windowId != frame.window || !root.isVisibleToUser || !lane.inside(rect(root))) return false
            val windows = service.windows
            if (windows.isEmpty()) return true
            try {
                val current = windows.firstOrNull { it.id == frame.window } ?: return true
                if (current.type != AccessibilityWindowInfo.TYPE_APPLICATION) return false
                if (Build.VERSION.SDK_INT >= 30 && current.displayId != Display.DEFAULT_DISPLAY) return false
                return windows.none { other ->
                    if (other.id == current.id || other.layer <= current.layer) return@none false
                    if (Build.VERSION.SDK_INT >= 30 && other.displayId != current.displayId) return@none false
                    val blocksTouch = other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        other.type == AccessibilityWindowInfo.TYPE_APPLICATION
                    if (!blocksTouch) return@none false
                    Rect().also(other::getBoundsInScreen).let { bounds ->
                        lane.envelope.intersects(Box(bounds.left, bounds.top, bounds.right, bounds.bottom))
                    }
                }
            } finally { windows.forEach { it.recycle() } }
        } finally { root.recycle() }
    }

    private inner class Snapshot(budgetMs: Long = 1500L, private val screen: Box? = null) {
        private val deadline = nowMs() + budgetMs
        private var visits = 0

        fun read(node: AccessibilityNodeInfo, path: List<Int> = emptyList()): VisibleBlock? {
            if (++visits > 5000 || path.size > 128 || nowMs() >= deadline) throw IncompleteTree()
            if (node.packageName?.toString() != target || node.isPassword || node.isEditable) return null
            val visible = node.isVisibleToUser
            if (!visible) return null
            val bounds = rect(node)
            if (screen != null && screen.width > 0 && screen.height > 0 &&
                bounds.width > 0 && bounds.height > 0 && !bounds.intersects(screen)) {
                return null
            }
            val children = mutableListOf<VisibleBlock>()
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { read(child, path + i)?.let(children::add) } finally { child.recycle() }
            }
            val id = node.viewIdResourceName.orEmpty().substringAfterLast('/')
            val fields = listOfNotNull(node.text, node.contentDescription)
                .filter { it.length <= 2048 }.flatMap { it.lines() }.map(OrderRules::normalize)
                .filter(String::isNotEmpty).distinct().map { Field(id, it) }
            val block = VisibleBlock(fields, children, id,
                node.collectionInfo != null || node.className?.toString()?.endsWith("RecyclerView") == true,
                node.collectionItemInfo != null, visible && node.isClickable, bounds.top, path, bounds, node.isEnabled)
            if (nowMs() >= deadline) throw IncompleteTree()
            return block
        }
    }
}
