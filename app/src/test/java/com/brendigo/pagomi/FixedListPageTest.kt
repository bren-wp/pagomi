package com.brendigo.pagomi

import org.junit.Assert.assertEquals
import org.junit.Test

class FixedListPageTest {
  @Test fun everyRowAppearsExactlyOnce() {
    for (total in 0..50) for (capacity in 1..12) {
      val first = fixedListPage(total, 0, capacity)
      val rows = (0 until first.count).flatMap {
        val page = fixedListPage(total, it, capacity)
        (page.start until page.endExclusive).toList()
      }
      assertEquals((0 until total).toList(), rows)
    }
  }

  @Test fun pageClampsWhenSearchResultsShrink() {
    assertEquals(FixedListPage(1, 2, 4, 5), fixedListPage(5, 99, 4))
    assertEquals(FixedListPage(0, 1, 0, 0), fixedListPage(0, 12, 4))
  }
}
