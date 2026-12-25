package jp.n624.takupoke.core.timetable

/** Keeps computed values, null included, and starts over when it is full. */
class TimetableBoundedMemo<K, V>(private val limit: Int) {
    private val values = HashMap<K, V>()

    init {
        require(limit > 0)
    }

    val count: Int get() = synchronized(values) { values.size }

    fun value(key: K, make: () -> V): V {
        synchronized(values) {
            if (values.containsKey(key)) {
                @Suppress("UNCHECKED_CAST")
                return values[key] as V
            }
        }
        val value = make()
        synchronized(values) {
            if (values.size >= limit) values.clear()
            values[key] = value
        }
        return value
    }

    fun removeAll() = synchronized(values) { values.clear() }
}
