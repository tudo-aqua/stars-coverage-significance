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

/**
 * One draw experiment (`docs/test-bed-plan.md`, steps D and E), reduced to what the strategies
 * need.
 *
 * The pool of [poolSize] starting scenarios is split into classes of [classSizes] scenarios (the
 * leaves of a tree). Only the *relevant* scenarios, those that kill at least one training or
 * scoring mutant, are listed one by one; every other scenario only counts towards the size of its
 * class. This is exact: whatever is drawn in between, a time to kill depends only on the positions
 * of the relevant scenarios.
 *
 * @property classSizes Pool scenarios per class; every class has at least one.
 * @property poolScenarioIds Ids of all pool scenarios, strictly ascending (greedy draws the
 *   scenarios that kill no training mutant in id order).
 * @property relevantScenarioIds Ids of the relevant scenarios, strictly ascending; a relevant
 *   scenario is addressed by its index in this array.
 * @property relevantClasses Class of each relevant scenario.
 * @property trainingKills Per training mutant, the relevant scenarios it kills.
 * @property scoringKills Per scoring mutant, the relevant scenarios it kills; never empty.
 */
class DrawProblem(
    val classSizes: IntArray,
    val poolScenarioIds: IntArray,
    val relevantScenarioIds: IntArray,
    val relevantClasses: IntArray,
    val trainingKills: List<IntArray>,
    val scoringKills: List<IntArray>,
) {
  /** Number of pool scenarios. */
  val poolSize: Int = classSizes.sum()

  /** Number of classes. */
  val classCount: Int = classSizes.size

  /** Number of relevant scenarios. */
  val relevantCount: Int = relevantScenarioIds.size

  /** Relevant scenarios of each class. */
  val relevantByClass: Array<IntArray>

  /** Scoring mutants each relevant scenario kills. */
  val scoringMutantsByRelevant: Array<IntArray> = invert(scoringKills, relevantCount)

  /** Training mutants each relevant scenario kills. */
  val trainingMutantsByRelevant: Array<IntArray> = invert(trainingKills, relevantCount)

  /** Killed (scenario, training mutant) pairs per class. */
  val classTrainingKilledPairs: LongArray

  init {
    require(classSizes.isNotEmpty() && classSizes.all { it > 0 }) {
      "Every class needs at least one scenario"
    }
    require(poolScenarioIds.size == poolSize) {
      "poolScenarioIds has ${poolScenarioIds.size} ids, the classes hold $poolSize scenarios"
    }
    require(isStrictlyAscending(poolScenarioIds)) { "poolScenarioIds must be strictly ascending" }
    require(isStrictlyAscending(relevantScenarioIds)) {
      "relevantScenarioIds must be strictly ascending"
    }
    require(relevantClasses.size == relevantCount) { "One class per relevant scenario expected" }
    require(relevantClasses.all { it in 0 until classCount }) { "Class index out of range" }
    require(relevantScenarioIds.all { poolScenarioIds.binarySearch(it) >= 0 }) {
      "Every relevant scenario must be in the pool"
    }
    require(
        (trainingKills + scoringKills).all { kills -> kills.all { it in 0 until relevantCount } }) {
          "Kill index out of range"
        }
    require(scoringKills.all { it.isNotEmpty() }) { "Every scoring mutant must kill somewhere" }

    val byClass = Array(classCount) { ArrayList<Int>() }
    relevantClasses.forEachIndexed { relevant, c -> byClass[c] += relevant }
    relevantByClass = Array(classCount) { byClass[it].toIntArray() }
    relevantByClass.forEachIndexed { c, relevant ->
      require(relevant.size <= classSizes[c]) {
        "Class $c has ${relevant.size} relevant scenarios but only ${classSizes[c]} scenarios"
      }
    }

    classTrainingKilledPairs = LongArray(classCount)
    trainingMutantsByRelevant.forEachIndexed { relevant, mutants ->
      classTrainingKilledPairs[relevantClasses[relevant]] += mutants.size.toLong()
    }
  }

  private companion object {
    fun isStrictlyAscending(values: IntArray): Boolean =
        (1 until values.size).all { values[it - 1] < values[it] }

    /** Turns "per mutant, its scenarios" into "per scenario, its mutants". */
    fun invert(kills: List<IntArray>, relevantCount: Int): Array<IntArray> {
      val lists = Array(relevantCount) { ArrayList<Int>() }
      kills.forEachIndexed { mutant, relevant -> relevant.forEach { lists[it] += mutant } }
      return Array(relevantCount) { lists[it].toIntArray() }
    }
  }
}
