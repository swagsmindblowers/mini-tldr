package app.skim.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class PageTextTest {
  @Test fun accumulatorDropsRepeatedLinesAcrossScrolls() {
    val a = PageAccumulator()
    a.add(listOf("Title", "Para one", "Para two"))
    val added = a.add(listOf("Para two", "Para three"))
    assertEquals(11, added)
    assertEquals("Title\nPara one\nPara two\nPara three\n", a.text())
  }

  @Test fun formatterParsesStructuredOutput() {
    val p = SummaryFormatter.parse("TL;DR: Cats are great.\n- Reason one\n- Reason two\nVerdict: Read it - worth it")
    assertEquals("Cats are great.", p.tldr)
    assertEquals(listOf("Reason one", "Reason two"), p.bullets)
    assertEquals("Read it", p.verdict)
    assertEquals("worth it", p.reason)
  }

  @Test fun formatterFallsBackToPlainText() {
    val p = SummaryFormatter.parse("Just some text.")
    assertEquals("Just some text.", p.tldr)
  }
}
