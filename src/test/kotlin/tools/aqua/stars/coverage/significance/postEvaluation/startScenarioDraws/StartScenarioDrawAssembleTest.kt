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

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import tools.aqua.stars.coverage.significance.postEvaluation.startScenarioDraws.StartScenarioDrawExperiment.KillRow

/**
 * Tests for [StartScenarioDrawExperiment.assemble], scoring on the tree's own oracle and on another
 * one (D28).
 *
 * Scenarios 1 to 10, leaves A (1-5, id 100) and B (6-10, id 200). Controllers: baseline 1, AiPilot
 * 2, training mutants 3 and 4, a duplicate 5.
 * - Training oracle (e.g. TG): the baseline violates 1; mutant 3 kills 2 and 6, mutant 4 kills 7.
 * - Scoring oracle (e.g. G0): the baseline violates 10; mutants 4 and 5 kill 6 (same kill set),
 *   mutant 3 kills 1 and 10, AiPilot kills 3.
 */
class StartScenarioDrawAssembleTest {

  private val leaves = (1..10).map { it to if (it <= 5) 100 else 200 }.asSequence()
  private val roles =
      mapOf(
          1 to "baseline", 2 to "aipilot", 3 to "train_score", 4 to "train_score", 5 to "duplicate")
  private val trainRows =
      listOf(KillRow(1, 1), KillRow(2, 3), KillRow(6, 3), KillRow(7, 4), KillRow(1, 4))
  private val scoreRows =
      listOf(
          KillRow(10, 1),
          KillRow(6, 4),
          KillRow(6, 5),
          KillRow(1, 3),
          KillRow(10, 3),
          KillRow(3, 2))

  /** Without a scoring file the pool and the mutants are the tree's own. */
  @Test
  fun `own oracle uses the tree's pool and scoring mutants`() {
    val a = StartScenarioDrawExperiment.assemble(leaves, roles, trainRows, null)
    assertEquals(9, a.trainPoolSize)
    assertEquals(9, a.problem.poolSize)
    assertContentEquals(intArrayOf(4, 5), a.problem.classSizes)
    assertEquals(listOf(3, 4), a.scoringMutants)
    assertEquals(3L, a.trainKilledPairs) // scenario 1 is the baseline's, so 4 kills only 7
    assertContentEquals(intArrayOf(2, 6, 7), a.problem.relevantScenarioIds)
  }

  /**
   * With a scoring file the pool loses the scoring baseline's scenario (10) instead of the training
   * baseline's (1); AiPilot never scores; mutant 5 duplicates mutant 4 and is dropped.
   */
  @Test
  fun `cross-scoring takes pool and scoring mutants from the scoring oracle`() {
    val a = StartScenarioDrawExperiment.assemble(leaves, roles, trainRows, scoreRows)
    assertEquals(9, a.trainPoolSize) // still checked against the tree run
    assertEquals(9, a.problem.poolSize)
    assertContentEquals(intArrayOf(5, 4), a.problem.classSizes)
    assertEquals(listOf(3, 4), a.scoringMutants)
    assertEquals(1, a.duplicateScoring)
    assertEquals(0, a.skippedScoring) // AiPilot is no candidate; 3, 4 and 5 all kill

    val ids = a.problem.relevantScenarioIds
    fun scenarios(kills: IntArray) = kills.map { ids[it] }
    // Mutant 3 kills only scenario 1 in the scoring pool (10 is the scoring baseline's).
    assertEquals(listOf(1), scenarios(a.problem.scoringKills[0]))
    assertEquals(listOf(6), scenarios(a.problem.scoringKills[1]))
    // Training kills keep their own D9 filter: 3 kills {2, 6}, 4 kills {7}.
    assertEquals(listOf(2, 6), scenarios(a.problem.trainingKills[0]))
    assertEquals(listOf(7), scenarios(a.problem.trainingKills[1]))
  }
}
