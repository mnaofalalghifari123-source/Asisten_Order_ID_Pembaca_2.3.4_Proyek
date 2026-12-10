package com.assistant.lalamoveauto

internal class VisibleBlock(
    val fields: List<Field> = emptyList(),
    val children: List<VisibleBlock> = emptyList(),
    val viewId: String = "",
    val list: Boolean = false,
    val item: Boolean = false,
    val interactive: Boolean = false,
    val top: Int = 0,
    val path: List<Int> = emptyList(),
    val bounds: Box = Box(0, 0, 0, 0),
    val enabled: Boolean = true
) {
    fun walk(): Sequence<VisibleBlock> = sequence {
        yield(this@VisibleBlock)
        children.forEach { yieldAll(it.walk()) }
    }

    fun allFields() = walk().flatMap { it.fields.asSequence() }.toList()
}

internal enum class ReadingVerdict(val label: String) {
    MATCH("cocok"),
    NO_FARE("tarif belum terbaca"),
    FARE("tarif di bawah minimum"),
    FLEET("armada berbeda"),
    NO_FLEET("armada belum terbaca"),
    SCHEDULED("terjadwal"),
    TYPE("jenis layanan berbeda"),
    DISTANCE("melewati batas jarak jemput"),
    DELIVERY_DISTANCE("melewati batas jarak kirim"),
    NO_DELIVERY_DISTANCE("jarak kirim belum terbaca"),
    PAYMENT("metode bayar berbeda"),
    NO_PAYMENT("metode bayar belum terbaca"),
    DESTINATION("tujuan berbeda"),
    NO_TIME("waktu belum terbaca"),
    NO_TYPE("badge belum terbaca"),
    NO_DISTANCE("jarak jemput belum terbaca"),
    NO_DESTINATION("tujuan belum terbaca"),
    NO_KEYWORDS("isi kata kunci tujuan dahulu"),
    AMBIGUOUS("batas kartu tidak jelas")
}

internal data class OrderReading(val detail: Boolean, val items: List<ReadingVerdict>) {
    fun message(): String {
        if (items.isEmpty()) return "0 kartu terbaca · pastikan daftar order terlihat di layar."
        if (detail) return "Detail · " + items.single().label
        if (items.size == 1) return "Kartu terbaca · " + items.single().label
        val numbers = items.mapIndexedNotNull { i, verdict -> if (verdict == ReadingVerdict.MATCH) i + 1 else null }
        val top = if (numbers.isEmpty()) "0 cocok" else "Cocok pada urutan " + numbers.take(6).joinToString(", ")
        return "$top · " + items.size + " kartu terbaca (dari atas)"
    }
}

internal object ScreenOrderCheck {
    private val cardName = Regex("""(?i)(?:(?:order|offer|job)_(?:card|item)|(?:card|item)_(?:order|offer|job))(?:_(?:root|container|layout))?""")
    private val destinationGroup = Regex("""(?i)(?:layout_|row_)?(?:drop_?off|destination|end_address|alamat_tujuan)(?:_(?:address|row|layout|container))?""")
    private val detailTitles = setOf("detail order", "detail pesanan", "rincian pesanan", "rincian order", "detail pengiriman", "order details", "mulai sekarang")

    fun read(
        root: VisibleBlock,
        options: Options,
        paymentResolver: ((VisibleBlock) -> PaymentMethod?)? = null
    ): OrderReading {
        val screen = inspect(root, options, paymentResolver)
        return if (screen.detail) {
            val resolved = if (options.paymentFilter != PaymentFilter.ALL && OrderRules.payment(root.allFields()) == null) {
                paymentResolver?.invoke(root)
            } else null
            OrderReading(true, listOf(evaluate(root, options, resolved)))
        } else OrderReading(false, screen.cards.map { it.verdict })
    }

    fun inspect(
        root: VisibleBlock,
        options: Options,
        paymentResolver: ((VisibleBlock) -> PaymentMethod?)? = null
    ): OrderScreen {
        data class Row(val node: VisibleBlock, val listed: Boolean, val complete: Boolean)
        fun collect(block: VisibleBlock, listChild: Boolean): List<Row> {
            val nested = block.children.flatMap { collect(it, block.list) }
            if (block.list || nested.size > 1) {
                return if (block.list || listChild) nested.map { it.copy(listed = true) } else nested
            }
            if (nested.any { it.listed }) return nested

            val explicit = listChild || block.item || cardName.matches(block.viewId)
            if (!explicit && (block === root ||
                    (!block.interactive && block.children.size < 2 && block.fields.size < 2))) return nested
            val fields = block.allFields()
            if (fields.none { OrderRules.immediate(it.value) } && !OrderRules.hasSchedule(fields)) return nested
            val hasBadge = OrderRules.kind(fields) != null
            val hasFare = OrderRules.fare(fields) != null
            val complete = hasBadge && hasFare
            if (listChild && block.fields.isEmpty() && block.children.size == 1 && nested.singleOrNull()?.complete == true) {
                return listOf(nested.single().copy(listed = true))
            }
            if (explicit) return listOf(Row(block, true, complete))
            if (nested.isEmpty() && (hasBadge || hasFare)) {
                return listOf(Row(block, false, complete))
            }
            return if (complete && nested.none { it.complete }) listOf(Row(block, false, true)) else nested
        }

        val rows = collect(root, false)
        val isDetail = root.walk().any { n -> n.fields.any { it.value.lowercase() in detailTitles } }
        val hasNamedCard = root.walk().any { cardName.matches(it.viewId) }
        val hasListOfOrders = rows.any { row ->
            row.listed && row.node.allFields().let { OrderRules.kind(it) != null || OrderRules.fare(it) != null }
        }
        val slider = SwipeControl.find(root)
        val separateControl = slider.present && (rows.isEmpty() ||
            (rows.size == 1 && !SwipeControl.find(rows.single().node).present))
        val detail = !hasNamedCard && !hasListOfOrders && rows.size <= 1 &&
            (isDetail || separateControl)
        val cards = if (detail) emptyList() else rows.sortedBy { it.node.top }.map { (node) ->
            val needIconLookup = options.paymentFilter != PaymentFilter.ALL &&
                OrderRules.payment(node.allFields()) == null
            val visualPay = if (needIconLookup) paymentResolver?.invoke(node) else null
            OrderCard(node, evaluate(node, options, visualPay), OrderIdentity.from(node))
        }
        return OrderScreen(detail, isDetail, cards, slider)
    }

    private fun destinations(block: VisibleBlock, fields: List<Field>): List<String> {
        val targets = OrderRules.dropoffs(fields).toMutableList()
        for (group in block.walk()) {
            if (destinationGroup.matches(group.viewId)) {
                targets.addAll(group.allFields().map { it.value }.filterNot(OrderRules.destinationTitle::matches))
            }
            if (group.children.size == 2 && group.children[0].fields.any { OrderRules.destinationTitle.matches(it.value) }) {
                targets.addAll(group.children[1].allFields().map { it.value })
            }
        }
        return targets
    }

    fun conflicts(
        block: VisibleBlock,
        options: Options,
        visualPayment: PaymentMethod? = null
    ): Boolean {
        val fields = block.allFields()
        if (OrderRules.hasSchedule(fields)) return true
        val kind = OrderRules.kind(fields)
        if (kind != null && !OrderRules.permitsKind(options, kind)) return true
        val distance = pickup(block, fields, pickupHeaders(block).singleOrNull())
        if (distance != null && !OrderRules.passesDistance(options, distance)) return true
        if (options.deliveryDistanceOn) {
            val deliveryKm = OrderRules.deliveryDistance(fields)
            if (deliveryKm != null && !OrderRules.passesDeliveryDistance(options, deliveryKm)) return true
        }
        if (options.paymentFilter != PaymentFilter.ALL) {
            val pay = OrderRules.payment(fields) ?: visualPayment
            if (pay != null && !OrderRules.passesPayment(options, pay)) return true
        }
        val fare = OrderRules.fare(fields)
        if (fare != null && fare < options.minimumFare) return true
        if (options.fleet.isNotBlank()) {
            val fleets = OrderRules.fleets(fields, options.fleet)
            if (fleets.isNotEmpty() && fleets != setOf(OrderRules.normalize(options.fleet).lowercase())) return true
        }
        if (options.directional) {
            val places = destinations(block, fields)
            if (places.isNotEmpty() && !OrderRules.passesDestination(options, places)) return true
        }
        return false
    }

    private fun pickupHeaders(block: VisibleBlock) = block.walk().filter { node ->
        node.fields.any { OrderRules.immediate(it.value) } &&
            node.children.none { child -> child.allFields().any { OrderRules.immediate(it.value) } }
    }.toList()

    private fun pickup(block: VisibleBlock, fields: List<Field>, anchor: VisibleBlock?): Float? {
        val adjacent = if (anchor != null && anchor.fields.none { OrderRules.headerHasDistance(it.value) }) {
            adjacentToHeader(block, anchor)
        } else emptyList()
        return OrderRules.pickup(fields, adjacent)
    }

    private fun adjacentToHeader(block: VisibleBlock, anchor: VisibleBlock): List<String> {
        val adjacent = mutableListOf<String>()
        for ((i, field) in anchor.fields.withIndex()) {
            if (OrderRules.immediate(field.value)) {
                anchor.fields.getOrNull(i - 1)?.let { adjacent.add(it.value) }
                anchor.fields.getOrNull(i + 1)?.let { adjacent.add(it.value) }
            }
        }
        val siblings = block.walk().firstOrNull { anchor in it.children }?.children ?: return adjacent
        val index = siblings.indexOf(anchor)
        for (sibling in listOfNotNull(siblings.getOrNull(index - 1), siblings.getOrNull(index + 1))) {
            sibling.allFields().singleOrNull()?.let { adjacent.add(it.value) }
        }
        return adjacent
    }

    fun evaluate(
        block: VisibleBlock,
        options: Options,
        visualPayment: PaymentMethod? = null
    ): ReadingVerdict {
        val fields = block.allFields()
        if (OrderRules.hasSchedule(fields)) return ReadingVerdict.SCHEDULED
        val anchors = pickupHeaders(block)
        if (anchors.isEmpty()) return ReadingVerdict.NO_TIME
        val anchor = anchors.singleOrNull() ?: return ReadingVerdict.AMBIGUOUS
        val headers = anchor.fields.map { it.value }.filter(OrderRules::immediate).distinctBy { it.lowercase() }
        val distancesInHeaders = headers.filter(OrderRules::headerHasDistance)
        if (distancesInHeaders.size > 1 && OrderRules.pickup(anchor.fields, emptyList()) == null) {
            return ReadingVerdict.AMBIGUOUS
        }
        val kind = OrderRules.kind(fields) ?: return ReadingVerdict.NO_TYPE
        if (!OrderRules.permitsKind(options, kind)) return ReadingVerdict.TYPE
        if (options.limit != null) {
            val distance = pickup(block, fields, anchor) ?: return ReadingVerdict.NO_DISTANCE
            if (!OrderRules.passesDistance(options, distance)) return ReadingVerdict.DISTANCE
        }
        if (options.deliveryDistanceOn) {
            val deliveryKm = OrderRules.deliveryDistance(fields) ?: return ReadingVerdict.NO_DELIVERY_DISTANCE
            if (!OrderRules.passesDeliveryDistance(options, deliveryKm)) return ReadingVerdict.DELIVERY_DISTANCE
        }
        if (options.paymentFilter != PaymentFilter.ALL) {
            val pay = OrderRules.payment(fields) ?: visualPayment ?: return ReadingVerdict.NO_PAYMENT
            if (!OrderRules.passesPayment(options, pay)) return ReadingVerdict.PAYMENT
        }
        if (options.directional) {
            if (options.destinations.isEmpty()) return ReadingVerdict.NO_KEYWORDS
            val targets = destinations(block, fields)
            if (targets.none { it.isNotBlank() }) return ReadingVerdict.NO_DESTINATION
            if (!OrderRules.passesDestination(options, targets)) return ReadingVerdict.DESTINATION
        }
        if (options.minimumFare > 0) {
            val fare = OrderRules.fare(fields) ?: return ReadingVerdict.NO_FARE
            if (fare < options.minimumFare) return ReadingVerdict.FARE
        }
        if (options.fleet.isNotBlank()) {
            val fleets = OrderRules.fleets(fields, options.fleet)
            if (fleets.isEmpty()) return ReadingVerdict.NO_FLEET
            if (fleets != setOf(OrderRules.normalize(options.fleet).lowercase())) return ReadingVerdict.FLEET
        }
        return ReadingVerdict.MATCH
    }
}
