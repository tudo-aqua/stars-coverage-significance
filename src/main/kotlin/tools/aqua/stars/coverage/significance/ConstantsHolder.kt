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

/** Base directory for all data. */
const val BASE_DIR = "sumoData"
/** Directory paths for grid traffic scenarios. */
const val EXPERIMENT_DIR = "$BASE_DIR/experiment"
/** Directory of the FCD replay script and config, and default output of `RunManualReplay.kt`. */
const val FCD_DIR = "$BASE_DIR/fcdReplay"
/** Name of the network file. */
const val NETWORK_FILE_NAME = "gridHighway.net.xml"
/** Number of parallel threads to use for experiment runs. */
val parallelism = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
/** Seed for scenario generation and evaluation. Keep this constant to get reproducible results. */
const val SEED = 1
/** Size of the buffer (in seconds) to use when importing tick sequences. */
const val BUFFER_SIZE_IN_SECONDS = 10.0
/** When importing tick sequences, only take ticks at every X milliseconds. This reduces memory */
const val TAKE_ONLY_TICKS_AT_X_MILLIS = 100
/**
 * Each background vehicle's own maximum speed lies this many km/h above its start speed (see
 * [tools.aqua.stars.coverage.significance.gridTrafficGenerator.Spawn.maxSpeedMps]).
 */
const val MAX_SPEED_ABOVE_START_SPEED_KMH = 10

/** Maximum length of a scenario in seconds. */
const val MAX_LENGTH_OF_SCENARIO_IN_SECONDS = 4.2
/** Size of the buffer (in number of ticks) to use when importing tick sequences. */
const val BUFFER_SIZE = ((BUFFER_SIZE_IN_SECONDS * 1000) / TAKE_ONLY_TICKS_AT_X_MILLIS).toInt()
/** Class name of the outside-check controller, which is not a mutant of the autopilot. */
const val AI_PILOT_CLASS_NAME = "AiPilot"
