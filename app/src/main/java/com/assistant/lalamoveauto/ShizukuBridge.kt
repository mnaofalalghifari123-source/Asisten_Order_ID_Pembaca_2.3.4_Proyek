package com.assistant.lalamoveauto

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max

enum class ShizukuState {
    NOT_INSTALLED,
    STOPPED,
    NO_PERMISSION,
    BINDING,
    SHELL_CONNECTED,
    CONNECTED
}

internal data class ShellCommandResult(val exitCode: Int, val stdout: String)

internal interface ShizukuShellRunner {
    fun runText(command: String, timeoutMs: Long = 3500L): ShellCommandResult?
    fun runBytes(command: String, timeoutMs: Long = 3500L): ByteArray?
}

object ShizukuBridge {
    const val REQUEST_CODE = 2301
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    internal const val BIND_TIMEOUT_MS = 2500L

    private val stateFlow = MutableStateFlow(ShizukuState.STOPPED)
    val state = stateFlow.asStateFlow()

    @Volatile
    private var readerService: IShizukuReaderService? = null
    private var initialized = false
    private var appContext: Context? = null

    @Volatile
    private var bindingStartedAtMs: Long = 0L

    @Volatile
    private var shellFallbackActive: Boolean = false

    @Volatile
    private var lastShellProbeMs: Long = 0L

    internal var clockMs: () -> Long = { SystemClock.uptimeMillis() }

    internal var shellRunner: ShizukuShellRunner = DefaultShizukuShellRunner

    private val binderReceivedListener by lazy {
        Shizuku.OnBinderReceivedListener { refreshAndBind() }
    }
    private val binderDeadListener by lazy {
        Shizuku.OnBinderDeadListener {
            readerService = null
            shellFallbackActive = false
            bindingStartedAtMs = 0L
            refreshAndBind()
        }
    }
    private val permissionListener by lazy {
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE && grantResult == PackageManager.PERMISSION_GRANTED) {
                refreshAndBind()
            } else {
                refreshStatusOnly()
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            readerService = IShizukuReaderService.Stub.asInterface(binder)
            if (readerService != null) {
                bindingStartedAtMs = 0L
                stateFlow.value = ShizukuState.CONNECTED
            } else {
                refreshStatusOnly()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            readerService = null
            refreshStatusOnly()
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        if (!initialized) {
            initialized = true
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionListener)
            } catch (_: Throwable) {
            }
        }
        refreshAndBind()
    }

    fun isUserServiceConnected(): Boolean = readerService?.asBinder()?.isBinderAlive == true

    fun isShellOnly(): Boolean = !isUserServiceConnected() && shellFallbackActive

    fun isConnected(): Boolean = isUserServiceConnected() || shellFallbackActive

    fun refreshStatusOnly() {
        val ctx = appContext
        if (ctx != null && !isShizukuInstalled(ctx)) {
            shellFallbackActive = false
            bindingStartedAtMs = 0L
            stateFlow.value = ShizukuState.NOT_INSTALLED
            return
        }
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!alive) {
            readerService = null
            shellFallbackActive = false
            bindingStartedAtMs = 0L
            stateFlow.value = ShizukuState.STOPPED
            return
        }
        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!granted) {
            readerService = null
            shellFallbackActive = false
            bindingStartedAtMs = 0L
            stateFlow.value = ShizukuState.NO_PERMISSION
            return
        }
        if (isUserServiceConnected()) {
            bindingStartedAtMs = 0L
            stateFlow.value = ShizukuState.CONNECTED
            return
        }
        if (shellFallbackActive) {
            stateFlow.value = ShizukuState.SHELL_CONNECTED
            return
        }
        val now = clockMs()
        if (bindingStartedAtMs == 0L) {
            bindingStartedAtMs = now
        } else if (now - bindingStartedAtMs >= BIND_TIMEOUT_MS) {
            if (probeShellFallback(force = false)) {
                stateFlow.value = ShizukuState.SHELL_CONNECTED
                return
            }
        }
        stateFlow.value = ShizukuState.BINDING
    }

    fun checkBindingTimeout() {
        if (stateFlow.value == ShizukuState.BINDING) {
            refreshAndBind()
        }
    }

    fun activateShellFallbackNow(): Boolean {
        refreshStatusOnly()
        if (stateFlow.value == ShizukuState.BINDING || stateFlow.value == ShizukuState.SHELL_CONNECTED) {
            if (probeShellFallback(force = true)) {
                stateFlow.value = ShizukuState.SHELL_CONNECTED
                return true
            }
        }
        return isConnected()
    }

    fun refreshAndBind() {
        refreshStatusOnly()
        if (stateFlow.value == ShizukuState.BINDING) {
            bindService()
        }
    }

    fun requestPermissionOrBind() {
        refreshStatusOnly()
        when (stateFlow.value) {
            ShizukuState.NO_PERMISSION -> {
                try {
                    Shizuku.requestPermission(REQUEST_CODE)
                } catch (_: Throwable) {
                }
            }
            ShizukuState.BINDING -> {
                bindService()
                if (!isUserServiceConnected() && probeShellFallback(force = true)) {
                    stateFlow.value = ShizukuState.SHELL_CONNECTED
                }
            }
            else -> Unit
        }
    }

    private fun probeShellFallback(force: Boolean): Boolean {
        if (shellFallbackActive) return true
        val now = clockMs()
        if (!force && now - lastShellProbeMs < 1500L) return false
        lastShellProbeMs = now
        val res = shellRunner.runText("echo shizuku_shell_ok", 2000L)
        if (res != null && res.exitCode == 0 && res.stdout.contains("shizuku_shell_ok")) {
            shellFallbackActive = true
            return true
        }
        return false
    }

    private fun bindService() {
        val ctx = appContext ?: return
        if (isUserServiceConnected()) {
            stateFlow.value = ShizukuState.CONNECTED
            return
        }
        if (bindingStartedAtMs == 0L) {
            bindingStartedAtMs = clockMs()
        }
        try {
            val args = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, ShizukuReaderService::class.java.name))
                .daemon(false)
                .processNameSuffix("shizuku_reader")
                .debuggable(false)
                .version(10)
            Shizuku.bindUserService(args, connection)
        } catch (_: Throwable) {
            if (probeShellFallback(force = true)) {
                stateFlow.value = ShizukuState.SHELL_CONNECTED
            }
        }
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    internal fun captureDriverFrame(targetPackage: String): DriverFrame? {
        val svc = readerService
        if (svc != null) {
            if (svc.asBinder().isBinderAlive) {
                try {
                    val raw = svc.dumpWindowTree(targetPackage)
                    if (raw.isNotBlank()) return parseFrameJson(raw)
                } catch (_: Throwable) {
                }
            } else {
                readerService = null
                refreshStatusOnly()
            }
        }
        if (!shellFallbackActive) return null
        val dumpCmd = "rm -f /data/local/tmp/asisten_lalamove_ui.xml; " +
            "(uiautomator dump --compressed /data/local/tmp/asisten_lalamove_ui.xml >/dev/null 2>&1 || " +
            "uiautomator dump /data/local/tmp/asisten_lalamove_ui.xml >/dev/null 2>&1) && " +
            "cat /data/local/tmp/asisten_lalamove_ui.xml"
        val res = shellRunner.runText(dumpCmd, 3500L) ?: return null
        if (res.stdout.isBlank()) return null
        return parseUiAutomatorXml(res.stdout, targetPackage)
    }

    internal fun classifyCardPayment(bounds: Box): PaymentMethod? {
        val svc = readerService
        if (svc != null && svc.asBinder().isBinderAlive) {
            try {
                return when (svc.classifyCardPayment(bounds.left, bounds.top, bounds.right, bounds.bottom)) {
                    1 -> PaymentMethod.CASH
                    2 -> PaymentMethod.NON_CASH
                    else -> null
                }
            } catch (_: Throwable) {
            }
        }
        if (!shellFallbackActive) return null
        val png = shellRunner.runBytes("screencap -p", 3500L) ?: return null
        if (png.isEmpty()) return null
        val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        return try {
            classifyBitmapCardPayment(bmp, bounds)
        } finally {
            bmp.recycle()
        }
    }

    internal fun classifyBitmapCardPayment(bmp: Bitmap, bounds: Box): PaymentMethod? {
        val width = bounds.width
        val height = bounds.height
        if (width < 80 || height < 60) return null
        val cropL = bounds.left.coerceIn(0, bmp.width - 1)
        val cropR = (bounds.left + (width * 0.24f).toInt()).coerceIn(cropL + 1, bmp.width)
        val cropT = (bounds.bottom - (height * 0.30f).toInt()).coerceIn(0, bmp.height - 1)
        val cropB = bounds.bottom.coerceIn(cropT + 1, bmp.height)
        if (cropR - cropL < 12 || cropB - cropT < 12) return null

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
        if (count < 18 || maxX <= minX || maxY <= minY) return null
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

        return when {
            aspect >= 1.40f && centerRatio >= 0.22f -> PaymentMethod.CASH
            rightMid > (rightTop + rightBot) * 0.85f && aspect < 1.42f -> PaymentMethod.NON_CASH
            aspect >= 1.42f -> PaymentMethod.CASH
            else -> PaymentMethod.NON_CASH
        }
    }

    internal fun tap(x: Float, y: Float): Boolean {
        val svc = readerService
        if (svc != null && svc.asBinder().isBinderAlive) {
            try {
                if (svc.tap(x, y)) return true
            } catch (_: Throwable) {
            }
        }
        if (!shellFallbackActive) return false
        val res = shellRunner.runText("input tap ${x.toInt()} ${y.toInt()}", 2000L)
        return res?.exitCode == 0
    }

    internal fun swipe(lane: SwipeLane, durationMs: Long): Boolean {
        val svc = readerService
        if (svc != null && svc.asBinder().isBinderAlive) {
            try {
                if (svc.swipe(lane.from, lane.y, lane.to, lane.y, durationMs)) return true
            } catch (_: Throwable) {
            }
        }
        if (!shellFallbackActive) return false
        val dur = durationMs.coerceIn(180L, 1200L)
        val res = shellRunner.runText(
            "input swipe ${lane.from.toInt()} ${lane.y.toInt()} ${lane.to.toInt()} ${lane.y.toInt()} $dur",
            2500L
        )
        return res?.exitCode == 0
    }

    internal fun parseUiAutomatorXml(xml: String, targetPackage: String): DriverFrame? {
        val xmlStart = xml.indexOf('<')
        if (xmlStart < 0) return null
        val cleanXml = xml.substring(xmlStart)
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Throwable) {
            }
            val builder = factory.newDocumentBuilder()
            val doc = builder.parse(InputSource(StringReader(cleanXml)))
            val rootElem = doc.documentElement ?: return null
            val targetBlocks = mutableListOf<VisibleBlock>()
            collectTargetBlocks(rootElem, targetPackage, targetBlocks)
            val block = when (targetBlocks.size) {
                0 -> return null
                1 -> targetBlocks.single()
                else -> {
                    val left = targetBlocks.minOf { it.bounds.left }
                    val top = targetBlocks.minOf { it.bounds.top }
                    val right = targetBlocks.maxOf { it.bounds.right }
                    val bottom = targetBlocks.maxOf { it.bounds.bottom }
                    VisibleBlock(
                        children = targetBlocks,
                        top = top,
                        bounds = Box(left, top, right, bottom)
                    )
                }
            }
            DriverFrame(window = 1, root = block, viaShizuku = true)
        } catch (_: Throwable) {
            null
        }
    }

    private fun collectTargetBlocks(
        element: Element,
        targetPackage: String,
        out: MutableList<VisibleBlock>
    ) {
        if (element.tagName == "node") {
            val pkg = element.getAttribute("package")
            if (pkg == targetPackage) {
                parseXmlElement(element, targetPackage, emptyList())?.let(out::add)
                return
            }
        }
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType == Node.ELEMENT_NODE) {
                collectTargetBlocks(child as Element, targetPackage, out)
            }
        }
    }

    private fun parseXmlElement(
        element: Element,
        targetPackage: String,
        path: List<Int>
    ): VisibleBlock? {
        val pkg = element.getAttribute("package")
        if (pkg.isNotEmpty() && pkg != targetPackage) return null
        if (element.getAttribute("password") == "true") return null

        val viewId = element.getAttribute("resource-id").substringAfterLast('/')
        val cls = element.getAttribute("class")
        val clickable = element.getAttribute("clickable") == "true"
        val enabled = element.getAttribute("enabled") != "false"
        val rect = parseXmlBounds(element.getAttribute("bounds"))
        val bounds = Box(rect.left, rect.top, rect.right, rect.bottom)

        val fields = listOf(element.getAttribute("text"), element.getAttribute("content-desc"))
            .filter { it.length <= 2048 }
            .flatMap { it.lines() }
            .map(OrderRules::normalize)
            .filter(String::isNotEmpty)
            .distinct()
            .map { Field(viewId, it) }

        val childBlocks = mutableListOf<VisibleBlock>()
        val childNodes = element.childNodes
        var childIdx = 0
        for (i in 0 until childNodes.length) {
            val child = childNodes.item(i)
            if (child.nodeType == Node.ELEMENT_NODE && (child as Element).tagName == "node") {
                parseXmlElement(child, targetPackage, path + childIdx)?.let(childBlocks::add)
                childIdx++
            }
        }

        if (fields.isEmpty() && childBlocks.isEmpty() && (bounds.width <= 0 || bounds.height <= 0)) {
            return null
        }

        return VisibleBlock(
            fields = fields,
            children = childBlocks,
            viewId = viewId,
            list = cls.endsWith("RecyclerView") || cls.endsWith("ListView"),
            item = false,
            interactive = clickable,
            top = bounds.top,
            path = path,
            bounds = bounds,
            enabled = enabled
        )
    }

    private fun parseXmlBounds(bounds: String): Rect {
        val nums = Regex("""\d+""").findAll(bounds).mapNotNull { it.value.toIntOrNull() }.toList()
        return if (nums.size == 4) Rect(nums[0], nums[1], nums[2], nums[3]) else Rect()
    }

    internal fun parseFrameJson(raw: String): DriverFrame? {
        val obj = JSONObject(raw)
        val windowId = obj.optInt("windowId", 1)
        val rootJson = obj.optJSONObject("root") ?: return null
        val rootBlock = parseBlockJson(rootJson)
        return DriverFrame(windowId, rootBlock)
    }

    private fun parseBlockJson(obj: JSONObject): VisibleBlock {
        val id = obj.optString("id", "")
        val textsArr = obj.optJSONArray("texts") ?: JSONArray()
        val fields = mutableListOf<Field>()
        for (i in 0 until textsArr.length()) {
            val normalized = OrderRules.normalize(textsArr.optString(i, ""))
            if (normalized.isNotEmpty()) fields.add(Field(id, normalized))
        }
        val childrenArr = obj.optJSONArray("children") ?: JSONArray()
        val children = mutableListOf<VisibleBlock>()
        for (i in 0 until childrenArr.length()) {
            childrenArr.optJSONObject(i)?.let { children.add(parseBlockJson(it)) }
        }
        val pathArr = obj.optJSONArray("path") ?: JSONArray()
        val path = List(pathArr.length()) { idx -> pathArr.optInt(idx) }
        val bounds = Box(
            obj.optInt("l", 0),
            obj.optInt("t", 0),
            obj.optInt("r", 0),
            obj.optInt("b", 0)
        )
        return VisibleBlock(
            fields = fields,
            children = children,
            viewId = id,
            list = obj.optBoolean("list", false),
            item = obj.optBoolean("item", false),
            interactive = obj.optBoolean("interactive", false),
            top = bounds.top,
            path = path,
            bounds = bounds,
            enabled = obj.optBoolean("enabled", true)
        )
    }

    internal fun resetForTest() {
        readerService = null
        shellFallbackActive = false
        bindingStartedAtMs = 0L
        lastShellProbeMs = 0L
        stateFlow.value = ShizukuState.STOPPED
        clockMs = { SystemClock.uptimeMillis() }
        shellRunner = DefaultShizukuShellRunner
    }
}

private object DefaultShizukuShellRunner : ShizukuShellRunner {
    private fun startRemoteProcess(command: String): Process? {
        return try {
            val method = Shizuku::class.java.getMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process
        } catch (_: Throwable) {
            null
        }
    }

    override fun runText(command: String, timeoutMs: Long): ShellCommandResult? {
        val proc = startRemoteProcess(command) ?: return null
        return try {
            val outBuffer = ByteArrayOutputStream()
            val readerThread = Thread {
                try {
                    proc.inputStream.copyTo(outBuffer)
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroy()
                return null
            }
            readerThread.join(300L)
            val exitCode = proc.exitValue()
            ShellCommandResult(exitCode, outBuffer.toString("UTF-8"))
        } catch (_: Throwable) {
            try { proc.destroy() } catch (_: Throwable) {}
            null
        }
    }

    override fun runBytes(command: String, timeoutMs: Long): ByteArray? {
        val proc = startRemoteProcess(command) ?: return null
        return try {
            val outBuffer = ByteArrayOutputStream()
            val readerThread = Thread {
                try {
                    proc.inputStream.copyTo(outBuffer)
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroy()
                return null
            }
            readerThread.join(300L)
            if (proc.exitValue() != 0) return null
            outBuffer.toByteArray()
        } catch (_: Throwable) {
            try { proc.destroy() } catch (_: Throwable) {}
            null
        }
    }
}
