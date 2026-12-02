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

package tools.aqua.stars.coverage.significance.tickEvaluation.postEvaluation.dataclasses

import tools.aqua.stars.coverage.significance.postEvaluation.dataclasses.ScenarioInstanceFailures

/**
 * Groups all scenario instances that have at least one tick classified into [leafId] by the
 * decision-tree classifier.
 *
 * Analogous to [ScenarioFailure], which groups scenario instances by TSC instance ID.
 *
 * @property leafId Leaf node ID assigned by the decision-tree classifier.
 * @property scenarioInstanceFailures Scenario instances that have at least one row in this leaf.
 */
data class LeafFailure(
    val leafId: Int,
    val scenarioInstanceFailures: List<ScenarioInstanceFailures>,
)
