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

package tools.aqua.stars.coverage.significance

import kotlin.test.Test
import kotlin.test.assertEquals
import tools.aqua.stars.coverage.significance.metrics.ScenarioMutantOutcomeMetric

/** Tests for [formatTickValues]. */
class RunManualReplayTest {

  private fun tick(millis: Long, rearTtc: Float?) =
      ScenarioMutantOutcomeMetric.TickValues(
          tickTimeMillis = millis,
          egoLane = 1,
          egoSpeedMps = 20f,
          inLaneChangeWindow = false,
          egoInAccident = false,
          frontTtc = null,
          frontTg = null,
          rearTtc = rearTtc,
          rearTg = null,
          rearTtcAfterLc = null,
          rearTgAfterLc = null,
          frontLeftTtc = null,
          frontLeftTg = null,
          frontRightTtc = null,
          frontRightTg = null,
          rearLeftTtc = null,
          rearLeftTg = null,
          rearRightTtc = null,
          rearRightTg = null,
      )

  /** Every tick gets a row with its `rear_ttc`, and the last row holds the minimum. */
  @Test
  fun `lists every tick and the minimum`() {
    val lines = formatTickValues(listOf(tick(0, 3f), tick(100, null), tick(200, 1.5f))).lines()
    // Cells are right-aligned, so every cell of a column ends where its header ends.
    fun column(name: String): List<String> {
      val end = lines[0].indexOf(name) + name.length
      return lines.drop(1).filter { it.isNotBlank() }.map { it.substring(0, end).split(' ').last() }
    }

    assertEquals(listOf("0.0", "0.1", "0.2", "min"), column("t_s"))
    assertEquals(listOf("3.000", "-", "1.500", "1.500"), column("rear_ttc"))
  }

  /** The blinkers come last, one text per tick, and the `min` row has none. */
  @Test
  fun `appends the blinkers column`() {
    val lines = formatTickValues(listOf(tick(0, 3f), tick(100, null)), listOf("p:L", "")).lines()
    assertEquals(true, lines[0].endsWith("blinkers"))
    assertEquals(true, lines[1].endsWith("p:L"))
    assertEquals(true, lines[3].startsWith("min") && !lines[3].endsWith("p:L"))
  }
}
