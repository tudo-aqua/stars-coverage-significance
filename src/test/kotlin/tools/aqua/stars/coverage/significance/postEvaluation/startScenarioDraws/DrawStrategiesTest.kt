/*
 * Copyright 2026 The STARS Coverage Significance Authors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package tools.aqua.stars.coverage.significance.postEvaluation.startScenarioDraws

import java.util.SplittableRandom
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests for [DrawStrategies]: every strategy against a literal implementation that builds the full
 * draw order.
 *
 * Pool: scenarios 1 to 20 in four classes, ids 1-6, 7-9, 10-19 and 20. Relevant scenarios 1, 2, 8,
 * 12 and 20 (relevant indices 0 to 4). Training mutants kill {1, 8}, {2} and {12}; scoring mutants
 * kill {1, 8}, {12}, {20} and {2, 20}. Class kill rates: 2/6, 1/3, 1/10 and 0.
 */
class DrawStrategiesTest {

  private val classSizes = intArrayOf(6, 3, 10, 1)
  private val relevantIds = intArrayOf(1, 2, 8, 12, 20)
  private val problem =
      DrawProblem(
          classSizes = classSizes,
          relevantScenarioIds = relevantIds,
          relevantClasses = intArrayOf(0, 0, 1, 2, 3),
          trainingKills = listOf(intArrayOf(0, 2), intArrayOf(1), intArrayOf(3)),
          scoringKills = listOf(intArrayOf(0, 2), intArrayOf(3), intArrayOf(4), intArrayOf(1, 4)),
      )

  /** Class of each pool scenario id (1-based ids, index id - 1). */
  private val classOfId =
      IntArray(20) { id ->
        when {
          id < 6 -> 0
          id < 9 -> 1
          id < 19 -> 2
          else -> 3
        }
      }

  @Test
  fun `distinct sample is distinct and in range`() {
    val rng = SplittableRandom(1)
    repeat(200) {
      val n = 1 + rng.nextInt(50)
      val k = rng.nextInt(n + 1)
      val sample = DrawStrategies.distinctSample(n, k, rng)
      assertEquals(k, sample.toSet().size)
      assertTrue(sample.all { it in 0 until n })
    }
  }

  @Test
  fun `random matches the full permutation and the expectation`() {
    val means = meanTimeToKill(DrawStrategy.RANDOM)
    val literal = literalMeans { rng -> (1..20).shuffled(rng) }
    assertClose(literal, means)
    // (N + 1) / (K + 1) for N = 20.
    assertClose(doubleArrayOf(7.0, 10.5, 10.5, 7.0), means)
  }

  @Test
  fun `grouped equal matches round-robin drawing`() {
    assertClose(
        literalMeans { rng -> literalEqualOrder(rng) }, meanTimeToKill(DrawStrategy.GROUPED_EQUAL))
  }

  @Test
  fun `grouped equal keeps one class order in every round of a repetition`() {
    // Every scenario kills its own scoring mutant, so the positions are the whole draw order.
    val sizes = intArrayOf(3, 1, 2, 4)
    val classOf = sizes.withIndex().flatMap { (c, n) -> List(n) { c } }.toIntArray()
    val everyScenario =
        DrawProblem(
            classSizes = sizes,
            relevantScenarioIds = IntArray(classOf.size) { it + 1 },
            relevantClasses = classOf,
            trainingKills = emptyList(),
            scoringKills = List(classOf.size) { intArrayOf(it) },
        )
    val rng = SplittableRandom(3)
    val firstClasses = HashSet<Int>()
    repeat(2_000) {
      val positions = DrawStrategies.groupedEqualPositions(everyScenario, rng)
      assertEquals(classOf.indices.toSet(), positions.toSet())
      val drawnClasses = IntArray(classOf.size)
      positions.forEachIndexed { scenario, position -> drawnClasses[position] = classOf[scenario] }

      // Round 0 holds every class once and fixes the order of the repetition.
      val classOrder = drawnClasses.take(sizes.size)
      firstClasses += classOrder.first()
      var start = 0
      for (round in 0 until sizes.max()) {
        val expected = classOrder.filter { sizes[it] > round }
        assertEquals(
            expected, drawnClasses.slice(start until start + expected.size), "round $round")
        start += expected.size
      }
    }
    // The order itself is random: every class leads some repetition.
    assertEquals(sizes.indices.toSet(), firstClasses)
  }

  @Test
  fun `grouped weighted matches weighted class drawing`() {
    assertClose(
        literalMeans { rng -> literalWeightedOrder(rng) },
        meanTimeToKill(DrawStrategy.GROUPED_WEIGHTED))
  }

  @Test
  fun `every time to kill lies in the pool`() {
    val rng = SplittableRandom(7)
    for (strategy in DrawStrategy.entries) {
      repeat(500) {
        val ttk = DrawStrategies.timeToKill(problem, strategy, rng)
        assertTrue(ttk.all { it in 1..20 }, "$strategy gave ${ttk.toList()}")
      }
    }
  }

  private val repetitions = 40_000

  private fun meanTimeToKill(strategy: DrawStrategy): DoubleArray {
    val rng = SplittableRandom(11)
    val sums = DoubleArray(problem.scoringKills.size)
    repeat(repetitions) {
      DrawStrategies.timeToKill(problem, strategy, rng).forEachIndexed { m, t -> sums[m] += t }
    }
    return DoubleArray(sums.size) { sums[it] / repetitions }
  }

  /** Mean time to kill when the whole draw order (scenario ids) is built by [order]. */
  private fun literalMeans(order: (java.util.Random) -> List<Int>): DoubleArray {
    val rng = java.util.Random(13)
    val sums = DoubleArray(problem.scoringKills.size)
    repeat(repetitions) {
      val ids = order(rng)
      assertEquals((1..20).toList(), ids.sorted())
      problem.scoringKills.forEachIndexed { m, kills ->
        sums[m] += 1 + kills.minOf { ids.indexOf(relevantIds[it]) }
      }
    }
    return DoubleArray(sums.size) { sums[it] / repetitions }
  }

  private fun classMembers(rng: java.util.Random): List<ArrayDeque<Int>> =
      classSizes.indices.map { c ->
        ArrayDeque((1..20).filter { classOfId[it - 1] == c }.shuffled(rng))
      }

  private fun literalEqualOrder(rng: java.util.Random): List<Int> {
    val members = classMembers(rng)
    val classOrder = members.indices.shuffled(rng)
    val out = ArrayList<Int>()
    while (members.any { it.isNotEmpty() }) {
      for (c in classOrder) if (members[c].isNotEmpty()) out += members[c].removeFirst()
    }
    return out
  }

  private fun literalWeightedOrder(rng: java.util.Random): List<Int> {
    val members = classMembers(rng)
    val weights = doubleArrayOf(2.0 / 6, 1.0 / 3, 1.0 / 10, 0.0)
    val out = ArrayList<Int>()
    while (members.any { it.isNotEmpty() }) {
      val positive = members.indices.filter { members[it].isNotEmpty() && weights[it] > 0 }
      val c =
          if (positive.isNotEmpty()) {
            var u = rng.nextDouble() * positive.sumOf { weights[it] }
            positive.firstOrNull {
              u -= weights[it]
              u < 0
            } ?: positive.last()
          } else {
            members.indices.filter { members[it].isNotEmpty() }.let { it[rng.nextInt(it.size)] }
          }
      out += members[c].removeFirst()
    }
    return out
  }

  /** Means agree within 3 % (sampling error at 40,000 repetitions is well below 1 %). */
  private fun assertClose(expected: DoubleArray, actual: DoubleArray) {
    expected.indices.forEach {
      assertTrue(
          abs(expected[it] - actual[it]) <= 0.03 * expected[it],
          "mutant $it: expected ${expected[it]}, got ${actual[it]}")
    }
  }
}
