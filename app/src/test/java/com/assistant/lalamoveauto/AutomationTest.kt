package com.assistant.lalamoveauto

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Answers
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when` as whenever

@Suppress("DEPRECATION")
class AutomationTest {
    private val display = Box(0, 0, 1000, 2000)
    private val track = Box(60, 1680, 940, 1800)
    private val options = Options(minimumFare = 40000, fleet = "Motor")
    private fun text(value: String, id: String = "", bounds: Box = display) =
        VisibleBlock(fields = listOf(Field(id, value)), viewId = id, bounds = bounds)
    private fun order(id: String, fare: String = "Rp40.000", fleet: String = "Motor") =
        VisibleBlock(children = listOf(text("Ambil Sekarang (~2 km)"), text("Prioritas"),
            text("ID Order: $id"), text(fare, "order_price"), text(fleet, "vehicle_type")),
            item = true, interactive = true, bounds = display)
    private fun cards(vararg items: VisibleBlock) = ScreenOrderCheck.inspect(
        VisibleBlock(children = items.toList(), list = true, bounds = display), options).cards

    @Test fun pricesUseRupiahAndExcludeBonuses() {
        assertEquals(40000L, OrderRules.rupiah("Rp 40.000,00"))
        assertEquals(40000L, OrderRules.rupiah("IDR 40000"))
        assertNull(OrderRules.rupiah("Rp1,5"))
        assertNull(OrderRules.rupiah("Rp40.000–60.000"))
        assertNull(OrderRules.fare(listOf(Field("bonus_price", "Rp99.000"))))
        assertNull(OrderRules.fare(listOf(Field("", "Bonus"), Field("", "Rp99.000"))))
        assertNull(OrderRules.fare(listOf(Field("price", "Rp30.000"), Field("price", "Rp80.000"))))
        assertEquals(30000L, OrderRules.fare(listOf(Field("order_price", "Rp30.000"), Field("bonus", "Rp90.000"))))
    }

    @Test fun filtersArePerCardAndMissingValuesDoNotPass() {
        val rows = cards(order("A100", "Rp39.999"), order("A101", fleet = "Van"), order("A102"),
            order("A103", "Belum tersedia"), order("A104", fleet = ""))
        assertEquals(listOf(ReadingVerdict.FARE, ReadingVerdict.FLEET, ReadingVerdict.MATCH,
            ReadingVerdict.NO_FARE, ReadingVerdict.NO_FLEET), rows.map { it.verdict })
        assertEquals("a102", OrderCycle().next(rows, 0)!!.identity.id)
    }

    @Test fun openDetailSettleDispatchAndSuppressRepeatedOrder() {
        val card = cards(order("JOB123")).single()
        val cycle = OrderCycle()
        cycle.opened(card, options, 0, 500, true)
        assertNull(cycle.next(listOf(card), 0))
        assertFalse(cycle.detailReady(card.identity, 200))
        assertFalse(cycle.detailReady(card.identity, 699))
        assertTrue(cycle.detailReady(card.identity, 700))
        cycle.gesture(700, true)
        cycle.tick(4699, options)
        assertTrue(cycle.stage is OrderCycle.Stage.Cooldown)
        cycle.tick(4700, options)
        assertEquals(OrderCycle.Stage.Scan, cycle.stage)
        assertNull(cycle.next(listOf(card), 31000))
        assertNotNull(cycle.next(cards(order("JOB124")), 31000))
    }

    @Test fun wrongOrderTimeoutAndFilterEditsInvalidatePendingSwipe() {
        val card = cards(order("JOB123")).single()
        val cycle = OrderCycle()
        cycle.opened(card, options, 0, 350, true)
        val other = cards(order("JOB999")).single()
        assertFalse(cycle.detailReady(other.identity, 500))
        assertFalse(cycle.detailReady(other.identity, 1000))
        cycle.tick(5000, options)
        assertEquals(OrderCycle.Stage.Scan, cycle.stage)
        cycle.opened(card, options, 6000, 350, true)
        cycle.tick(6100, options.copy(minimumFare = 80000))
        assertEquals(OrderCycle.Stage.Scan, cycle.stage)
        assertFalse(cycle.detailReady(card.identity, 6800))
    }

    @Test fun newDetailMustSettleAgainAfterScreenChanges() {
        val card = cards(order("ABC123")).single()
        val cycle = OrderCycle()
        cycle.opened(card, options, 0, 350, true)
        assertFalse(cycle.detailReady(card.identity, 150))
        cycle.lostDetail()
        assertFalse(cycle.detailReady(card.identity, 700))
        assertTrue(cycle.detailReady(card.identity, 1050))
    }

    @Test fun duplicateFaresNeedAnotherIdentifier() {
        val card = cards(order("ABC123")).single()
        val cycle = OrderCycle()
        cycle.opened(card, options, 0, 350, false)
        val fareOnly = OrderIdentity.from(text("Rp40.000"))
        assertFalse(cycle.detailReady(fareOnly, 0))
        assertFalse(cycle.detailReady(fareOnly, 500))
    }

    @Test fun labelInsideTrackUsesTrackAndRespectsDisabledControl() {
        for (label in listOf("Geser", "Geser untuk mengambil order", "Ambil pesanan", "Terima   PESANAN", "Ambil Order", "Ambil", "Terima")) {
            val caption = text(label, bounds = Box(410, 1700, 590, 1780))
            fun screen(enabled: Boolean) = VisibleBlock(bounds = display, children = listOf(
                text("Detail pesanan"), VisibleBlock(bounds = track, interactive = true, enabled = enabled,
                    children = listOf(caption))))
            val control = SwipeControl.find(screen(true))
            assertEquals(track, control.bar)
            assertTrue(control.lane(display, display, true)!!.inside(track))
            assertNull(SwipeControl.find(screen(false)).lane(display, display, true))
        }
    }

    @Test fun listAndUnknownScreenCannotTriggerCoordinateFallback() {
        val hidden = SwipeControl(false, null)
        val lane = hidden.lane(display, display, true)!!
        assertEquals(150f, lane.from, 0.001f)
        assertEquals(880f, lane.to, 0.001f)
        assertEquals(1800f, lane.y, 0.001f)
        assertNull(hidden.lane(display, display, false))
        assertNull(hidden.lane(display, Box(0, 0, 1000, 1280), true))
        val ambiguous = VisibleBlock(children = listOf(order("A200"), text("Ambil")), list = true, bounds = display)
        assertFalse(ScreenOrderCheck.inspect(ambiguous, options).detail)
    }

    @Test fun sharedPickupDoesNotOverrideChangedDestination() {
        fun address(to: String) = OrderIdentity.from(VisibleBlock(children = listOf(
            text("Pickup: Jl. Merdeka"), text("Tujuan: $to"), text("Rp40.000"))))
        assertFalse(address("Bandung").agreesWith(address("Cimahi")))
        assertTrue(address("Bandung").agreesWith(address("Bandung")))
    }

    @Test fun singleListCardWithActionAndDetailLabelRemainsAList() {
        val page = VisibleBlock(bounds = display, list = true, children = listOf(
            order("ONE123"), text("Detail pesanan"), text("Terima")))
        assertFalse(ScreenOrderCheck.inspect(page, options).detail)
    }

    @Test fun manualAndAutomaticFiltersAgreeOnFareAndFleet() {
        assertEquals(CheckResult.FARE, ManualCheck.evaluate(options, true, OrderMode.PRIORITAS_ONLY,
            "2", "", "39500", "Motor"))
        assertEquals(CheckResult.MATCH, ManualCheck.evaluate(options, true, OrderMode.PRIORITAS_ONLY,
            "2", "", "Rp40.000", "motor"))
        assertTrue(ScreenOrderCheck.conflicts(order("ABC123", "Rp39.999"), options))
        assertTrue(ScreenOrderCheck.conflicts(order("ABC123", fleet = "Van"), options))
    }

    private val driverPackage = "com.lalamove.global.driver.sea"

    private fun service(): AccessibilityService {
        val result = mock(AccessibilityService::class.java)
        val power = mock(PowerManager::class.java)
        val keyguard = mock(KeyguardManager::class.java)
        val displays = mock(DisplayManager::class.java)
        whenever(power.isInteractive).thenReturn(true)
        whenever(result.getSystemService(PowerManager::class.java)).thenReturn(power)
        whenever(result.getSystemService(KeyguardManager::class.java)).thenReturn(keyguard)
        whenever(result.getSystemService(DisplayManager::class.java)).thenReturn(displays)
        return result
    }

    private fun node(
        value: String = "", owner: String = driverPackage, visible: Boolean = true,
        children: List<AccessibilityNodeInfo> = emptyList(), className: String = "android.view.View",
        windowId: Int = 8, childRead: (Int) -> Unit = {}
    ): AccessibilityNodeInfo = mock(AccessibilityNodeInfo::class.java) { call ->
        when (call.method.name) {
            "getText" -> value
            "getPackageName" -> owner
            "isVisibleToUser" -> visible
            "isEnabled" -> true
            "getWindowId" -> windowId
            "getClassName" -> className
            "getChildCount" -> children.size
            "getChild" -> {
                val index = call.getArgument<Int>(0)
                childRead(index)
                children[index]
            }
            else -> Answers.RETURNS_DEFAULTS.answer(call)
        }
    }

    private fun window(root: AccessibilityNodeInfo, layer: Int, focused: Boolean = false,
                       active: Boolean = false): AccessibilityWindowInfo {
        val window = mock(AccessibilityWindowInfo::class.java)
        whenever(window.root).thenReturn(root)
        whenever(window.layer).thenReturn(layer)
        whenever(window.isFocused).thenReturn(focused)
        whenever(window.isActive).thenReturn(active)
        return window
    }

    private fun capture(driver: DriverWindow): DriverFrame? =
        mockConstruction(Rect::class.java).use { driver.capture() }

    @Test fun realCaptureReadsCardAfter1200NodesAndKeepsOriginalChildIndex() {
        val row = node(children = listOf("(~800 m) Pesanan Segera", "Barang", "Reguler",
            "Jl. Mawar", "Jl. Melati", "Motor", "Rp18.300 + 1.957").map { node(it) })
        val children = List(1200) { index -> node(visible = index % 10 != 0) } + row
        var elapsed = 0L
        val root = node(children = children, className = "androidx.recyclerview.widget.RecyclerView") { index ->
            if (index == 900) elapsed = 1000L
        }
        val service = service()
        whenever(service.rootInActiveWindow).thenReturn(root)
        val frame = capture(DriverWindow(service, driverPackage) { elapsed })!!
        assertTrue(frame.root.walk().count() > 1000)
        val policy = Options(distanceKm = 5, fleet = "Motor", minimumFare = 18300)
        val card = ScreenOrderCheck.inspect(frame.root, policy).cards.single()
        assertEquals(listOf(1200), card.block.path)
        assertEquals(ReadingVerdict.MATCH, card.verdict)
        assertEquals(18300L, card.identity.fare)
        assertEquals(card, OrderCycle().next(listOf(card), 0))
        verify(service, never()).windows
        verify(children.first()).recycle()
        verify(row).recycle()
        verify(root).recycle()
    }

    @Test fun verificationAllows300msAndRejectsAReusedCardWithDifferentFare() {
        val service = service()
        var elapsed = 0L
        var chargeVerification = false
        val fare = node("Rp18.300 + 1.957")
        val row = node(children = listOf(node("(~800 m) Pesanan Segera"), node("Barang"),
            node("Reguler"), node("Motor"), fare)) { index ->
            if (chargeVerification && index == 1) elapsed += 300L
        }
        whenever(row.refresh()).thenReturn(true)
        whenever(row.isClickable).thenReturn(true)
        whenever(row.performAction(AccessibilityNodeInfo.ACTION_CLICK)).thenReturn(true)
        val root = node(children = listOf(row), className = "androidx.recyclerview.widget.RecyclerView")
        whenever(service.rootInActiveWindow).thenReturn(root)
        val driver = DriverWindow(service, driverPackage) { elapsed }
        val policy = Options(distanceKm = 5)
        val frame = capture(driver)!!
        val card = ScreenOrderCheck.inspect(frame.root, policy).cards.single()
        chargeVerification = true
        mockStatic(AccessibilityNodeInfo::class.java).use { factory ->
            factory.`when`<AccessibilityNodeInfo> { AccessibilityNodeInfo.obtain(root) }.thenReturn(root)
            factory.`when`<AccessibilityNodeInfo> { AccessibilityNodeInfo.obtain(row) }.thenReturn(row)
            mockConstruction(Rect::class.java).use {
                assertTrue(driver.open(frame, card, policy))
                whenever(fare.text).thenReturn("Rp13.300 + 489")
                assertFalse(driver.open(frame, card, policy))
            }
        }
        verify(row).performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    @Test fun nodeLimitAccepts5000AndRejects5001() {
        val service = service()
        val skipped = node(owner = "com.example.other")
        val atLimit = node(children = List(4999) { skipped })
        val overLimit = node(children = List(5000) { skipped })
        val driver = DriverWindow(service, driverPackage) { 0L }
        whenever(service.rootInActiveWindow).thenReturn(atLimit, overLimit)
        assertNotNull(capture(driver))
        assertThrows(IncompleteTree::class.java) { capture(driver) }
        verify(overLimit).recycle()
    }

    @Test fun timeoutDiscardsTheFrameAndReleasesBorrowedNodes() {
        var elapsed = 0L
        val leaf = node("Pesanan Segera")
        val root = node(children = listOf(leaf)) { elapsed = 1500L }
        val service = service()
        whenever(service.rootInActiveWindow).thenReturn(root)
        assertThrows(IncompleteTree::class.java) { capture(DriverWindow(service, driverPackage) { elapsed }) }
        verify(leaf).recycle()
        verify(root).recycle()
    }

    @Test fun overlayFocusPrefersActiveDriverOverHigherVisibleWindow() {
        val overlay = node(owner = "com.android.systemui")
        val otherDriver = node(windowId = 4)
        val activeDriver = node(windowId = 9)
        val windows = listOf(window(otherDriver, 6), window(overlay, 10, focused = true),
            window(activeDriver, 1, active = true))
        val service = service()
        whenever(service.rootInActiveWindow).thenReturn(overlay)
        whenever(service.windows).thenReturn(windows)
        assertEquals(9, capture(DriverWindow(service, driverPackage) { 0L })!!.window)
        windows.forEach { verify(it).recycle() }
        verify(activeDriver).recycle()
    }

    @Test fun missingActiveRootFallsBackOnlyToVisibleDriver() {
        val hidden = node(visible = false)
        val visible = node(windowId = 7)
        val foreign = node(owner = "com.example.other")
        val service = service()
        val hiddenWindow = window(hidden, 10)
        val foreignWindow = window(foreign, 8, focused = true)
        val visibleWindow = window(visible, 2)
        whenever(service.windows).thenReturn(listOf(hiddenWindow, foreignWindow, visibleWindow))
        val driver = DriverWindow(service, driverPackage) { 0L }
        assertEquals(7, capture(driver)!!.window)
        whenever(service.windows).thenReturn(listOf(hiddenWindow, foreignWindow))
        assertNull(capture(driver))
    }

    @Test fun detailWithoutTitleMatchesBaseFareAndLabeledSlider() {
        val policy = Options(distanceKm = 5)
        val row = VisibleBlock(item = true, children = listOf(text("(~2.1 km) Pesanan Segera"),
            text("Barang"), text("Reguler"), text("Motor"), text("Rp18.300 + 1.957")))
        val list = VisibleBlock(list = true, children = listOf(row))
        val card = ScreenOrderCheck.inspect(list, policy).cards.single()
        for (label in listOf("Ambil pesanan", "Geser untuk mengambil order", "Terima")) {
            val detail = VisibleBlock(bounds = display, children = listOf(text("Rp18.300"),
                text(label, bounds = track)))
            val screen = ScreenOrderCheck.inspect(detail, policy)
            assertTrue(label, screen.detail)
            assertFalse(screen.titledDetail)
            assertEquals(track, screen.slider.bar)
            val cycle = OrderCycle()
            cycle.opened(card, policy, 0, 350, true)
            val identity = OrderIdentity.from(detail)
            assertFalse(cycle.detailReady(identity, 100))
            assertTrue(cycle.detailReady(identity, 450))
            assertTrue(screen.slider.lane(display, display, false)!!.inside(track))
        }
    }
}
