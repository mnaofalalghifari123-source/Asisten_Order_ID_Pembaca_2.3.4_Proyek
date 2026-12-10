package com.assistant.lalamoveauto

import kotlin.math.max
import kotlin.math.min

internal data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    fun x(fraction: Float) = left + width * fraction
    fun y(fraction: Float) = top + height * fraction
    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
    fun intersects(other: Box) =
        max(left, other.left) < min(right, other.right) && max(top, other.top) < min(bottom, other.bottom)
}

internal data class SwipeLane(val from: Float, val to: Float, val y: Float, val bend: Float) {
    fun inside(box: Box) = box.contains(from, y) && box.contains(to, y) &&
        box.contains((from + to) / 2, y - bend)
    val envelope: Box get() = Box(from.toInt(), (y - bend).toInt(), to.toInt() + 1, y.toInt() + 1)
}

internal data class SwipeControl(val present: Boolean, val bar: Box?) {
    companion object {
        private const val orderNoun = """(?:\s+(?:order(?:an)?|pesanan)(?:\s+ini)?)?"""
        private val label = Regex(
            """(?:geser(?:\s+(?:untuk\s+)?(?:ambil|terima|mengambil|menerima)$orderNoun)?|(?:ambil|terima)$orderNoun)""",
            RegexOption.IGNORE_CASE
        )
        private val identifier = Regex("""(?i)(?:swipe|slide|slider).*?(?:accept|confirm|take|order)|(?:accept|confirm|order).*?(?:swipe|slide|slider)""")
        fun find(root: VisibleBlock): SwipeControl {
            val bars = mutableSetOf<Box>()
            var found = false
            val parents = mutableListOf<VisibleBlock>()
            fun visit(node: VisibleBlock, enabled: Boolean) {
                if (node.fields.any { label.matches(OrderRules.normalize(it.value)) } || identifier.containsMatchIn(node.viewId)) {
                    found = true
                    if (enabled && node.enabled) {
                        val bar = (listOf(node) + parents.asReversed()).firstOrNull {
                            it.bounds.width >= root.bounds.width * 0.45f &&
                                it.bounds.height in 1..(root.bounds.height / 5) &&
                                it.bounds.width >= 2 * it.bounds.height
                        }
                        if (bar != null) bars += bar.bounds
                    }
                }
                parents.add(node)
                node.children.forEach { visit(it, enabled && node.enabled) }
                parents.removeAt(parents.lastIndex)
            }
            visit(root, true)
            // Duplicate labels on one track can expose nested, slightly different rectangles.
            val bar = bars.maxByOrNull { it.width }
            val sameTrack = bar != null && bars.all { it.intersects(bar) }
            return SwipeControl(found, bar.takeIf { sameTrack })
        }
    }

    fun lane(display: Box, driver: Box, titledDetail: Boolean): SwipeLane? {
        val lane = when {
            bar != null -> {
                val pad = min(bar.width * 0.12f, bar.height * 0.5f).coerceAtLeast(1f)
                SwipeLane(bar.left + pad, bar.right - pad, bar.y(0.5f), min(4f, bar.height * 0.07f))
            }
            !present && titledDetail -> SwipeLane(display.x(0.15f), display.x(0.88f), display.y(0.90f), 3f)
            else -> return null
        }
        return lane.takeIf { it.from < it.to && it.inside(driver) && it.inside(display) }
    }
}

internal data class OrderScreen(
    val detail: Boolean,
    val titledDetail: Boolean,
    val cards: List<OrderCard>,
    val slider: SwipeControl
)

internal data class OrderCard(val block: VisibleBlock, val verdict: ReadingVerdict, val identity: OrderIdentity)

internal data class OrderIdentity(
    val id: String?,
    val fare: Long?,
    val places: Set<String>,
    val fallbackKey: String,
    val destinations: Set<String>
) {
    val key get() = id?.let { "id/$it" } ?: fallbackKey

    fun agreesWith(detail: OrderIdentity): Boolean {
        if (id != null && detail.id != null && id != detail.id) return false
        if (fare != null && detail.fare != null && fare != detail.fare) return false
        if (destinations.isNotEmpty() && detail.destinations.isNotEmpty() &&
            destinations.intersect(detail.destinations).isEmpty()) return false
        val sharedPlace = places.intersect(detail.places).isNotEmpty()
        if (places.isNotEmpty() && detail.places.isNotEmpty() && !sharedPlace) return false
        return (id != null && id == detail.id) || sharedPlace || (fare != null && fare == detail.fare)
    }

    companion object {
        private val idField = Regex("""(?i)(?:order|job|offer|pesanan)_?(?:id|no|number|code)$""")
        private val idLabel = Regex("""(?i)(?:id|no\.?|nomor|kode)\s*(?:order|pesanan)\s*[:#\-]?\s*([a-z0-9][a-z0-9-]{2,})""")
        private val idValue = Regex("""(?i)[a-z0-9][a-z0-9-]{2,}""")
        private val addressId = Regex("""(?i)address|alamat|location_name|destination_name""")
        private val addressLabel = Regex("""(?i)(?:(?:alamat|lokasi)\s+)?(?:tujuan|penjemputan|pengantaran|pickup|drop[ -]?off)\s*[:\-]\s*(.+)""")
        private val street = Regex("""(?i)(?:jl\.?|jalan|gang|gg\.?)\s+.+""")

        fun from(block: VisibleBlock): OrderIdentity {
            val fields = block.allFields()
            val id = fields.mapNotNull { field ->
                idLabel.matchEntire(field.value)?.groupValues?.get(1)
                    ?: field.value.takeIf { idField.containsMatchIn(field.id) && idValue.matches(it) }
            }.map { it.lowercase() }.distinct().singleOrNull()
            val places = fields.mapNotNull { field ->
                addressLabel.matchEntire(field.value)?.groupValues?.get(1)
                    ?: field.value.takeIf { addressId.containsMatchIn(field.id) || street.matches(it) }
            }.filterNot { OrderRules.destinationTitle.matches(it) }.map { OrderRules.normalize(it).lowercase() }.toSet()
            val destinations = OrderRules.dropoffs(fields).map { OrderRules.normalize(it).lowercase() }.toSet()
            val fare = OrderRules.fare(fields)
            val content = fields.map { OrderRules.normalize(it.value).lowercase() }.distinct().sorted()
            val key = if (places.isNotEmpty()) (places.sorted() + listOf(fare, OrderRules.kind(fields))).joinToString("|")
                else content.joinToString("|")
            return OrderIdentity(id, fare, places, key, destinations)
        }
    }
}
