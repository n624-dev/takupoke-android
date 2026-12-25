package jp.n624.takupoke.core.timetable

import jp.n624.takupoke.core.timetable.TimetableSchedule.DayCard
import jp.n624.takupoke.core.timetable.TimetableSchedule.DayLayout
import jp.n624.takupoke.core.timetable.TimetableSchedule.DayPlacement

/** Places the cards of one day side by side, with cards for international students on the right. */
internal object TimetableDayPlacement {
    private val DayCard.periods: IntRange get() = block.startPeriod..block.endPeriod

    fun place(cards: List<DayCard>): DayLayout {
        val occupancy = TimetablePeriods.shown(cards.map { it.block.endPeriod })
            .map { period -> cards.count { period in it.periods } }
        val laneCount = maxOf(1, occupancy.max())
        val order = cards.sortedWith(compareBy({ it.block.startPeriod }, { it.isInternational }))

        val placements = mutableListOf<DayPlacement>()
        val component = mutableListOf<DayCard>()
        var componentEnd = 0
        for (card in order) {
            if (card.block.startPeriod > componentEnd) {
                placements.addAll(placeComponent(component, laneCount))
                component.clear()
            }
            component.add(card)
            componentEnd = maxOf(componentEnd, card.block.endPeriod)
        }
        placements.addAll(placeComponent(component, laneCount))
        balancePairs(placements, laneCount, occupancy)
        return DayLayout(laneCount, placements, occupancy.indices.filter { occupancy[it] == 0 }.map { it + 1 })
    }

    /** Places cards that are connected by overlaps, then stretches them over all lanes of the day. */
    private fun placeComponent(cards: List<DayCard>, dayLanes: Int): List<DayPlacement> {
        if (cards.isEmpty()) return emptyList()
        val laneCount = TimetablePeriods.all.maxOf { period -> cards.count { period in it.periods } }
        val laneEnds = IntArray(laneCount)
        val initial = cards.map { card ->
            // At most laneCount - 1 earlier cards meet the first period, so a lane is always free.
            val free = laneEnds.indices.filter { laneEnds[it] < card.block.startPeriod }
            val lane = if (card.isInternational) free.last() else free.first()
            laneEnds[lane] = card.block.endPeriod
            lane
        }
        val placements = cards.zip(orderedLanes(cards, laneCount, initial)) { card, lane ->
            DayPlacement(card, lane, lane.toDouble())
        }.toMutableList()
        for (index in placements.indices) {
            val entry = placements[index]
            var left = 0.0
            var right = laneCount.toDouble()
            for (other in placements.indices) {
                val neighbor = placements[other]
                if (other == index || !neighbor.card.block.overlaps(entry.card.block)) continue
                if (neighbor.lane < entry.lane) {
                    left = maxOf(left, neighbor.horizontalRange.endExclusive)
                } else {
                    right = minOf(right, neighbor.startLane)
                }
            }
            placements[index] = entry.copy(startLane = left, laneSpan = right - left)
        }
        val ratio = dayLanes.toDouble() / laneCount
        return placements.map { it.copy(startLane = it.startLane * ratio, laneSpan = it.laneSpan * ratio) }
    }

    /** Keeps every ordinary card left of the international cards it overlaps, when the lane count allows it. */
    private fun orderedLanes(cards: List<DayCard>, count: Int, initial: List<Int>): List<Int> {
        // Bound the search on unusually crowded inputs.
        if (cards.size > 128) return initial
        val (international, ordinary) = cards.indices.partition { cards[it].isInternational }
        val outOfOrder = ordinary.any { left ->
            international.any { right ->
                initial[left] > initial[right] && cards[left].block.overlaps(cards[right].block)
            }
        }
        if (!outOfOrder) return initial

        // The peak concurrency fixes the lane count. A card spanning several periods may need another free lane
        // to keep the order at a later period.
        val ordinaryCounts = simultaneousCounts(cards, ordinary)
        val internationalCounts = simultaneousCounts(cards, international)
        val bounds = cards.map { card ->
            if (card.isInternational) {
                card.periods.maxOf { ordinaryCounts[it] }..count - 1
            } else {
                0..count - 1 - card.periods.maxOf { internationalCounts[it] }
            }
        }
        val slotEnds = IntArray(count)
        val lanes = initial.toMutableList()
        var remainingChoices = 4_096

        fun place(index: Int): Boolean {
            if (index == cards.size) return true
            val card = cards[index]
            var lower = bounds[index].first
            var upper = bounds[index].last
            for (earlier in 0..<index) {
                val other = cards[earlier]
                if (other.block.endPeriod < card.block.startPeriod || other.isInternational == card.isInternational) continue
                if (card.isInternational) lower = maxOf(lower, lanes[earlier] + 1) else upper = minOf(upper, lanes[earlier] - 1)
            }
            val candidates = if (card.isInternational) upper downTo lower else lower..upper
            for (lane in candidates) {
                if (slotEnds[lane] >= card.block.startPeriod) continue
                if (remainingChoices <= 0) return false
                remainingChoices -= 1
                val previousEnd = slotEnds[lane]
                slotEnds[lane] = card.block.endPeriod
                lanes[index] = lane
                if (place(index + 1)) return true
                slotEnds[lane] = previousEnd
            }
            return false
        }
        // Some chains need more lanes to keep every order. Then only collisions are avoided.
        return if (place(0)) lanes else initial
    }

    private fun simultaneousCounts(cards: List<DayCard>, indices: List<Int>): List<Int> =
        (0..TimetablePeriods.limit).map { period -> indices.count { period in cards[it].periods } }

    /**
     * Two cards share the full day evenly only if each complete rectangle still clears every neighbour, also in
     * the periods outside their overlap.
     */
    private fun balancePairs(placements: MutableList<DayPlacement>, laneCount: Int, occupancy: List<Int>) {
        if (laneCount <= 2) return
        val half = laneCount / 2.0
        for (offset in occupancy.indices) {
            if (occupancy[offset] != 2) continue
            val (left, right) = placements.indices.filter { offset + 1 in placements[it].card.periods }
                .sortedBy { placements[it].lane }

            fun fits(start: Double, end: Double, index: Int): Boolean {
                val candidate = placements[index]
                return placements.indices.all { other ->
                    val neighbor = placements[other]
                    when {
                        other == left || other == right || !neighbor.card.block.overlaps(candidate.card.block) -> true
                        // Keep the established order for all overlaps, including those of other periods.
                        neighbor.lane < candidate.lane -> neighbor.horizontalRange.endExclusive <= start
                        else -> neighbor.startLane >= end
                    }
                }
            }
            if (!fits(0.0, half, left) || !fits(half, laneCount.toDouble(), right)) continue
            placements[left] = placements[left].copy(startLane = 0.0, laneSpan = half)
            placements[right] = placements[right].copy(startLane = half, laneSpan = half)
        }
    }
}
