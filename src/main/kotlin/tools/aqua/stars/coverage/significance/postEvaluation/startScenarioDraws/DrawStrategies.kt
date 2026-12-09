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

import java.util.PriorityQueue
import java.util.SplittableRandom

/**
 * A draw strategy of `docs/test-bed-plan.md`, steps D and E. Every strategy draws the whole pool,
 * each scenario exactly once.
 *
 * @property label Name in the output files.
 * @property randomized Whether repetitions differ; [GREEDY] has a single order.
 */
enum class DrawStrategy(val label: String, val randomized: Boolean) {
  /** Uniform permutation of the pool. */
  RANDOM("random", true),

  /**
   * Repeatedly the scenario that kills the most training mutants not killed yet; once they are all
   * killed (or no remaining scenario adds a kill), start again. Ties by scenario id; the scenarios
   * that kill no training mutant follow in id order.
   */
  GREEDY("greedy", false),

  /**
   * Rounds over the classes, in a new random class order each round; one uniformly drawn scenario
   * per class and round, without replacement. An empty class drops out.
   */
  GROUPED_EQUAL("grouped_equal", true),

  /**
   * Each draw picks a class with probability proportional to its kill rate on the training mutants,
   * then a uniform scenario of it, without replacement. Once every class with a positive kill rate
   * is empty, every remaining class gets the same weight, so that the whole pool is drawn (D10).
   */
  GROUPED_WEIGHTED("grouped_weighted", true);

  /** Holds [byLabel]. */
  companion object {
    /**
     * The strategy with [label].
     *
     * @param label One of the labels above.
     * @return The strategy.
     */
    fun byLabel(label: String): DrawStrategy =
        entries.firstOrNull { it.label == label }
            ?: error("Unknown strategy '$label'; known: ${entries.joinToString { it.label }}")
  }
}

/**
 * Time to kill of every scoring mutant under a [DrawStrategy]: 1 + the smallest position at which a
 * scenario that kills it is drawn.
 *
 * None of the strategies builds the full draw order. Random and grouped-equal draw the positions of
 * the relevant scenarios directly from their exact distribution, grouped-weighted simulates the
 * class sequence only until every scoring mutant is killed, and greedy orders only the scenarios
 * that kill a training mutant.
 */
object DrawStrategies {

  /**
   * Time to kill of every scoring mutant, in the order of [DrawProblem.scoringKills].
   *
   * @param problem The experiment.
   * @param strategy The strategy.
   * @param rng Random source of this repetition (unused by [DrawStrategy.GREEDY]).
   * @return 1-based times to kill.
   */
  fun timeToKill(problem: DrawProblem, strategy: DrawStrategy, rng: SplittableRandom): IntArray =
      when (strategy) {
        DrawStrategy.RANDOM -> fromPositions(problem, randomPositions(problem, rng))
        DrawStrategy.GREEDY -> fromPositions(problem, greedyPositions(problem))
        DrawStrategy.GROUPED_EQUAL -> fromPositions(problem, groupedEqualPositions(problem, rng))
        DrawStrategy.GROUPED_WEIGHTED -> groupedWeightedTimeToKill(problem, rng)
      }

  /**
   * [k] distinct values of `0 until n`, uniformly chosen and in uniformly random order (Floyd's
   * algorithm, then a shuffle).
   *
   * @param n Size of the range.
   * @param k Number of values, at most [n].
   * @param rng Random source.
   * @return The values.
   */
  fun distinctSample(n: Int, k: Int, rng: SplittableRandom): IntArray {
    require(k in 0..n) { "Cannot draw $k distinct values from $n" }
    val chosen = HashSet<Int>(k * 2)
    val out = IntArray(k)
    var i = 0
    for (j in n - k until n) {
      val t = rng.nextInt(j + 1)
      out[i++] =
          if (chosen.add(t)) t
          else {
            chosen.add(j)
            j
          }
    }
    shuffle(out, rng)
    return out
  }

  /** 0-based position of every relevant scenario in a uniform permutation of the pool. */
  internal fun randomPositions(problem: DrawProblem, rng: SplittableRandom): IntArray =
      distinctSample(problem.poolSize, problem.relevantCount, rng)

  /**
   * 0-based position of every relevant scenario under [DrawStrategy.GROUPED_EQUAL].
   *
   * A scenario with rank `r` in its class (a uniform permutation of the class) is drawn in round
   * `r`. Before that round, `sum over classes of min(size, r)` scenarios have been drawn; within
   * the round, its class takes a uniform position among the classes with more than `r` scenarios,
   * the same random order for every scenario of that round.
   */
  internal fun groupedEqualPositions(problem: DrawProblem, rng: SplittableRandom): IntArray {
    val ranks = ranksInClasses(problem, rng)
    val sortedSizes = problem.classSizes.sortedArray()
    val prefix = LongArray(sortedSizes.size + 1)
    for (i in sortedSizes.indices) prefix[i + 1] = prefix[i] + sortedSizes[i]
    val classCount = sortedSizes.size

    val positions = IntArray(problem.relevantCount)
    val byRank = (0 until problem.relevantCount).sortedBy { ranks[it] }
    var start = 0
    while (start < byRank.size) {
      val rank = ranks[byRank[start]]
      var end = start
      while (end < byRank.size && ranks[byRank[end]] == rank) end++
      // Classes with at most `rank` scenarios are empty in this round.
      val smallClasses = countAtMost(sortedSizes, rank)
      val drawnBefore = prefix[smallClasses] + rank.toLong() * (classCount - smallClasses)
      // Scenarios of one round lie in different classes (ranks are distinct within a class).
      val offsets = distinctSample(classCount - smallClasses, end - start, rng)
      for (i in start until end) positions[byRank[i]] = (drawnBefore + offsets[i - start]).toInt()
      start = end
    }
    return positions
  }

  /** Time to kill under [DrawStrategy.GROUPED_WEIGHTED], simulated until all are killed. */
  internal fun groupedWeightedTimeToKill(problem: DrawProblem, rng: SplittableRandom): IntArray {
    val classCount = problem.classCount
    val ranks = ranksInClasses(problem, rng)
    val queue = Array(classCount) { c -> problem.relevantByClass[c].sortedBy { ranks[it] } }
    val next = IntArray(classCount)
    val remaining = problem.classSizes.copyOf()
    val weights =
        DoubleArray(classCount) {
          problem.classTrainingKilledPairs[it].toDouble() / problem.classSizes[it]
        }
    val weighted = FenwickSampler(weights)
    var positiveLeft = weights.count { it > 0.0 }
    var uniform: UniformClassSampler? =
        if (positiveLeft == 0) UniformClassSampler(remaining) else null

    val timeToKill = IntArray(problem.scoringKills.size)
    var unkilled = timeToKill.size
    var drawn = 0
    while (unkilled > 0) {
      check(drawn < problem.poolSize) { "Pool exhausted with $unkilled scoring mutants unkilled" }
      val c = uniform?.pick(rng) ?: weighted.pick(rng) { remaining[it] > 0 && weights[it] > 0.0 }
      val rankDrawn = problem.classSizes[c] - remaining[c]
      remaining[c]--
      val pending = queue[c]
      if (next[c] < pending.size && ranks[pending[next[c]]] == rankDrawn) {
        for (m in problem.scoringMutantsByRelevant[pending[next[c]]]) {
          if (timeToKill[m] == 0) {
            timeToKill[m] = drawn + 1
            unkilled--
          }
        }
        next[c]++
      }
      if (remaining[c] == 0) {
        if (uniform != null) {
          uniform.remove(c)
        } else {
          weighted.remove(c)
          positiveLeft--
          if (positiveLeft == 0) uniform = UniformClassSampler(remaining)
        }
      }
      drawn++
    }
    return timeToKill
  }

  /** 0-based position of every relevant scenario under [DrawStrategy.GREEDY] (lazy greedy). */
  internal fun greedyPositions(problem: DrawProblem): IntArray {
    val trainingCount = problem.trainingKills.size
    val byRelevant = problem.trainingMutantsByRelevant
    val positions = IntArray(problem.relevantCount) { -1 }
    val killed = BooleanArray(trainingCount)
    var killedCount = 0
    val candidates = (0 until problem.relevantCount).filter { byRelevant[it].isNotEmpty() }
    val taken = BooleanArray(problem.relevantCount)

    fun gain(relevant: Int): Int = byRelevant[relevant].count { !killed[it] }

    // Highest gain first, then the smallest scenario id (= smallest relevant index).
    val heap =
        PriorityQueue<IntArray>(
            maxOf(1, candidates.size), compareByDescending<IntArray> { it[0] }.thenBy { it[1] })
    fun rebuild() {
      heap.clear()
      for (r in candidates) if (!taken[r]) heap += intArrayOf(gain(r), r)
    }
    fun reset() {
      killed.fill(false)
      killedCount = 0
      rebuild()
    }

    rebuild()
    var position = 0
    while (heap.isNotEmpty()) {
      val top = heap.poll()
      val current = gain(top[1])
      when {
        current != top[0] -> heap += intArrayOf(current, top[1]) // stale gain, look again
        current == 0 -> {
          // No remaining scenario kills an unkilled mutant: start a new round.
          heap += top
          reset()
        }
        else -> {
          taken[top[1]] = true
          positions[top[1]] = position++
          for (m in byRelevant[top[1]]) {
            if (!killed[m]) {
              killed[m] = true
              killedCount++
            }
          }
          if (killedCount == trainingCount) reset()
        }
      }
    }

    // Everything else follows in id order.
    val prefixIds =
        (0 until problem.relevantCount)
            .filter { taken[it] }
            .map { problem.relevantScenarioIds[it] }
            .sorted()
            .toIntArray()
    for (r in 0 until problem.relevantCount) {
      if (positions[r] >= 0) continue
      val id = problem.relevantScenarioIds[r]
      val poolRank = problem.poolScenarioIds.binarySearch(id)
      positions[r] = position + poolRank - countBelow(prefixIds, id)
    }
    return positions
  }

  /** 1 + the smallest position of each scoring mutant's killing scenarios. */
  private fun fromPositions(problem: DrawProblem, positions: IntArray): IntArray =
      IntArray(problem.scoringKills.size) { m ->
        1 + problem.scoringKills[m].minOf { positions[it] }
      }

  /** Rank of every relevant scenario in a uniform permutation of its class. */
  private fun ranksInClasses(problem: DrawProblem, rng: SplittableRandom): IntArray {
    val ranks = IntArray(problem.relevantCount)
    problem.relevantByClass.forEachIndexed { c, relevant ->
      val sample = distinctSample(problem.classSizes[c], relevant.size, rng)
      relevant.forEachIndexed { i, r -> ranks[r] = sample[i] }
    }
    return ranks
  }

  private fun shuffle(values: IntArray, rng: SplittableRandom) {
    for (i in values.size - 1 downTo 1) {
      val j = rng.nextInt(i + 1)
      val tmp = values[i]
      values[i] = values[j]
      values[j] = tmp
    }
  }

  /** Number of entries of the ascending [sorted] that are at most [value]. */
  private fun countAtMost(sorted: IntArray, value: Int): Int {
    var lo = 0
    var hi = sorted.size
    while (lo < hi) {
      val mid = (lo + hi) ushr 1
      if (sorted[mid] <= value) lo = mid + 1 else hi = mid
    }
    return lo
  }

  /** Number of entries of the ascending [sorted] that are below [value]. */
  private fun countBelow(sorted: IntArray, value: Int): Int = countAtMost(sorted, value - 1)

  /** Picks a class with probability proportional to its weight (Fenwick tree of weights). */
  private class FenwickSampler(weights: DoubleArray) {
    private val n = weights.size
    private val tree = DoubleArray(n + 1)
    private val weight = weights.copyOf()
    private var total = 0.0
    private val topBit = Integer.highestOneBit(maxOf(1, n))

    init {
      for (i in 0 until n) if (weight[i] > 0.0) add(i, weight[i])
    }

    private fun add(index: Int, delta: Double) {
      total += delta
      var i = index + 1
      while (i <= n) {
        tree[i] += delta
        i += i and -i
      }
    }

    /** Sets the weight of [index] to zero. */
    fun remove(index: Int) {
      add(index, -weight[index])
      weight[index] = 0.0
    }

    /** A class drawn by weight; draws again in the rare case rounding hits an invalid class. */
    fun pick(rng: SplittableRandom, isValid: (Int) -> Boolean): Int {
      while (true) {
        var u = rng.nextDouble() * total
        var index = 0
        var mask = topBit
        while (mask > 0) {
          val probe = index + mask
          if (probe <= n && tree[probe] <= u) {
            u -= tree[probe]
            index = probe
          }
          mask = mask ushr 1
        }
        val c = minOf(index, n - 1)
        if (isValid(c)) return c
      }
    }
  }

  /** Picks one of the non-empty classes with equal probability. */
  private class UniformClassSampler(remaining: IntArray) {
    private val classes = remaining.indices.filter { remaining[it] > 0 }.toIntArray()
    private val slot = IntArray(remaining.size) { -1 }
    private var size = classes.size

    init {
      classes.forEachIndexed { i, c -> slot[c] = i }
    }

    /** A uniformly drawn non-empty class. */
    fun pick(rng: SplittableRandom): Int = classes[rng.nextInt(size)]

    /** Removes the emptied class [c]. */
    fun remove(c: Int) {
      val i = slot[c]
      val last = classes[size - 1]
      classes[i] = last
      slot[last] = i
      slot[c] = -1
      size--
    }
  }
}
