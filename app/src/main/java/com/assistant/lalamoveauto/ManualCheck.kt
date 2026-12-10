package com.assistant.lalamoveauto

enum class CheckResult(val message: String) {
    NEED_TIME("Pilih waktu penjemputan pada kartu order."),
    SCHEDULED("Lewati · Penjemputan terjadwal."),
    NEED_TYPE("Pilih badge layanan (Prioritas, Regular, atau Pooling)."),
    TYPE("Lewati · Jenis layanan berbeda dari filter."),
    NEED_KM("Masukkan jarak jemput, misalnya 1,5 km."),
    DISTANCE("Lewati · Jarak jemput melebihi batas."),
    NEED_DELIVERY_KM("Masukkan jarak pengiriman dalam km (1–40 km)."),
    DELIVERY_DISTANCE("Lewati · Jarak pengiriman melebihi batas."),
    NEED_PAYMENT("Pilih metode pembayaran (Tunai atau Non-Tunai)."),
    PAYMENT("Lewati · Metode pembayaran berbeda dari filter."),
    NEED_KEYWORDS("Isi daftar tujuan pada pengaturan Mode Searah."),
    NEED_DESTINATION("Masukkan kota atau kecamatan tujuan order."),
    DESTINATION("Lewati · Tujuan tidak cocok dengan Mode Searah."),
    NEED_FARE("Masukkan tarif order dalam rupiah."),
    FARE("Lewati · Tarif order di bawah minimum."),
    NEED_FLEET("Masukkan jenis armada pada order."),
    FLEET("Lewati · Armada berbeda dari filter."),
    MATCH("Cocok · Periksa detail dan tarif di Lalamove Driver.")
}

object ManualCheck {
    private val distanceInput = Regex(
        """^\s*(?:\(\s*)?~?\s*(\d+(?:[.,]\d+)?)\s*(?:km)?\s*\)?\s*$""",
        RegexOption.IGNORE_CASE
    )

    fun evaluate(
        options: Options,
        immediate: Boolean?,
        kind: OrderMode?,
        distance: String,
        destination: String,
        fare: String = "",
        fleet: String = "",
        deliveryDistance: String = "",
        paymentMethod: PaymentMethod? = null
    ): CheckResult {
        if (immediate == null) return CheckResult.NEED_TIME
        if (!immediate) return CheckResult.SCHEDULED
        if (kind == null || kind == OrderMode.ALL_TYPES) return CheckResult.NEED_TYPE
        if (!OrderRules.permitsKind(options, kind)) return CheckResult.TYPE
        if (options.limit != null) {
            val numeric = distanceInput.matchEntire(distance)?.groupValues?.get(1)
                ?.replace(',', '.')?.toBigDecimalOrNull() ?: return CheckResult.NEED_KM
            val limit = if (options.directional) options.directionKm else options.distanceKm
            if (numeric > limit.toBigDecimal()) return CheckResult.DISTANCE
        }
        if (options.deliveryDistanceOn) {
            val delNumeric = distanceInput.matchEntire(deliveryDistance)?.groupValues?.get(1)
                ?.replace(',', '.')?.toBigDecimalOrNull() ?: return CheckResult.NEED_DELIVERY_KM
            if (delNumeric > options.deliveryDistanceKm.toBigDecimal()) return CheckResult.DELIVERY_DISTANCE
        }
        if (options.paymentFilter != PaymentFilter.ALL) {
            if (paymentMethod == null) return CheckResult.NEED_PAYMENT
            if (!OrderRules.passesPayment(options, paymentMethod)) return CheckResult.PAYMENT
        }
        if (options.directional) {
            if (options.destinations.none { it.isNotBlank() }) return CheckResult.NEED_KEYWORDS
            if (destination.isBlank()) return CheckResult.NEED_DESTINATION
            if (!OrderRules.passesDestination(options, listOf(destination))) return CheckResult.DESTINATION
        }
        if (options.minimumFare > 0) {
            val value = OrderRules.rupiah(fare) ?: return CheckResult.NEED_FARE
            if (value < options.minimumFare) return CheckResult.FARE
        }
        if (options.fleet.isNotBlank()) {
            if (fleet.isBlank()) return CheckResult.NEED_FLEET
            if (!OrderRules.normalize(fleet).equals(OrderRules.normalize(options.fleet), true)) return CheckResult.FLEET
        }
        return CheckResult.MATCH
    }
}
