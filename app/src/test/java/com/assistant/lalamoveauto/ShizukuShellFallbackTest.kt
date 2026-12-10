package com.assistant.lalamoveauto

import android.content.pm.PackageManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import rikka.shizuku.Shizuku

class ShizukuShellFallbackTest {
    @Before fun setUp() {
        ShizukuBridge.resetForTest()
    }

    @After fun tearDown() {
        ShizukuBridge.resetForTest()
    }

    @Test fun parsesUiAutomatorXmlHierarchyForDriverOrders() {
        val xml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.android.systemui" content-desc="" clickable="false" enabled="true" password="false" bounds="[0,0][1080,80]" />
              <node index="1" text="" resource-id="order_list" class="androidx.recyclerview.widget.RecyclerView" package="com.lalamove.global.driver.sea" content-desc="" clickable="false" enabled="true" password="false" bounds="[0,80][1080,2400]">
                <node index="0" text="" resource-id="order_card_root" class="android.widget.LinearLayout" package="com.lalamove.global.driver.sea" content-desc="" clickable="true" enabled="true" password="false" bounds="[24,120][1056,480]">
                  <node index="0" text="(~1,8 km) Ambil Sekarang" resource-id="header" class="android.widget.TextView" package="com.lalamove.global.driver.sea" content-desc="" clickable="false" enabled="true" password="false" bounds="[48,140][700,190]" />
                  <node index="1" text="Prioritas" resource-id="badge" class="android.widget.TextView" package="com.lalamove.global.driver.sea" content-desc="" clickable="false" enabled="true" password="false" bounds="[48,200][240,240]" />
                  <node index="2" text="Motor" resource-id="vehicle_type" class="android.widget.TextView" package="com.lalamove.global.driver.sea" content-desc="" clickable="false" enabled="true" password="false" bounds="[48,250][240,290]" />
                  <node index="3" text="Rp42.000" resource-id="order_price" class="android.widget.TextView" package="com.lalamove.global.driver.sea" content-desc="" clickable="false" enabled="true" password="false" bounds="[750,140][1020,200]" />
                </node>
              </node>
            </hierarchy>
        """.trimIndent()

        val frame = ShizukuBridge.parseUiAutomatorXml(xml, "com.lalamove.global.driver.sea")
        assertNotNull(frame)
        assertTrue(frame!!.viaShizuku)
        val policy = Options(mode = OrderMode.PRIORITAS_ONLY, distanceKm = 3, minimumFare = 30000, fleet = "Motor")
        val reading = ScreenOrderCheck.read(frame.root, policy)
        assertEquals(listOf(ReadingVerdict.MATCH), reading.items)
    }

    @Test fun fallsBackToShellAfterBindingTimeoutAndExecutesCommands() {
        val executed = mutableListOf<String>()
        var now = 1000L
        ShizukuBridge.clockMs = { now }
        ShizukuBridge.shellRunner = object : ShizukuShellRunner {
            override fun runText(command: String, timeoutMs: Long): ShellCommandResult {
                executed += command
                return when {
                    command.contains("shizuku_shell_ok") -> ShellCommandResult(0, "shizuku_shell_ok
")
                    command.contains("uiautomator dump") -> ShellCommandResult(
                        0,
                        """<hierarchy><node text="(~1 km) Ambil Sekarang" resource-id="" class="android.widget.TextView" package="com.lalamove.global.driver.sea" content-desc="" clickable="true" enabled="true" password="false" bounds="[10,10][500,200]" /></hierarchy>"""
                    )
                    else -> ShellCommandResult(0, "")
                }
            }

            override fun runBytes(command: String, timeoutMs: Long): ByteArray? = null
        }

        mockStatic(Shizuku::class.java).use { shizuku ->
            shizuku.`when`<Boolean> { Shizuku.pingBinder() }.thenReturn(true)
            shizuku.`when`<Int> { Shizuku.checkSelfPermission() }.thenReturn(PackageManager.PERMISSION_GRANTED)

            ShizukuBridge.refreshAndBind()
            assertEquals(ShizukuState.BINDING, ShizukuBridge.state.value)

            now += ShizukuBridge.BIND_TIMEOUT_MS + 10L
            ShizukuBridge.checkBindingTimeout()

            assertEquals(ShizukuState.SHELL_CONNECTED, ShizukuBridge.state.value)
            assertTrue(ShizukuBridge.isConnected())
            assertTrue(ShizukuBridge.isShellOnly())

            val frame = ShizukuBridge.captureDriverFrame("com.lalamove.global.driver.sea")
            assertNotNull(frame)
            assertTrue(ShizukuBridge.tap(250f, 300f))
            assertTrue(ShizukuBridge.swipe(SwipeLane(100f, 900f, 1800f, 3f), 320L))
            assertTrue(executed.any { it.contains("input tap 250 300") })
            assertTrue(executed.any { it.contains("input swipe 100 1800 900 1800 320") })
        }
    }
}
