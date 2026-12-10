package com.assistant.lalamoveauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOrderCheckTest {
    private fun text(value: String, id: String = "") = VisibleBlock(fields = listOf(Field(id, value)))
    private fun row(vararg nodes: VisibleBlock, top: Int = 0) =
        VisibleBlock(children = nodes.toList(), item = true, top = top)
    private fun page(vararg rows: VisibleBlock) = VisibleBlock(children = rows.toList(), list = true)
    private fun check(page: VisibleBlock, policy: Options = Options()) = ScreenOrderCheck.read(page, policy)
    private val now = text("Ambil Sekarang")
    private val regular = text("Regular")
    private val prior = text("Prioritas")

    @Test fun avoidsMixingDistanceAndTypeAcrossCards() {
        val ui = page(row(now, prior, top = 50), row(text("(~2 km) Ambil Sekarang"), regular, top = 200))
        assertEquals(listOf(ReadingVerdict.NO_DISTANCE, ReadingVerdict.TYPE),
            check(ui, Options(mode = OrderMode.PRIORITAS_ONLY)).items)
    }
    @Test fun sortedReadUsesVisibleOrderAndChecksScheduledVeto() {
        val ui = page(row(text("(~2 km) Ambil Sekarang"), regular, top = 400),
            row(text("Ambil sekarang"), text("Besok 09:30"), prior, top = 100))
        val result = check(ui)
        assertEquals(listOf(ReadingVerdict.SCHEDULED, ReadingVerdict.MATCH), result.items)
        assertTrue(result.message().contains("urutan 2"))
    }
    @Test fun unlabeledContainerNeedsPlausibleBoundaries() {
        val ui = VisibleBlock(children = listOf(now, text("2 km"), regular))
        assertTrue(check(ui).items.isEmpty())
    }
    @Test fun readsListWithoutCardResourceId() {
        val card = VisibleBlock(children = listOf(text("(~1,5 km) Ambil Sekarang"), regular))
        assertEquals(listOf(ReadingVerdict.MATCH), check(page(card)).items)
    }
    @Test fun adjacentHeaderDistanceAndDeliveryDistanceAreSeparate() {
        val header = VisibleBlock(children = listOf(now, text("~ 3 km")))
        val ui = page(row(header, regular, text("Jarak antar 16 km")))
        assertEquals(listOf(ReadingVerdict.MATCH), check(ui).items)
    }
    @Test fun twoPickupHeadersInsideOneContainerAreAmbiguous() {
        assertEquals(listOf(ReadingVerdict.AMBIGUOUS),
            check(page(row(text("(~1 km) Ambil Sekarang"), regular, text("(~2 km) Ambil Sekarang"), prior))).items)
    }
    @Test fun directionalOnlyUsesIdentifiedDestinationAndItsOwnRadius() {
        val options = Options(directional = true, distanceKm = 1, directionKm = 4,
            mode = OrderMode.PRIORITAS_ONLY, destinations = listOf("Cimahi"))
        val header = text("(~4 km) Ambil Sekarang")
        val pickup = text("CIMAHI", "pickup_address")
        assertEquals(listOf(ReadingVerdict.NO_DESTINATION), check(page(row(header, regular, pickup)), options).items)
        val address = VisibleBlock(viewId = "dropoff_address", children = listOf(text("Cimahi Utara")))
        assertEquals(listOf(ReadingVerdict.MATCH), check(page(row(header, regular, address)), options).items)
    }
    @Test fun detailReadProvidesResultOnlyWhenEvidenceSuffices() {
        val view = VisibleBlock(children = listOf(text("Mulai Sekarang"), now, text("2 km dari lokasimu sekarang"), prior))
        assertTrue(check(view).detail)
        assertEquals(listOf(ReadingVerdict.MATCH), check(view).items)
        val incomplete = VisibleBlock(children = listOf(text("Detail pesanan"), now))
        assertEquals(listOf(ReadingVerdict.NO_TYPE), check(incomplete).items)
    }
    @Test fun scheduledAndUnknownBadgeNeverMatchDistanceOff() {
        val view = page(row(text("Hari ini 11:30"), prior), row(now, text("Kilat")), row(now, text("Pooling")))
        assertEquals(listOf(ReadingVerdict.SCHEDULED, ReadingVerdict.NO_TYPE, ReadingVerdict.MATCH),
            check(view, Options(distanceOn = false)).items)
    }
    @Test fun scheduledTextOutsideClickableHeaderStillVetoesWholeRow() {
        val header = VisibleBlock(children = listOf(text("(~2 km) Ambil Sekarang"), prior), interactive = true)
        val card = VisibleBlock(children = listOf(header, text("Besok 07:30")))
        assertEquals(listOf(ReadingVerdict.SCHEDULED), check(page(card)).items)
    }
    @Test fun displayOmitsPrivateFields() {
        val view = page(row(text("(~2 km) Ambil Sekarang"), prior, text("Jl. Mawar 176")))
        assertFalse(check(view).message().contains("Mawar"))
    }

    private fun driverCard(header: String, badge: String, fare: String, top: Int): VisibleBlock =
        VisibleBlock(top = top, children = listOf(text(header), text("Barang"), text(badge),
            text("Jl. Mawar", "pickup_address"), text("Jl. Melati", "dropoff_address"), text("Motor"), text(fare)))

    @Test fun wrappedVirtualRowsKeepTheirOwnOrderFareAndOriginalNode() {
        val meter = driverCard("(~800 m) Pesanan Segera", "Prioritas", "Rp13.300 + 489", 300)
        val km = driverCard("(~2.1 km) Pesanan Segera", "Reguler", "Rp18.300 + 1.957", 100)
        val wrapper = VisibleBlock(children = listOf(meter, km))
        val policy = Options(distanceKm = 5, fleet = "Motor", minimumFare = 14000)
        for (screen in listOf(page(wrapper), VisibleBlock(children = listOf(wrapper)))) {
            val cards = ScreenOrderCheck.inspect(screen, policy).cards
            assertEquals(listOf(km, meter), cards.map { it.block })
            assertEquals(listOf(ReadingVerdict.MATCH, ReadingVerdict.FARE), cards.map { it.verdict })
            assertEquals(listOf(18300L, 13300L), cards.map { it.identity.fare })
            assertEquals(listOf(ReadingVerdict.MATCH, ReadingVerdict.MATCH),
                check(screen, Options(distanceKm = 5)).items)
        }
    }

    @Test fun equalHeadersInDifferentRowsStaySeparateAndScheduledOrderIsSkipped() {
        val first = driverCard("(~800 m) Pesanan Segera", "Reguler", "Rp18.300 + 1.957", 60)
        val second = VisibleBlock(children = first.children + text("Besok 08:30"), top = 80)
        val ui = page(VisibleBlock(children = listOf(first, second)))
        assertEquals(listOf(ReadingVerdict.MATCH, ReadingVerdict.SCHEDULED), check(ui).items)
    }

    @Test fun headerAndMeterDistanceCanBeSeparateFieldsEvenInLongRows() {
        val ui = page(row(text("800 m"), text("Pesanan Segera"), text("Barang"), text("Prioritas"), text("Motor"),
            text("Jarak antar 12 km"), text("Rp18.300 + 1.957")))
        assertEquals(listOf(ReadingVerdict.MATCH), check(ui, Options(distanceKm = 1)).items)
        val merged = VisibleBlock(fields = listOf("Pesanan Segera", "(~800 m)", "Barang", "Reguler",
            "Motor", "Rp13.300 + 489").map { Field("", it) })
        assertEquals(listOf(ReadingVerdict.MATCH), check(page(merged), Options(distanceKm = 1)).items)
    }

    @Test fun adjacentRouteDistanceCannotOverrideAnExplicitPickupHeader() {
        val ui = page(row(text("(~800 m) Pesanan Segera"), text("9 km"), text("Reguler")))
        assertEquals(listOf(ReadingVerdict.MATCH), check(ui, Options(distanceKm = 1)).items)
    }

    @Test fun detailVetoUsesSplitPickupInMetersAndIgnoresLabeledRouteLength() {
        val header = VisibleBlock(children = listOf(text("Pesanan Segera"), text("6000 m")))
        val detail = VisibleBlock(children = listOf(text("Detail pesanan"), header, text("Jarak antar 500 m")))
        assertTrue(ScreenOrderCheck.conflicts(detail, Options(distanceKm = 5)))
    }
}
