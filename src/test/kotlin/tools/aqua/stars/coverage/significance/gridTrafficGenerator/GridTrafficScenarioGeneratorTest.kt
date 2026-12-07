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

package tools.aqua.stars.coverage.significance.gridTrafficGenerator

import kotlin.io.path.Path
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tools.aqua.stars.coverage.significance.MAX_SPEED_ABOVE_START_SPEED_KMH
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridVehicleType.CALM
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridVehicleType.NORMAL
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridVehicleType.SPEEDY
import tools.aqua.stars.coverage.significance.tsc.VEHICLE_BESIDES_MAX_DISTANCE_METERS
import tools.aqua.stars.coverage.significance.tsc.VEHICLE_IN_BEHIND_MAX_DISTANCE_METERS_TO
import tools.aqua.stars.coverage.significance.tsc.VEHICLE_IN_BEHIND_MIN_DISTANCE_METERS_FROM
import tools.aqua.stars.coverage.significance.tsc.VEHICLE_IN_FRONT_MAX_DISTANCE_METERS_TO
import tools.aqua.stars.coverage.significance.tsc.VEHICLE_IN_FRONT_MIN_DISTANCE_METERS_FROM
import tools.aqua.stars.data.sumo.xml.SumoImporter

/** Tests for [GridTrafficScenarioGenerator]. */
class GridTrafficScenarioGeneratorTest {

  /** A small configuration: 3 ego lanes x 1 ego speed x 3^8 cell patterns = 19,683. */
  private val small =
      GridTrafficScenarioGenerator(
          egoSpeedsKmh = listOf(100),
          otherSpeedsKmh = listOf(70, 130),
          typeBySpeedKmh = mapOf(70 to CALM, 130 to SPEEDY))

  /** The default configuration enumerates 3 x 3 x 5^8 configurations. */
  @Test
  fun `the default configuration has 3,515,625 scenarios`() {
    val generator = GridTrafficScenarioGenerator()
    assertEquals(390_625L, generator.patternCount)
    assertEquals(3_515_625L, generator.configurationCount)
    assertEquals(3_515_625L, generator.scenarioCount)
    assertEquals(7_031_241L, generator.copy(additionalPositionDraws = 1).scenarioCount)
    assertEquals(10_546_857L, generator.copy(additionalPositionDraws = 2).scenarioCount)
  }

  /** Every index yields one scenario, except later draws of ego-only configurations. */
  @Test
  fun `a small configuration with two draws yields every scenario once`() {
    val generator = small.copy(additionalPositionDraws = 1)
    val scenarios = generator.generateAll().toList()

    assertEquals(2 * 19_683L - 3, generator.scenarioCount)
    assertEquals(generator.scenarioCount, scenarios.size.toLong())
    assertEquals(scenarios.size, scenarios.map { it.id }.toSet().size, "ids are not unique")
    assertEquals(
        generator.configurationCount, scenarios.count { it.positionDrawIndex == 0 }.toLong())
    scenarios.forEachIndexed { position, scenario ->
      assertEquals(
          position.toLong(), generator.scenariosBefore(checkNotNull(scenario.enumerationIndex)))
    }
    scenarios.forEach { assertStartConditions(generator, it) }
    assertNull(generator.scenarioAt(generator.configurationCount), "ego-only configuration, draw 1")
  }

  /** The enumeration index decodes into ego speed, ego lane and one speed digit per cell. */
  @Test
  fun `the enumeration index encodes ego speed, ego lane and the speed in every cell`() {
    val generator = GridTrafficScenarioGenerator()
    val random = Random(7)
    repeat(2_000) {
      val index = random.nextLong(generator.indexCount)
      val scenario = assertNotNull(generator.scenarioAt(index))
      assertEquals(index, scenario.enumerationIndex)
      assertEquals(0, scenario.positionDrawIndex)

      val egoSlot = index / generator.patternCount
      assertEquals((egoSlot % GRID_SIZE).toInt(), scenario.egoLane)
      assertEquals(
          generator.egoSpeedsKmh[(egoSlot / GRID_SIZE).toInt()],
          assertNotNull(scenario.spawnAt(MIDDLE_ROW, scenario.egoLane)).speedKmh)

      var digits = index % generator.patternCount
      for (cell in 0 until CELL_COUNT) {
        if (cell == cellIndex(MIDDLE_ROW, scenario.egoLane)) continue
        val digit = (digits % (generator.otherSpeedsKmh.size + 1)).toInt()
        digits /= generator.otherSpeedsKmh.size + 1
        val spawn = scenario.spawnAt(cell / GRID_SIZE, cell % GRID_SIZE)
        if (digit == 0) {
          assertNull(spawn)
        } else {
          val vehicle = assertNotNull(spawn)
          assertEquals(generator.otherSpeedsKmh[digit - 1], vehicle.speedKmh)
          assertEquals(generator.typeBySpeedKmh[vehicle.speedKmh], vehicle.type)
        }
      }
      assertStartConditions(generator, scenario)
    }
  }

  /** Positions of a randomized draw depend only on the seed and the index. */
  @Test
  fun `the same seed gives the same scenarios and another seed different positions`() {
    val generator = GridTrafficScenarioGenerator(additionalPositionDraws = 1)
    // Indices of draw 1 (the configurations' randomized draw), spread across the configuration
    // space.
    val indices = (0 until 200).map { generator.configurationCount + it * 17_573L }
    val first = indices.map { generator.scenarioAt(it) }
    val second = indices.map { generator.scenarioAt(it) }
    val otherSeed = indices.map { generator.copy(seed = 2).scenarioAt(it) }

    assertEquals(first, second)
    assertNotEquals(first.map { it?.id }, otherSeed.map { it?.id })
  }

  /** Every draw of a configuration differs from the earlier draws. */
  @Test
  fun `the draws of a configuration differ`() {
    val generator = GridTrafficScenarioGenerator(additionalPositionDraws = 2)
    val random = Random(11)
    repeat(300) {
      val configuration = random.nextLong(generator.configurationCount)
      val draws =
          (0 until 3).mapNotNull {
            generator.scenarioAt(it * generator.configurationCount + configuration)
          }
      assertEquals(draws.size, draws.map { it.id }.toSet().size)
      draws.forEach { assertStartConditions(generator, it) }
    }
  }

  /** The rows are the TSC's behind, beside and in-front windows around the ego. */
  @Test
  fun `the rows match the TSC windows`() {
    val generator = GridTrafficScenarioGenerator()
    val ego = (generator.i1Start + generator.i1End) / 2
    assertEquals(135.0f, ego)
    assertEquals(ego - VEHICLE_IN_BEHIND_MAX_DISTANCE_METERS_TO, generator.i0Start)
    assertEquals(ego - VEHICLE_IN_BEHIND_MIN_DISTANCE_METERS_FROM, generator.i0End)
    assertEquals(ego - VEHICLE_BESIDES_MAX_DISTANCE_METERS, generator.i1Start)
    assertEquals(ego + VEHICLE_BESIDES_MAX_DISTANCE_METERS, generator.i1End)
    assertEquals(ego + VEHICLE_IN_FRONT_MIN_DISTANCE_METERS_FROM, generator.i2Start)
    assertEquals(ego + VEHICLE_IN_FRONT_MAX_DISTANCE_METERS_TO, generator.i2End)
  }

  /** With the default speeds, every vehicle of every draw-0 scenario stands at its cell centre. */
  @Test
  fun `the default draw 0 keeps every vehicle at its cell centre`() {
    val generator = GridTrafficScenarioGenerator()
    val centres = centresOf(generator)
    val statistics = DrawStatistics()
    var count = 0L
    generator.generateAll(statistics = statistics).forEach { scenario ->
      if (count++ % 1_000L == 0L) {
        scenario.placements.forEach { assertEquals(centres[it.row], it.positionMeters) }
        assertStartConditions(generator, scenario)
      }
    }
    assertEquals(generator.scenarioCount, count)
    assertEquals(0L, statistics.centreLaneRedraws)
  }

  /**
   * With speeds the rows are not wide enough for, draw 0 keeps a lane at its cell centres when the
   * centres satisfy the start conditions and draws it at random otherwise; either way the start
   * conditions hold.
   */
  @Test
  fun `draw 0 moves only the lanes whose centres violate the start conditions`() {
    // 140 km/h behind 60 km/h: 67.5 m at 22.2 m/s is a 3.0 s time to collision.
    val generator =
        small.copy(
            otherSpeedsKmh = listOf(60, 140), typeBySpeedKmh = mapOf(60 to CALM, 140 to SPEEDY))
    val centres = centresOf(generator)
    val statistics = DrawStatistics()
    generator.generateAll(statistics = statistics).forEach { scenario ->
      assertStartConditions(generator, scenario)
      scenario.placements
          .groupBy { it.lane }
          .values
          .forEach { lane ->
            val centred = lane.map { it.copy(positionMeters = centres[it.row]) }
            if (startConditionsHold(generator, centred)) {
              lane.forEach {
                assertEquals(centres[it.row], it.positionMeters, "$it in ${scenario.id}")
              }
            }
          }
    }
    assertTrue(statistics.centreLaneRedraws > 0, "no draw-0 lane violated the start conditions")
  }

  /** Draw 0 is reproducible, including the lanes it draws at random. */
  @Test
  fun `draw 0 is reproducible`() {
    val generator =
        small.copy(
            otherSpeedsKmh = listOf(60, 140), typeBySpeedKmh = mapOf(60 to CALM, 140 to SPEEDY))
    assertEquals(generator.generateAll().toList(), generator.generateAll().toList())
  }

  /** The cell centres of [generator], by row. */
  private fun centresOf(generator: GridTrafficScenarioGenerator): List<Float> =
      listOf(
          (generator.i0Start + generator.i0End) / 2,
          (generator.i1Start + generator.i1End) / 2,
          (generator.i2Start + generator.i2End) / 2)

  /** Invalid configurations are rejected. */
  @Test
  fun `invalid configurations are rejected`() {
    assertFailsWith<IllegalArgumentException> {
      GridTrafficScenarioGenerator(otherSpeedsKmh = listOf(70, 80))
    }
    assertFailsWith<IllegalArgumentException> {
      GridTrafficScenarioGenerator(additionalPositionDraws = -1)
    }
    assertFailsWith<IllegalArgumentException> {
      GridTrafficScenarioGenerator(egoSpeedsKmh = listOf(80, 80))
    }
  }

  /** Command-line arguments override the defaults. */
  @Test
  fun `fromArgs reads every argument`() {
    val generator =
        GridTrafficScenarioGenerator.fromArgs(
            arrayOf(
                "--egoSpeeds=90",
                "--otherSpeeds=60,120",
                "--types=60:CALM, 120:NORMAL",
                "--additionalPositionDraws=2",
                "--minStartGap=5",
                "--minStartTtc=3",
                "--maxAttempts=50"))
    assertEquals(
        GridTrafficScenarioGenerator(
            egoSpeedsKmh = listOf(90),
            otherSpeedsKmh = listOf(60, 120),
            typeBySpeedKmh = mapOf(60 to CALM, 120 to NORMAL),
            additionalPositionDraws = 2,
            minStartGapMeters = 5.0,
            minStartTtcSeconds = 3.0,
            maxAttempts = 50),
        generator)
    assertEquals(GridTrafficScenarioGenerator(), GridTrafficScenarioGenerator.fromArgs(arrayOf()))
  }

  /** SUMO rejects a start speed above the vType's maximum speed. */
  @Test
  fun `every vehicle type has a vType that admits every configured speed`() {
    val generator = GridTrafficScenarioGenerator()
    listOf(Path("sumoData/experiment/vTypes.add.xml"), Path("src/test/resources/vTypes.add.xml"))
        .forEach { file ->
          val vTypes = SumoImporter.parseVehicleTypesAddFile(file).vehicleTypeById
          generator.typeBySpeedKmh.forEach { (speedKmh, type) ->
            val vType = assertNotNull(vTypes[type.sumoId], "$file has no vType ${type.sumoId}")
            val maxSpeedMps = vType.rawAttributes.getValue("maxSpeed").toDouble()
            assertTrue(
                maxSpeedMps >= (speedKmh + MAX_SPEED_ABOVE_START_SPEED_KMH) / 3.6,
                "${type.sumoId} in $file has maxSpeed $maxSpeedMps m/s, too low for $speedKmh km/h")
          }
        }
  }

  /**
   * Asserts that every vehicle of [scenario] lies in its cell on the 0.1 m grid and that
   * consecutive vehicles on every lane keep [GridTrafficScenarioGenerator.minStartGapMeters] and
   * [GridTrafficScenarioGenerator.minStartTtcSeconds], in every draw including draw 0.
   */
  private fun assertStartConditions(
      generator: GridTrafficScenarioGenerator,
      scenario: GeneratedScenario,
  ) {
    val rows =
        listOf(
            generator.i0Start..<generator.i0End,
            generator.i1Start..<generator.i1End,
            generator.i2Start..<generator.i2End)
    scenario.placements.forEach { spawn ->
      assertTrue(spawn.positionMeters in rows[spawn.row], "$spawn outside its row")
      val tenths = spawn.positionMeters * 10
      assertTrue(abs(tenths - tenths.roundToInt()) < 1e-3, "$spawn not on the 0.1 m grid")
    }
    scenario.placements
        .groupBy { it.lane }
        .values
        .forEach { lane ->
          assertTrue(startConditionsHold(generator, lane), "start conditions in ${scenario.id}")
        }
  }

  /**
   * Whether consecutive vehicles of [lane] (one lane's spawns) keep the minimum start gap and time
   * to collision of [generator].
   */
  private fun startConditionsHold(
      generator: GridTrafficScenarioGenerator,
      lane: List<Spawn>,
  ): Boolean =
      lane
          .sortedBy { it.positionMeters }
          .zipWithNext()
          .all { (follower, leader) ->
            val gap =
                leader.positionMeters - follower.positionMeters - generator.vehicleLengthMeters
            val closingSpeedMps = follower.placementSpeedMps - leader.placementSpeedMps
            gap >= generator.minStartGapMeters - 1e-6 &&
                (closingSpeedMps <= 1e-9 ||
                    gap / closingSpeedMps >= generator.minStartTtcSeconds - 1e-6)
          }
}
