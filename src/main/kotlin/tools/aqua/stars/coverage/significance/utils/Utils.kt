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

package tools.aqua.stars.coverage.significance.utils

import kotlinx.serialization.json.Json
import tools.aqua.stars.core.serialization.tsc.SerializableTSCNode
import tools.aqua.stars.core.tsc.TSC
import tools.aqua.stars.core.tsc.instance.TSCInstance
import tools.aqua.stars.core.tsc.node.TSCNode
import tools.aqua.stars.coverage.significance.db.dataclasses.TSCEntry

/** JSON configuration for serialization and deserialization. */
val jsonConfiguration: Json = Json { isLenient = true }

/**
 * Extension function to convert a [SerializableTSCNode] to its JSON string representation.
 *
 * @return JSON string representation of the [SerializableTSCNode].
 */
fun SerializableTSCNode.getJsonString(): String = jsonConfiguration.encodeToString(this)

/**
 * Extension function to convert a [TSCInstance] or [TSC] to its JSON string representation.
 *
 * @return JSON string representation of the [TSCInstance] or [TSC].
 */
fun TSCInstance<*, *, *, *>.getJsonString(): String =
    SerializableTSCNode(this.rootNode).getJsonString()

/**
 * Extension function to convert a [TSC] to its JSON string representation.
 *
 * @return JSON string representation of the [TSC].
 */
fun TSC<*, *, *, *>.getJsonString(): String = SerializableTSCNode(this.rootNode).getJsonString()

/**
 * Returns a set of all feature names in the TSC.
 *
 * @return Set of all feature names in the TSC.
 */
fun TSC<*, *, *, *>.getSetOfAllFeatureNames(): Set<String> =
    this.rootNode.getSetOfAllFeatureNames() - "CONST_TRUE"

/**
 * Returns a set of all feature names in the TSC node and its children.
 *
 * @return Set of all feature names in the TSC node and its children.
 */
private fun TSCNode<*, *, *, *>.getSetOfAllFeatureNames(): Set<String> =
    setOf(this.label) + this.edges.flatMap { it.destination.getSetOfAllFeatureNames() }

/**
 * Converts a [TSC] to a [TSCEntry].
 *
 * @return Converted [TSCEntry].
 * @receiver TSC The [TSC] to convert.
 */
fun TSC<
    *,
    *,
    *,
    *,
>
    .toTSCEntry() =
    TSCEntry(
        tscJson = SerializableTSCNode(this.rootNode).getJsonString(),
        possibleTSCInstancesCount = this.instanceCount.toInt())

/**
 * Generates a SUMO vehicle id: `"ego"` for the ego vehicle (there is only ever one), or
 * `"<vehicleType>_<indexWithinType>"` for every other vehicle (e.g. `"calm_1"`, `"speedy_2"`).
 *
 * [indexWithinType] must be assigned by the caller as a 1-based, per-scenario count of vehicles
 * seen so far with the same [vehicleType] (e.g. via a `mutableMapOf<String, Int>()` counter
 * incremented while iterating a scenario's placements in a fixed order) — this function does not
 * track state itself, so callers processing the same placement list in the same order will
 * naturally compute matching ids across separate calls (e.g. a route-export pass and a live
 * simulation pass over the same scenario).
 *
 * @param vehicleType Type label of the vehicle (see
 *   [tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridVehicleType.idLabel]).
 * @param indexWithinType 1-based count of vehicles of [vehicleType] seen so far in this scenario;
 *   ignored when [vehicleType] is `"ego"`.
 * @return Generated vehicle id.
 */
fun getVehicleId(vehicleType: String, indexWithinType: Int): String =
    if (vehicleType == "ego") vehicleType else "${vehicleType}_$indexWithinType"

/**
 * Pairs each element with a 1-based index counting occurrences sharing the same [keyOf] value, in
 * list order — the exact per-type bookkeeping [getVehicleId]'s `indexWithinType` needs, factored
 * out so every call site doesn't hand-roll its own counter map.
 *
 * @param T Element type.
 * @param keyOf Grouping key for an element (e.g. a vehicle's type label).
 * @return This list's elements paired with their 1-based index within their [keyOf] group.
 */
fun <T> List<T>.indexedByKey(keyOf: (T) -> String): List<Pair<T, Int>> {
  val counters = mutableMapOf<String, Int>()
  return map { item ->
    val key = keyOf(item)
    val index = (counters[key] ?: 0) + 1
    counters[key] = index
    item to index
  }
}
