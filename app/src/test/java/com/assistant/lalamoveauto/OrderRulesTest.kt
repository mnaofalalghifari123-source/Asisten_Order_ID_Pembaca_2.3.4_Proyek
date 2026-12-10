package com.assistant.lalamoveauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrderRulesTest {
    private fun fields(vararg labels: String) = labels.map { Field("", it) }
    private val searah = Options(mode = OrderMode.PRIORITAS_ONLY, distanceOn = false,
        distanceKm = 1, directional = true, directionKm = 4, destinations = listOf("Lembang"))

    @Test fun immediateIsExactIgnoringCaseWhitespaceAndOptionalDistance() {
        for (header in listOf("ambil sekarang", "  AMBIL   SEKARANG ", "(~2 km) Ambil Sekarang",
            "(~1,5 km) Ambil Sekarang", "Ambil Sekarang (~1.5 km)")) {
            assertTrue(header, OrderRules.immediate(header))
        }
        for (header in listOf("Jangan Ambil Sekarang", "Ambil Sekarang nanti", "Mulai Sekarang")) {
            assertFalse(header, OrderRules.immediate(header))
        }
    }

    @Test fun scheduleVetoesImmediateAndPriority() {
        for (schedule in listOf("Hari ini", "Besok", "09:30", "Pukul 6.00", "Terjadwal", "Ambil nanti",
            "Lusa", "Jadwal tertunda", "22/12/2026")) {
            assertTrue(schedule, OrderRules.hasSchedule(fields("Ambil Sekarang", "Prioritas", schedule)))
        }
    }

    @Test fun addressWithWeekdayIsNotSchedule() {
        assertFalse(OrderRules.hasSchedule(fields("Ambil Sekarang", "Jl. Pasar Minggu")))
        assertTrue(OrderRules.hasSchedule(fields("Ambil Sekarang", "Senin, 7 Desember")))
    }

    @Test fun priorityBadgeOverridesBaseRegularBadge() {
        val both = OrderRules.kind(fields("Regular", "Prioritas"))
        assertEquals(OrderMode.PRIORITAS_ONLY, both)
        assertFalse(OrderRules.permitsKind(Options(mode = OrderMode.REGULAR_ONLY), both))
        assertTrue(OrderRules.permitsKind(Options(), both))
    }

    @Test fun regularPoolingAndUnknownAreDistinct() {
        assertTrue(OrderRules.permitsKind(Options(mode = OrderMode.REGULAR_ONLY), OrderRules.kind(fields("regular"))))
        assertEquals(OrderMode.REGULAR_ONLY, OrderRules.kind(fields("Barang")))
        assertEquals(OrderMode.POOLING_ONLY, OrderRules.kind(fields("Pooling")))
        assertTrue(OrderRules.permitsKind(Options(mode = OrderMode.POOLING_ONLY), OrderRules.kind(fields("Pooling"))))
        assertFalse(OrderRules.permitsKind(Options(mode = OrderMode.POOLING_ONLY), OrderRules.kind(fields("Regular"))))
        assertTrue(OrderRules.permitsKind(Options(), OrderRules.kind(fields("Pooling"))))
        assertFalse(OrderRules.permitsKind(Options(), OrderRules.kind(fields("Kilat"))))
    }

    @Test fun pickupAcceptsCommaDotTildeAndParentheses() {
        for (v in listOf("(~1,5 km)", "(~1.5 km)", "~ 1.5 km")) {
            assertEquals(1.5f, OrderRules.pickup(fields("Ambil Sekarang"), listOf(v))!!, 0f)
        }
        assertEquals(3f, OrderRules.pickup(fields("~ 3 km Ambil Sekarang"), emptyList())!!, 0f)
    }

    @Test fun detailUsesDistanceFromCurrentLocation() {
        assertEquals(3f, OrderRules.pickup(fields("Ambil Sekarang", "3 km dari lokasimu sekarang", "22 km"),
            emptyList())!!, 0f)
    }

    @Test fun routeLengthCannotSubstituteForPickup() {
        assertNull(OrderRules.pickup(fields("Ambil Sekarang", "Jarak pengantaran 2 km"), emptyList()))
        assertNull(OrderRules.pickup(fields("Ambil Sekarang", "2 km"), emptyList()))
    }

    @Test fun deliveryDistanceParsesAndValidates1To40Km() {
        val delFields = listOf(Field("", "(~2 km) Ambil Sekarang"), Field("", "Jarak antar 18,5 km"))
        assertEquals(2f, OrderRules.pickup(delFields, emptyList())!!, 0f)
        assertEquals(18.5f, OrderRules.deliveryDistance(delFields)!!, 0f)
        assertTrue(OrderRules.passesDeliveryDistance(Options(deliveryDistanceOn = true, deliveryDistanceKm = 20), 18.5f))
        assertFalse(OrderRules.passesDeliveryDistance(Options(deliveryDistanceOn = true, deliveryDistanceKm = 15), 18.5f))
        assertTrue(OrderRules.passesDeliveryDistance(Options(deliveryDistanceOn = false), null))
    }

    @Test fun detectsCashAndNonCashPaymentMethods() {
        assertEquals(PaymentMethod.CASH, OrderRules.payment(fields("Tunai")))
        assertEquals(PaymentMethod.NON_CASH, OrderRules.payment(fields("Non-Tunai")))
        assertEquals(PaymentMethod.NON_CASH, OrderRules.payment(listOf(Field("wallet_icon", ""))))
        assertTrue(OrderRules.passesPayment(Options(paymentFilter = PaymentFilter.CASH_ONLY), PaymentMethod.CASH))
        assertFalse(OrderRules.passesPayment(Options(paymentFilter = PaymentFilter.CASH_ONLY), PaymentMethod.NON_CASH))
        assertTrue(OrderRules.passesPayment(Options(paymentFilter = PaymentFilter.NON_CASH_ONLY), PaymentMethod.NON_CASH))
    }

    @Test fun parsesShizukuJsonFrame() {
        val json = """
            {
              "windowId": 42,
              "root": {
                "id": "root",
                "texts": [],
                "list": true,
                "item": false,
                "interactive": false,
                "enabled": true,
                "l": 0, "t": 0, "r": 1080, "b": 2400,
                "path": [],
                "children": [
                  {
                    "id": "card_1",
                    "texts": ["(~2 km) Ambil Sekarang", "Pooling", "Rp45.000"],
                    "list": false,
                    "item": true,
                    "interactive": true,
                    "enabled": true,
                    "l": 20, "t": 100, "r": 1060, "b": 420,
                    "path": [0],
                    "children": []
                  }
                ]
              }
            }
        """.trimIndent()
        val frame = ShizukuBridge.parseFrameJson(json)
        assertEquals(42, frame?.window)
        val reading = ScreenOrderCheck.read(frame!!.root, Options(mode = OrderMode.POOLING_ONLY, distanceKm = 3))
        assertEquals(listOf(ReadingVerdict.MATCH), reading.items)
    }

    @Test fun contradictoryEvidenceIsRejected() {
        assertNull(OrderRules.pickup(fields("(~2 km) Ambil Sekarang", "3 km dari lokasimu"), emptyList()))
    }

    @Test fun allFiveInclusiveLimits() {
        for (max in 1..5) {
            val policy = Options(distanceKm = max)
            assertTrue(OrderRules.passesDistance(policy, max.toFloat()))
            assertFalse(OrderRules.passesDistance(policy, max + 0.01f))
            assertFalse(OrderRules.passesDistance(policy, null))
        }
    }

    @Test fun normalDistanceToggleOffSkipsMissingDistance() {
        assertTrue(OrderRules.passesDistance(Options(distanceOn = false), null))
    }

    @Test fun directionalPolicyOwnsDistanceAndKind() {
        for (max in 3..4) {
            val policy = searah.copy(directionKm = max)
            assertTrue(OrderRules.passesDistance(policy, max.toFloat()))
            assertFalse(OrderRules.passesDistance(policy, max + 0.01f))
            assertFalse(OrderRules.passesDistance(policy, null))
            assertTrue(OrderRules.permitsKind(policy, OrderMode.REGULAR_ONLY))
            assertTrue(OrderRules.permitsKind(policy, OrderMode.PRIORITAS_ONLY))
            assertTrue(OrderRules.permitsKind(policy, OrderMode.POOLING_ONLY))
        }
    }

    @Test fun directionalMatchesOnlyIdentifiedDropoff() {
        val wrong = OrderRules.dropoffs(fields("Pickup: Lembang", "Tujuan: Andir"))
        assertFalse(OrderRules.passesDestination(searah, wrong))
        val right = OrderRules.dropoffs(listOf(Field("dropoff_address", "Jl. Grand Hotel, LEMBANG")))
        assertTrue(OrderRules.passesDestination(searah, right))
    }

    @Test fun directionalRequiresKeywordsAndReadableDestination() {
        assertFalse(OrderRules.passesDestination(searah, emptyList()))
        assertFalse(OrderRules.passesDestination(searah.copy(destinations = emptyList()), listOf("Lembang")))
        assertTrue(OrderRules.passesDestination(Options(), emptyList()))
    }

    @Test fun indonesianImmediateHeadersAllowMetersOnEitherSide() {
        val options = Options(distanceKm = 5)
        val examples = mapOf(
            "(~2.1 km) Pesanan Segera" to 2.1f, "(~800 m) Pesanan Segera" to 0.8f,
            "Pesanan Segera (~800 m)" to 0.8f, "Pesanan Segera 2,1 km" to 2.1f,
            "AMBIL SEKARANG 800 M" to 0.8f, "(~5000 m) Ambil Sekarang" to 5f
        )
        for ((header, km) in examples) {
            assertTrue(header, OrderRules.immediate(header))
            val distance = OrderRules.pickup(fields(header), emptyList())
            assertEquals(header, km, distance!!, 0.00001f)
            assertTrue(OrderRules.passesDistance(options, distance))
        }
        assertFalse(OrderRules.passesDistance(options, OrderRules.pickup(fields("5001 m Pesanan Segera"), emptyList())))
        assertFalse(OrderRules.immediate("Pesanan Segera besok"))
        assertFalse(OrderRules.immediate("Geser untuk mengambil order"))
    }

    @Test fun splitMeterLabelsAreConvertedOnlyWithPickupEvidence() {
        assertEquals(0.8f, OrderRules.pickup(fields("Pesanan Segera"), listOf("800 m"))!!, 0f)
        assertEquals(0.8f, OrderRules.pickup(fields("(~0,8 km) Pesanan Segera", "800 m dari lokasimu"), emptyList())!!, 0f)
        assertNull(OrderRules.pickup(fields("Pesanan Segera", "Jarak antar 800 m"), emptyList()))
        assertNull(OrderRules.pickup(fields("(~800 m) Pesanan Segera", "2 km dari lokasimu"), emptyList()))
    }

    @Test fun fareWithAdditionUsesOnlyBaseFare() {
        assertEquals(18300L, OrderRules.rupiah("Rp18.300 + 1.957"))
        assertEquals(13300L, OrderRules.fare(fields("Motor", "Rp13.300 + 489")))
        assertEquals(18300L, OrderRules.fare(fields("Tarif: Rp18.300 + 1.957")))
        assertEquals(18300L, OrderRules.fare(listOf(Field("order_price", "Rp18.300 + 1.957"))))
        assertNull(OrderRules.rupiah("Rp18.300 +"))
        assertNull(OrderRules.rupiah("Rp18.300 + 1.95"))
        assertNull(OrderRules.fare(fields("Rp18.300 + 1.957", "Rp13.300 + 489")))
    }
}
