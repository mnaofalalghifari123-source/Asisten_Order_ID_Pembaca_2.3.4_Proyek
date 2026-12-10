package com.assistant.lalamoveauto

/** State belongs to one explicit Start, and all transitions run on Android's main thread. */
internal class OrderCycle {
    sealed interface Stage {
        data object Scan : Stage
        data class Detail(val order: OrderIdentity, val options: Options, val deadline: Long,
                          val settleMs: Long, val fareIsUnique: Boolean, val readyAt: Long? = null) : Stage
        data class Cooldown(val until: Long) : Stage
    }
    var stage: Stage = Stage.Scan
        private set
    // A completed gesture is remembered for the session. A failed opening can be tried later.
    private val attempted = linkedMapOf<String, Long>()

    private fun remember(key: String, until: Long) {
        attempted.remove(key)
        attempted[key] = until
        if (attempted.size > 256) attempted.remove(attempted.keys.first())
    }

    fun next(cards: List<OrderCard>, now: Long): OrderCard? {
        if (stage != Stage.Scan) return null
        attempted.entries.removeAll { it.value <= now }
        return cards.firstOrNull { it.verdict == ReadingVerdict.MATCH && it.identity.key !in attempted }
    }

    fun rejected(card: OrderCard, now: Long) = remember(card.identity.key, now + 10_000)

    fun opened(card: OrderCard, options: Options, now: Long, settleMs: Long, fareIsUnique: Boolean) {
        rejected(card, now)
        stage = Stage.Detail(card.identity, options, now + 5_000, settleMs, fareIsUnique)
    }

    fun tick(now: Long, options: Options) {
        when (val s = stage) {
            is Stage.Detail -> if (now >= s.deadline || options != s.options) stage = Stage.Scan
            is Stage.Cooldown -> if (now >= s.until) stage = Stage.Scan
            Stage.Scan -> Unit
        }
    }

    fun detailReady(identity: OrderIdentity, now: Long): Boolean {
        val s = stage as? Stage.Detail ?: return false
        if (now >= s.deadline || !s.order.agreesWith(identity)) {
            lostDetail()
            return false
        }
        val hasExtraIdentity = s.order.id != null || s.order.places.isNotEmpty()
        if (!s.fareIsUnique && hasExtraIdentity &&
            s.order.places.intersect(identity.places).isEmpty() &&
            (s.order.id == null || identity.id != s.order.id)) return false
        val readyAt = s.readyAt
        if (readyAt == null) {
            stage = s.copy(readyAt = now + s.settleMs)
            return false
        }
        return now >= readyAt
    }

    fun lostDetail() {
        val s = stage as? Stage.Detail ?: return
        if (s.readyAt != null) stage = s.copy(readyAt = null)
    }

    fun abandon() { if (stage is Stage.Detail) stage = Stage.Scan }

    fun gesture(now: Long, dispatched: Boolean) {
        val s = stage as? Stage.Detail ?: return
        remember(s.order.key, if (dispatched) Long.MAX_VALUE else now + 10_000)
        stage = Stage.Cooldown(now + 4_000)
    }
}
