package app.skim.reader

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CompletableFuture

class GenerationTest {
  private var clock = 0L
  private val sleep: (Long) -> Unit = { clock += it }

  @Test fun finishesNormally() {
    val f = CompletableFuture<String>(); var cancels = 0
    val res = Generation.await(f, { false }, { cancels++ }, 1000, 200, { clock }, { ms -> clock += ms; if (clock >= 150) f.complete("ok") })
    assertEquals(GenResult.FINISHED, res); assertEquals(0, cancels)
  }

  @Test fun cancelStopsEngineBeforeReturning() {
    val f = CompletableFuture<String>(); var cancels = 0; var flag = false
    val res = Generation.await(f, { flag }, { cancels++; f.complete("partial") }, 1000, 200, { clock },
      { ms -> clock += ms; if (clock >= 100) flag = true })
    assertEquals(GenResult.CANCELLED, res); assertEquals(1, cancels)
  }

  @Test fun timeoutCancels() {
    val f = CompletableFuture<String>(); var cancels = 0
    val res = Generation.await(f, { false }, { cancels++; f.complete("late") }, 500, 200, { clock }, { ms -> clock += ms })
    assertEquals(GenResult.CANCELLED, res); assertEquals(1, cancels)
  }

  @Test fun neverStoppingIsStuck() {
    val f = CompletableFuture<String>(); var cancels = 0
    val res = Generation.await(f, { true }, { cancels++ }, 1000, 200, { clock }, { ms -> clock += ms })
    assertEquals(GenResult.STUCK, res); assertEquals(1, cancels)
  }
}
