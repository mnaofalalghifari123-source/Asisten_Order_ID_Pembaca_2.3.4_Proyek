package com.assistant.lalamoveauto

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class PrefsManager(context: Context) {
    val store = context.getSharedPreferences("order_filters", Context.MODE_PRIVATE)
    var mode: OrderMode
        get() = OrderMode.entries.firstOrNull { it.name == store.getString("mode", "") } ?: OrderMode.ALL_TYPES
        set(value) = store.edit().putString("mode", value.name).apply()
    var distanceOn: Boolean
        get() = store.getBoolean("distance_on", true)
        set(value) = store.edit().putBoolean("distance_on", value).apply()
    var distance: Int
        get() = store.getInt("distance", 3).coerceIn(1, 5)
        set(value) = store.edit().putInt("distance", value.coerceIn(1, 5)).apply()
    var deliveryDistanceOn: Boolean
        get() = store.getBoolean("delivery_distance_on", false)
        set(value) = store.edit().putBoolean("delivery_distance_on", value).apply()
    var deliveryDistance: Int
        get() = store.getInt("delivery_distance", 15).coerceIn(1, 40)
        set(value) = store.edit().putInt("delivery_distance", value.coerceIn(1, 40)).apply()
    var paymentFilter: PaymentFilter
        get() = PaymentFilter.entries.firstOrNull { it.name == store.getString("payment_filter", "") } ?: PaymentFilter.ALL
        set(value) = store.edit().putString("payment_filter", value.name).apply()
    var directional: Boolean
        get() = store.getBoolean("directional", false)
        set(value) = store.edit().putBoolean("directional", value).apply()
    var directionDistance: Int
        get() = store.getInt("direction_distance", 3).coerceIn(3, 4)
        set(value) = store.edit().putInt("direction_distance", value.coerceIn(3, 4)).apply()
    var destinations: String
        get() = store.getString("destinations", "").orEmpty()
        set(value) = store.edit().putString("destinations", value).apply()
    var minimumFare: Long
        get() = store.getLong("minimum_fare", 0L)
        set(value) = store.edit().putLong("minimum_fare", value.coerceAtLeast(0L)).apply()
    var fleet: String
        get() = store.getString("fleet", "").orEmpty()
        set(value) = store.edit().putString("fleet", value.trim()).apply()

    fun options() = Options(
        mode = mode,
        distanceOn = distanceOn,
        distanceKm = distance,
        directional = directional,
        directionKm = directionDistance,
        destinations = destinations.split(',').map(String::trim).filter(String::isNotEmpty).distinct(),
        minimumFare = minimumFare,
        fleet = fleet,
        deliveryDistanceOn = deliveryDistanceOn,
        deliveryDistanceKm = deliveryDistance,
        paymentFilter = paymentFilter
    )
}

object WidgetStatus {
    private val visible = MutableStateFlow(false)
    val flow = visible.asStateFlow()
    fun update(showing: Boolean) { visible.value = showing }
}
