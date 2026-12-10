package com.assistant.lalamoveauto

import org.junit.Assert.assertEquals
import org.junit.Test

class ManualCheckTest {
    private fun check(options: Options = Options(), now: Boolean? = true,
        kind: OrderMode? = OrderMode.REGULAR_ONLY, distance: String = "2", dropoff: String = "") =
        ManualCheck.evaluate(options, now, kind, distance, dropoff)

    @Test fun timeAndBadgeAreRequired() {
        assertEquals(CheckResult.NEED_TIME, check(now = null))
        assertEquals(CheckResult.SCHEDULED, check(now = false))
        assertEquals(CheckResult.NEED_TYPE, check(kind = null))
        assertEquals(CheckResult.TYPE, check(options = Options(mode = OrderMode.PRIORITAS_ONLY)))
    }
    @Test fun pickupIsInclusiveAndHandlesLocalDecimal() {
        assertEquals(CheckResult.MATCH, check(distance = "(~3,00 km)"))
        assertEquals(CheckResult.DISTANCE, check(distance = "3.00000000001"))
        for (invalid in listOf("", "-1", "1,2,3", "NaN", "dua km")) {
            assertEquals(CheckResult.NEED_KM, check(distance = invalid))
        }
        assertEquals(CheckResult.MATCH, check(options = Options(distanceOn = false), distance = ""))
    }
    @Test fun directionalDistanceAndDestinationOverrideBaseFilters() {
        val options = Options(directional = true, mode = OrderMode.PRIORITAS_ONLY,
            distanceKm = 1, directionKm = 4, destinations = listOf("Cimahi"))
        assertEquals(CheckResult.MATCH, check(options, distance = "4", dropoff = "CIMAHI Selatan"))
        assertEquals(CheckResult.DISTANCE, check(options, distance = "4.1", dropoff = "Cimahi"))
        assertEquals(CheckResult.NEED_DESTINATION, check(options))
        assertEquals(CheckResult.DESTINATION, check(options, dropoff = "Andir"))
        assertEquals(CheckResult.NEED_KEYWORDS, check(options.copy(destinations = emptyList())))
    }
}
