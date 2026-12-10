package com.assistant.lalamoveauto

enum class OrderMode(val label: String) {
    PRIORITAS_ONLY("Prioritas"),
    REGULAR_ONLY("Regular"),
    POOLING_ONLY("Pooling"),
    ALL_TYPES("Semua")
}

enum class PaymentMethod(val label: String) {
    CASH("Tunai"),
    NON_CASH("Non-Tunai")
}

enum class PaymentFilter(val label: String) {
    ALL("Semua"),
    CASH_ONLY("Tunai"),
    NON_CASH_ONLY("Non-Tunai")
}

data class Options(
    val mode: OrderMode = OrderMode.ALL_TYPES,
    val distanceOn: Boolean = true,
    val distanceKm: Int = 3,
    val directional: Boolean = false,
    val directionKm: Int = 3,
    val destinations: List<String> = emptyList(),
    val minimumFare: Long = 0,
    val fleet: String = "",
    val deliveryDistanceOn: Boolean = false,
    val deliveryDistanceKm: Int = 15,
    val paymentFilter: PaymentFilter = PaymentFilter.ALL
) {
    val limit: Float?
        get() = when {
            directional -> directionKm.toFloat()
            distanceOn -> distanceKm.toFloat()
            else -> null
        }
    val label: String
        get() {
            val kind = if (directional) "Searah" else mode.label
            val dist = limit?.let { "≤" + it.toInt() + "km" } ?: "bebas"
            val pay = when (paymentFilter) {
                PaymentFilter.ALL -> ""
                PaymentFilter.CASH_ONLY -> " · Tunai"
                PaymentFilter.NON_CASH_ONLY -> " · Non-Tunai"
            }
            return "$kind · $dist$pay"
        }
}

data class Field(val id: String, val value: String)

object OrderRules {
    private val space = Regex("""[\s\p{Zs}]+""")
    private const val metric = """(\d+(?:[.,]\d+)?)\s*(km|m)\b"""
    private const val bareDistance = """~?\s*$metric"""
    private const val headerDistance = """(?:\(\s*$bareDistance\s*\)|$bareDistance)"""
    private val distance = Regex(bareDistance, RegexOption.IGNORE_CASE)
    private val distanceOnly = Regex(headerDistance, RegexOption.IGNORE_CASE)
    private val now = Regex(
        """(?:$headerDistance\s*)?(?:pesanan segera|ambil sekarang)(?:\s*$headerDistance)?""",
        RegexOption.IGNORE_CASE
    )
    private val scheduled = Regex(
        """(?i)\b(?:\d{1,2}:\d{2}|hari ini|besok|lusa|terjadwal|dijadwalkan|ditunda|tertunda|jadwal tertunda|ambil nanti|pesan nanti|pukul\s+\d{1,2}(?:[.,]\d{2})?|\d{1,2}[/\-]\d{1,2}[/\-]\d{2,4})\b"""
    )
    private val weekday = Regex("""(?i)(?:ambil\s+)?(?:senin|selasa|rabu|kamis|jumat|jum'at|sabtu|minggu)(?:\s*[,–-]?\s+\d.*)?""")
    private val pickupId = Regex("""(?:pickup|pick_up|jemput|approach|distance_to_start).*?(?:distance|jarak)|(?:distance|jarak).*?(?:pickup|pick_up|jemput|to_start)""")
    private val deliveryId = Regex("""(?:delivery|drop_?off|trip|route|antar|kirim).*?(?:distance|jarak)|(?:distance|jarak).*?(?:delivery|drop_?off|trip|route|antar|kirim)""")
    private val deliveryLabel = Regex("""(?i)(?:jarak\s+(?:antar|pengantaran|pengiriman|kirim|tempuh)|total\s+jarak)\s*[:\-]?\s*$bareDistance""")
    private val destinationId = Regex("""(?:drop_?off|destination|tujuan|end_address|end_location|delivery_address)""")
    private val destinationLabel = Regex("""(?i)^(?:alamat tujuan|tujuan|drop[\s-]?off|lokasi pengantaran|alamat pengantaran)\s*[:\-]\s*(.+)$""")
    val destinationTitle = Regex("""(?i)(?:alamat tujuan|tujuan|drop[\s-]?off|lokasi pengantaran|alamat pengantaran)\s*:?""")

    private const val nominal = """(?:[0-9]{1,3}(?:\.[0-9]{3})+|[0-9]+)"""
    private val amount = Regex(
        """(?i)(?:rp\.?|idr)?\s*($nominal)(?:,00|,-)?(?:\s*\+\s*(?:rp\.?|idr)?\s*$nominal(?:,00|,-)?)?"""
    )
    private val currency = Regex("""(?i)(?:rp\.?|idr)\s*[0-9].*""")
    private val fareLabel = Regex("""(?i)(?:harga(?: order)?|tarif(?: order)?|ongkos kirim|pendapatan(?: anda)?|total tarif)\s*[:\-]?\s*((?:rp\.?|idr)?\s*\d.*)""")
    private val fareId = Regex("""(?:^|_)(?:fare|price|freight|reward|earnings)(?:_|$)""")
    private val extraFee = Regex("""(?i)bonus|diskon|discount|tip(?:s)?(?:_|$)|toll|parkir|surcharge|promo|additional|extra""")
    private val fleetLabel = Regex("""(?i)(?:jenis\s+)?(?:armada|kendaraan|vehicle(?: type)?|fleet)\s*[:\-]\s*(.+)""")
    private val fleetId = Regex("""(?i)(?:vehicle|armada|truck_type|fleet)""")
    private val knownFleet = Regex("""(?i)(?:motor(?:cycle)?|sepeda motor|sedan|mobil|mobil pribadi|car|mpv|van|pick[ -]?up(?: bak| box)?|blind van|engkel(?: box| bak)?|cdd(?: bak| box)?|fuso(?: bak| box)?)""")

    private val nonCashPattern = Regex("""(?i)(?<![a-z0-9])(?:non[\s-]?tunai|cashless|dompet|wallet|saldo|e[\s-]?wallet|qris|transfer|corporate|bisnis)(?![a-z0-9])""")
    private val cashPattern = Regex("""(?i)(?<![a-z0-9])(?:tunai|cash|banknote)(?![a-z0-9])""")

    fun rupiah(value: String): Long? = amount.matchEntire(normalize(value))?.groupValues?.get(1)
        ?.replace(".", "")?.toLongOrNull()

    fun fare(fields: List<Field>): Long? {
        val labeledPrices = mutableSetOf<Long>()
        val otherPrices = mutableSetOf<Long>()
        for ((index, field) in fields.withIndex()) {
            if (extraFee.containsMatchIn(field.id)) continue
            val value = normalize(field.value)
            val labeled = fareLabel.matchEntire(value)?.groupValues?.get(1)
            if (labeled != null || fareId.containsMatchIn(field.id.lowercase())) {
                rupiah(labeled ?: value)?.let(labeledPrices::add)
            } else if (currency.matches(value)) {
                val previous = fields.getOrNull(index - 1)?.value.orEmpty()
                if (!extraFee.containsMatchIn(previous)) rupiah(value)?.let(otherPrices::add)
            }
        }
        return (labeledPrices.ifEmpty { otherPrices }).singleOrNull()
    }

    fun fleets(fields: List<Field>, requested: String): Set<String> = fields.mapNotNull { field ->
        val text = normalize(field.value)
        fleetLabel.matchEntire(text)?.groupValues?.get(1) ?: text.takeIf {
            fleetId.containsMatchIn(field.id) || knownFleet.matches(it) || it.equals(requested, true)
        }
    }.map { normalize(it).lowercase() }.filter { it.isNotEmpty() }.toSet()

    fun normalize(value: String) = space.replace(value, " ").trim()
    fun immediate(value: String) = now.matches(normalize(value))
    fun headerHasDistance(value: String) = immediate(value) && distance.containsMatchIn(value)
    fun hasSchedule(fields: List<Field>) = fields.any { scheduled.containsMatchIn(it.value) || weekday.matches(it.value) }

    fun kind(fields: List<Field>): OrderMode? = when {
        fields.any { it.value.equals("Pooling", true) } -> OrderMode.POOLING_ONLY
        fields.any { it.value.equals("Prioritas", true) } -> OrderMode.PRIORITAS_ONLY
        fields.any {
            it.value.equals("Regular", true) ||
            it.value.equals("Reguler", true) ||
            it.value.equals("Barang", true)
        } -> OrderMode.REGULAR_ONLY
        else -> null
    }

    fun permitsKind(options: Options, kind: OrderMode?): Boolean =
        kind != null && (options.directional || options.mode == OrderMode.ALL_TYPES || options.mode == kind)

    fun pickup(fields: List<Field>, nearbyHeaderValues: List<String>): Float? {
        val evidence = fields.filter { field ->
            immediate(field.value) || pickupId.containsMatchIn(field.id.lowercase()) ||
                field.value.contains("dari lokasimu", true) ||
                field.value.contains("dari lokasi saat ini", true) ||
                field.value.startsWith("Jarak penjemputan", true)
        }.map { it.value } + nearbyHeaderValues.filter(distanceOnly::matches)
        return evidence.flatMap { line ->
            distance.findAll(line).mapNotNull { match ->
                val (number, unit) = match.destructured
                val value = number.replace(',', '.').toFloatOrNull() ?: return@mapNotNull null
                val kilometers = if (unit.equals("m", ignoreCase = true)) value / 1000f else value
                kilometers.takeIf(Float::isFinite)
            }.toList()
        }.distinct().singleOrNull()
    }

    fun deliveryDistance(fields: List<Field>): Float? {
        val explicit = fields.filter { field ->
            deliveryLabel.containsMatchIn(field.value) || deliveryId.containsMatchIn(field.id.lowercase())
        }.map { it.value }

        val candidateLines = if (explicit.isNotEmpty()) explicit else fields.filter { field ->
            val v = normalize(field.value)
            distanceOnly.matches(v) &&
                !immediate(v) &&
                !pickupId.containsMatchIn(field.id.lowercase()) &&
                !v.contains("dari lokasimu", true) &&
                !v.contains("dari lokasi saat ini", true) &&
                !v.startsWith("Jarak penjemputan", true)
        }.map { it.value }

        return candidateLines.flatMap { line ->
            distance.findAll(line).mapNotNull { match ->
                val (number, unit) = match.destructured
                val value = number.replace(',', '.').toFloatOrNull() ?: return@mapNotNull null
                val kilometers = if (unit.equals("m", ignoreCase = true)) value / 1000f else value
                kilometers.takeIf(Float::isFinite)
            }.toList()
        }.distinct().singleOrNull()
    }

    fun passesDistance(options: Options, actual: Float?): Boolean {
        val limit = options.limit ?: return true
        return actual != null && actual >= 0f && actual <= limit
    }

    fun passesDeliveryDistance(options: Options, actual: Float?): Boolean {
        if (!options.deliveryDistanceOn) return true
        return actual != null && actual >= 0f && actual <= options.deliveryDistanceKm.toFloat()
    }

    fun payment(fields: List<Field>): PaymentMethod? {
        for (field in fields) {
            val combined = "${field.id} ${field.value}"
            if (nonCashPattern.containsMatchIn(combined)) return PaymentMethod.NON_CASH
            if (cashPattern.containsMatchIn(combined)) return PaymentMethod.CASH
        }
        return null
    }

    fun passesPayment(options: Options, actual: PaymentMethod?): Boolean = when (options.paymentFilter) {
        PaymentFilter.ALL -> true
        PaymentFilter.CASH_ONLY -> actual == PaymentMethod.CASH
        PaymentFilter.NON_CASH_ONLY -> actual == PaymentMethod.NON_CASH
    }

    fun dropoffs(fields: List<Field>): List<String> = fields.mapNotNull { field ->
        destinationLabel.matchEntire(field.value)?.groupValues?.get(1)
            ?: field.value.takeIf {
                destinationId.containsMatchIn(field.id.lowercase()) && !destinationTitle.matches(it)
            }
    }.distinct()

    fun passesDestination(options: Options, dropoffs: List<String>): Boolean =
        !options.directional || options.destinations.any { key ->
            key.isNotBlank() && dropoffs.any { it.contains(key, ignoreCase = true) }
        }
}
