package com.assistant.lalamoveauto

import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Xml
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import kotlin.math.max
import kotlin.system.exitProcess

class ShizukuReaderService : IShizukuReaderService.Stub() {
    private val automationThread = HandlerThread("ShizukuUiAutomation").apply { start() }
    private var uiAutomation: UiAutomation? = null
    private var automationConnection: Any? = null
    private var lastConnectAttemptMs = 0L

    init {
        ensureAutomation()
    }

    @Synchronized
    private fun ensureAutomation(): UiAutomation? {
        uiAutomation?.let { return it }
        val now = SystemClock.uptimeMillis()
        if (now - lastConnectAttemptMs < 2000L) return null
        lastConnectAttemptMs = now
        return try {
            val connClass = Class.forName("android.app.UiAutomationConnection")
            val conn = connClass.getConstructor().newInstance()
            val iConnClass = Class.forName("android.app.IUiAutomationConnection")

            val uaCtor = UiAutomation::class.java.getConstructor(
                android.os.Looper::class.java,
                iConnClass
            )
            val ua = uaCtor.newInstance(automationThread.looper, conn)

            // FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1 agar layanan aksesibilitas tetap aktif
            val flags = 1
            val connectWithFlags = UiAutomation::class.java.methods.firstOrNull {
                it.name == "connect" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (connectWithFlags != null) {
                connectWithFlags.invoke(ua, flags)
            } else {
                UiAutomation::class.java.getMethod("connect").invoke(ua)
            }
            automationConnection = conn
            uiAutomation = ua
            ua
        } catch (_: Throwable) {
            null
        }
    }

    override fun dumpWindowTree(targetPackage: String): String {
        val ua = ensureAutomation()
        if (ua != null) {
            val json = dumpFromUiAutomation(ua, targetPackage)
            if (json.isNotEmpty()) return json
        }
        return dumpFromXmlCommand(targetPackage)
    }

    private fun dumpFromUiAutomation(ua: UiAutomation, targetPackage: String): String {
        return try {
            val active = ua.rootInActiveWindow
            if (active != null && active.packageName?.toString() == targetPackage) {
                return try {
                    val rootObj = serializeNode(active, targetPackage, emptyList(), 0) ?: return ""
                    JSONObject().apply {
                        put("windowId", active.windowId)
                        put("source", "uiautomation")
                        put("root", rootObj)
                    }.toString()
                } finally {
                    active.recycle()
                }
            }
            active?.recycle()

            val windows = ua.windows ?: return ""
            try {
                val ranked = windows.sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { it.isFocused || it.isActive }
                        .thenByDescending { it.layer }
                )
                for (win in ranked) {
                    val root = win.root ?: continue
                    try {
                        if (root.packageName?.toString() == targetPackage &&
                            (win.isFocused || win.isActive || root.isVisibleToUser)
                        ) {
                            val rootObj = serializeNode(root, targetPackage, emptyList(), 0) ?: continue
                            return JSONObject().apply {
                                put("windowId", root.windowId)
                                put("source", "uiautomation")
                                put("root", rootObj)
                            }.toString()
                        }
                    } finally {
                        root.recycle()
                    }
                }
                ""
            } finally {
                windows.forEach { it.recycle() }
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun serializeNode(
        node: AccessibilityNodeInfo,
        targetPackage: String,
        path: List<Int>,
        depth: Int
    ): JSONObject? {
        if (depth > 96) return null
        if (node.packageName?.toString() != targetPackage || node.isPassword || node.isEditable) return null
        val visible = node.isVisibleToUser
        val bounds = Rect().also(node::getBoundsInScreen)
        if (!visible && node.childCount == 0) return null

        val childrenArr = JSONArray()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                serializeNode(child, targetPackage, path + i, depth + 1)?.let { childrenArr.put(it) }
            } finally {
                child.recycle()
            }
        }
        if (!visible && childrenArr.length() == 0) return null

        val viewId = node.viewIdResourceName.orEmpty().substringAfterLast('/')
        val texts = JSONArray()
        if (visible) {
            listOfNotNull(node.text, node.contentDescription)
                .filter { it.length <= 2048 }
                .flatMap { it.lines() }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .forEach { texts.put(it) }
        }

        val pathArr = JSONArray()
        path.forEach { pathArr.put(it) }

        return JSONObject().apply {
            put("id", viewId)
            put("texts", texts)
            put("list", node.collectionInfo != null || node.className?.toString()?.endsWith("RecyclerView") == true)
            put("item", node.collectionItemInfo != null)
            put("interactive", visible && node.isClickable)
            put("enabled", node.isEnabled)
            put("l", bounds.left)
            put("t", bounds.top)
            put("r", bounds.right)
            put("b", bounds.bottom)
            put("path", pathArr)
            put("children", childrenArr)
        }
    }

    private fun dumpFromXmlCommand(targetPackage: String): String {
        val outFile = File("/data/local/tmp/asisten_lalamove_ui.xml")
        return try {
            if (outFile.exists()) outFile.delete()
            val proc = Runtime.getRuntime().exec(arrayOf("uiautomator", "dump", "--compressed", outFile.absolutePath))
            proc.waitFor()
            if (!outFile.exists() || outFile.length() == 0L) return ""
            val rootObj = FileInputStream(outFile).use { stream ->
                parseXmlHierarchy(stream, targetPackage)
            } ?: return ""
            JSONObject().apply {
                put("windowId", 1)
                put("source", "xml")
                put("root", rootObj)
            }.toString()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun parseXmlHierarchy(stream: FileInputStream, targetPackage: String): JSONObject? {
        val parser = Xml.newPullParser()
        parser.setInput(stream, "UTF-8")
        val stack = ArrayDeque<JSONObject>()
        var rootFound: JSONObject? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "node") {
                val pkg = parser.getAttributeValue(null, "package").orEmpty()
                val text = parser.getAttributeValue(null, "text").orEmpty()
                val desc = parser.getAttributeValue(null, "content-desc").orEmpty()
                val resId = parser.getAttributeValue(null, "resource-id").orEmpty().substringAfterLast('/')
                val cls = parser.getAttributeValue(null, "class").orEmpty()
                val clickable = parser.getAttributeValue(null, "clickable") == "true"
                val enabled = parser.getAttributeValue(null, "enabled") != "false"
                val boundsStr = parser.getAttributeValue(null, "bounds").orEmpty()
                val rect = parseBounds(boundsStr)

                val texts = JSONArray()
                listOf(text, desc).flatMap { it.lines() }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    .forEach { texts.put(it) }

                val obj = JSONObject().apply {
                    put("pkg", pkg)
                    put("id", resId)
                    put("texts", texts)
                    put("list", cls.endsWith("RecyclerView") || cls.endsWith("ListView"))
                    put("item", false)
                    put("interactive", clickable)
                    put("enabled", enabled)
                    put("l", rect.left)
                    put("t", rect.top)
                    put("r", rect.right)
                    put("b", rect.bottom)
                    put("path", JSONArray())
                    put("children", JSONArray())
                }
                if (stack.isNotEmpty()) {
                    stack.last().getJSONArray("children").put(obj)
                }
                stack.addLast(obj)
                if (pkg == targetPackage && rootFound == null) {
                    rootFound = obj
                }
            } else if (event == XmlPullParser.END_TAG && parser.name == "node") {
                if (stack.isNotEmpty()) stack.removeLast()
            }
            event = parser.next()
        }
        return rootFound
    }

    private fun parseBounds(bounds: String): Rect {
        val nums = Regex("""\d+""").findAll(bounds).mapNotNull { it.value.toIntOrNull() }.toList()
        return if (nums.size == 4) Rect(nums[0], nums[1], nums[2], nums[3]) else Rect()
    }

    /**
     * Mengklasifikasikan ikon pembayaran di pojok kiri bawah kartu order:
     * 0 = belum terbaca, 1 = Tunai (ikon uang kertas), 2 = Non-Tunai (ikon dompet).
     */
    override fun classifyCardPayment(left: Int, top: Int, right: Int, bottom: Int): Int {
        val width = right - left
        val height = bottom - top
        if (width < 80 || height < 60) return 0
        val bmp = captureBitmap() ?: return 0
        return try {
            val cropL = left.coerceIn(0, bmp.width - 1)
            val cropR = (left + (width * 0.24f).toInt()).coerceIn(cropL + 1, bmp.width)
            val cropT = (bottom - (height * 0.30f).toInt()).coerceIn(0, bmp.height - 1)
            val cropB = bottom.coerceIn(cropT + 1, bmp.height)
            if (cropR - cropL < 12 || cropB - cropT < 12) return 0

            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            var count = 0

            for (y in cropT until cropB) {
                for (x in cropL until cropR) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    if (r > 185 && g in 75..175 && b < 105 && (r - b) > 95) {
                        if (x < minX) minX = x
                        if (y < minY) minY = y
                        if (x > maxX) maxX = x
                        if (y > maxY) maxY = y
                        count++
                    }
                }
            }
            if (count < 18 || maxX <= minX || maxY <= minY) return 0
            val iw = (maxX - minX + 1).toFloat()
            val ih = (maxY - minY + 1).toFloat()
            val aspect = iw / ih

            var centerOrange = 0
            var centerTotal = 0
            val cL = minX + (iw * 0.33f).toInt()
            val cR = max(cL + 1, minX + (iw * 0.67f).toInt())
            val cT = minY + (ih * 0.33f).toInt()
            val cB = max(cT + 1, minY + (ih * 0.67f).toInt())
            for (y in cT until cB) {
                for (x in cL until cR) {
                    val c = bmp.getPixel(x, y)
                    val isOrange = Color.red(c) > 185 && Color.green(c) in 75..175 && Color.blue(c) < 105
                    if (isOrange) centerOrange++
                    centerTotal++
                }
            }
            val centerRatio = if (centerTotal > 0) centerOrange.toFloat() / centerTotal else 0f

            var rightTop = 0
            var rightMid = 0
            var rightBot = 0
            val rStart = minX + (iw * 0.78f).toInt()
            for (y in minY..maxY) {
                val relY = (y - minY) / ih
                for (x in rStart..maxX) {
                    val c = bmp.getPixel(x, y)
                    val isOrange = Color.red(c) > 185 && Color.green(c) in 75..175 && Color.blue(c) < 105
                    if (isOrange) {
                        when {
                            relY < 0.33f -> rightTop++
                            relY < 0.67f -> rightMid++
                            else -> rightBot++
                        }
                    }
                }
            }

            when {
                aspect >= 1.40f && centerRatio >= 0.22f -> 1
                rightMid > (rightTop + rightBot) * 0.85f && aspect < 1.42f -> 2
                aspect >= 1.42f -> 1
                else -> 2
            }
        } catch (_: Throwable) {
            0
        } finally {
            bmp.recycle()
        }
    }

    private fun captureBitmap(): Bitmap? {
        val ua = ensureAutomation()
        if (ua != null) {
            try {
                val shot = ua.takeScreenshot()
                if (shot != null) return shot
            } catch (_: Throwable) {
            }
        }
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("screencap", "-p"))
            val bmp = BitmapFactory.decodeStream(proc.inputStream)
            proc.waitFor()
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    override fun tap(x: Float, y: Float): Boolean {
        val ua = ensureAutomation()
        if (ua != null && injectTap(ua, x, y)) return true
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("input", "tap", x.toInt().toString(), y.toInt().toString()))
            proc.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val ua = ensureAutomation()
        if (ua != null && injectSwipe(ua, x1, y1, x2, y2, durationMs)) return true
        return try {
            val dur = durationMs.coerceIn(180L, 1200L).toString()
            val proc = Runtime.getRuntime().exec(
                arrayOf("input", "swipe", x1.toInt().toString(), y1.toInt().toString(), x2.toInt().toString(), y2.toInt().toString(), dur)
            )
            proc.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun injectTap(ua: UiAutomation, x: Float, y: Float): Boolean {
        return try {
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val ok1 = ua.injectInputEvent(down, true)
            SystemClock.sleep(45L)
            val ok2 = ua.injectInputEvent(up, true)
            down.recycle()
            up.recycle()
            ok1 && ok2
        } catch (_: Throwable) {
            false
        }
    }

    private fun injectSwipe(ua: UiAutomation, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        return try {
            val downTime = SystemClock.uptimeMillis()
            val steps = 16
            val stepDelay = (durationMs.coerceIn(220L, 900L) / steps).coerceAtLeast(10L)
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            if (!ua.injectInputEvent(down, true)) {
                down.recycle()
                return false
            }
            down.recycle()

            for (i in 1..steps) {
                SystemClock.sleep(stepDelay)
                val t = i.toFloat() / steps
                val curX = x1 + (x2 - x1) * t
                val curY = y1 + (y2 - y1) * t
                val evTime = SystemClock.uptimeMillis()
                val move = MotionEvent.obtain(downTime, evTime, MotionEvent.ACTION_MOVE, curX, curY, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                ua.injectInputEvent(move, true)
                move.recycle()
            }

            val upTime = SystemClock.uptimeMillis()
            val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x2, y2, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val ok = ua.injectInputEvent(up, true)
            up.recycle()
            ok
        } catch (_: Throwable) {
            false
        }
    }

    override fun destroy() {
        try {
            uiAutomation?.let { ua ->
                UiAutomation::class.java.getMethod("disconnect").invoke(ua)
            }
        } catch (_: Throwable) {
        }
        automationThread.quitSafely()
        exitProcess(0)
    }
}
