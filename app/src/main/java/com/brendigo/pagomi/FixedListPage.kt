package com.brendigo.pagomi

/** A logical page of complete rows, independent of scroll position. */
internal data class FixedListPage(val index: Int, val count: Int, val start: Int, val endExclusive: Int)

internal fun fixedListPage(total: Int, requested: Int, capacity: Int): FixedListPage {
  require(total >= 0 && capacity > 0)
  val count = if (total == 0) 1 else (1 + (total - 1) / capacity)
  val index = requested.coerceIn(0, count - 1)
  val start = index * capacity
  val end = minOf(total.toLong(), start.toLong() + capacity).toInt()
  return FixedListPage(index, count, start, end)
}
