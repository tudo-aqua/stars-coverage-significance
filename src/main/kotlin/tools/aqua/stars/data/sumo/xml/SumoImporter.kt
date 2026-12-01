/*
 * Copyright 2025-2026 The STARS Coverage Significance Authors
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

package tools.aqua.stars.data.sumo.xml

import java.nio.file.Path
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader
import tools.aqua.stars.data.sumo.dataclasses.routeData.TypeParameter
import tools.aqua.stars.data.sumo.dataclasses.routeData.VehicleTypeDefinition
import tools.aqua.stars.data.sumo.dataclasses.staticData.BoundaryBox
import tools.aqua.stars.data.sumo.dataclasses.staticData.Connection
import tools.aqua.stars.data.sumo.dataclasses.staticData.ConnectionDirection
import tools.aqua.stars.data.sumo.dataclasses.staticData.ConnectionSignalState
import tools.aqua.stars.data.sumo.dataclasses.staticData.Edge
import tools.aqua.stars.data.sumo.dataclasses.staticData.Junction
import tools.aqua.stars.data.sumo.dataclasses.staticData.JunctionType
import tools.aqua.stars.data.sumo.dataclasses.staticData.Lane
import tools.aqua.stars.data.sumo.dataclasses.staticData.Location
import tools.aqua.stars.data.sumo.dataclasses.staticData.Point
import tools.aqua.stars.data.sumo.dataclasses.staticData.ProjToken
import tools.aqua.stars.data.sumo.dataclasses.staticData.ProjValue
import tools.aqua.stars.data.sumo.dataclasses.staticData.Projection
import tools.aqua.stars.data.sumo.dataclasses.staticData.RoadNetwork
import tools.aqua.stars.data.sumo.xml.importer.ConnectionRaw
import tools.aqua.stars.data.sumo.xml.importer.EdgeRaw
import tools.aqua.stars.data.sumo.xml.importer.JunctionRaw
import tools.aqua.stars.data.sumo.xml.importer.LaneRaw
import tools.aqua.stars.data.sumo.xml.importer.VehicleTypesFile

@SuppressWarnings("StringLiteralDuplication")
/** Importer for the static SUMO input files: the road network and the vehicle types. */
object SumoImporter {

  /** Collector for non-fatal import warnings. */
  private val warnings: MutableList<String> = mutableListOf()

  /**
   * Parses a SUMO vehicle types additional file (`*.add.xml`) into a [VehicleTypesFile].
   *
   * @param vTypesFilePath Path to the vehicle types additional file.
   * @return Parsed [VehicleTypesFile].
   */
  fun parseVehicleTypesAddFile(vTypesFilePath: Path): VehicleTypesFile {
    val reader = createXmlReader(vTypesFilePath)
    val vTypes = mutableListOf<VehicleTypeDefinition>()

    while (reader.hasNext()) {
      val eventType = reader.next()
      if (eventType != XMLStreamConstants.START_ELEMENT) continue
      if (reader.localName == "vType") vTypes += parseVType(reader)
    }

    reader.close()
    return VehicleTypesFile(vehicleTypes = vTypes)
  }

  /**
   * Parses a `<vType ...>...</vType>` element.
   *
   * @param reader XML reader positioned at `<vType>`.
   * @return Parsed [VehicleTypeDefinition].
   */
  private fun parseVType(reader: XMLStreamReader): VehicleTypeDefinition {
    val typeId = reader.attribute("id") ?: ""
    val vClass = reader.attribute("vClass") ?: ""
    val minGap = reader.attribute("minGap")?.toDoubleOrNull() ?: 0.0
    val tau = reader.attribute("tau")?.toDoubleOrNull() ?: 0.0

    val rawAttributes =
        (0 until reader.attributeCount).associate { idx ->
          reader.getAttributeLocalName(idx) to (reader.getAttributeValue(idx) ?: "")
        }

    val params = mutableListOf<TypeParameter>()

    // consume until </vType>
    while (reader.hasNext()) {
      val ev = reader.next()
      if (ev == XMLStreamConstants.START_ELEMENT && reader.localName == "param") {
        params += parseTypeParam(reader)
      } else if (ev == XMLStreamConstants.END_ELEMENT && reader.localName == "vType") {
        break
      }
    }

    return VehicleTypeDefinition(
        typeId = typeId,
        vehicleClass = vClass,
        minGapMeters = minGap,
        tauSeconds = tau,
        parameters = params,
        rawAttributes = rawAttributes)
  }

  /** Parses a `<param key="..." value="..."/>` inside `<vType>`. */
  private fun parseTypeParam(reader: XMLStreamReader): TypeParameter =
      TypeParameter(key = reader.attribute("key") ?: "", value = reader.attribute("value") ?: "")

  /**
   * Parses a SUMO `.net.xml` file into a [RoadNetwork].
   *
   * Important: SUMO often lists `<edge>` elements before `<junction>` elements. Therefore edges are
   * parsed as [EdgeRaw] first and only resolved to [Edge] after all junctions are known.
   *
   * @param netFilePath Path to the `.net.xml` file.
   * @return Parsed [RoadNetwork].
   */
  fun loadRoadNetwork(netFilePath: Path): RoadNetwork {
    val reader = createXmlReader(netFilePath)

    var location: Location? = null

    val junctions = mutableListOf<Junction>()
    val junctionById = linkedMapOf<String, Junction>()

    val incomingLaneIdsByJunctionId = mutableMapOf<String, List<String>>()
    val internalLaneIdsByJunctionId = mutableMapOf<String, List<String>>()

    val edgeRaws = mutableListOf<EdgeRaw>()
    val connectionRaws = mutableListOf<ConnectionRaw>()

    while (reader.hasNext()) {
      val eventType = reader.next()
      if (eventType != XMLStreamConstants.START_ELEMENT) continue

      when (reader.localName) {
        "location" -> location = parseLocation(reader)

        "junction" -> {
          val raw = parseJunctionRaw(reader)
          junctions += raw.junction
          junctionById[raw.junction.junctionId] = raw.junction
          incomingLaneIdsByJunctionId[raw.junction.junctionId] = raw.incomingLaneIds
          internalLaneIdsByJunctionId[raw.junction.junctionId] = raw.internalLaneIds
        }

        "edge" -> edgeRaws += parseEdgeRaw(reader)

        "connection" -> connectionRaws += parseConnectionRaw(reader)
      }
    }

    reader.close()

    val edges: List<Edge> = resolveEdges(edgeRaws, junctionById)

    // Build lane lookup from resolved edges
    val laneById: Map<String, Lane> = buildMap {
      for (edge in edges) for (lane in edge.lanes) put(lane.laneId, lane)
    }

    // Fill junction incoming/internal lane pointers
    resolveJunctionLanePointers(
        junctions = junctions,
        laneById = laneById,
        incomingLaneIdsByJunctionId = incomingLaneIdsByJunctionId,
        internalLaneIdsByJunctionId = internalLaneIdsByJunctionId)

    val defaultLocation =
        Location(
            netOffset = Point(0.0f, 0.0f),
            convertedBoundary = BoundaryBox(0.0, 0.0, 0.0, 0.0),
            originalBoundary = BoundaryBox(0.0, 0.0, 0.0, 0.0),
            projection = Projection.None)

    val networkWithoutConnections =
        RoadNetwork(
            location = location ?: defaultLocation,
            junctions = junctions,
            edges = edges,
            connections = emptyList())

    // Resolve connections using lane ids AFTER all lanes exist
    val resolvedConnections: List<Connection> =
        connectionRaws.map { raw -> importConnection(raw, laneById) }

    return networkWithoutConnections.copy(connections = resolvedConnections)
  }

  /**
   * Parses an `<edge>...</edge>` element into an [EdgeRaw], including nested `<lane/>` children.
   *
   * @param reader XML stream reader positioned at `<edge>`.
   * @return Raw edge record.
   */
  private fun parseEdgeRaw(reader: XMLStreamReader): EdgeRaw {
    val edgeId = reader.attribute("id") ?: ""
    val fromId = reader.attribute("from") ?: ""
    val toId = reader.attribute("to") ?: ""
    val function = reader.attribute("function") ?: ""
    val priority = reader.attribute("priority")?.toIntOrNull() ?: 0

    val laneRaws = mutableListOf<LaneRaw>()

    while (reader.hasNext()) {
      val inner = reader.next()
      if (inner == XMLStreamConstants.START_ELEMENT && reader.localName == "lane") {
        laneRaws += parseLaneRaw(reader)
      } else if (inner == XMLStreamConstants.END_ELEMENT && reader.localName == "edge") {
        break
      }
    }

    return EdgeRaw(
        edgeId = edgeId,
        fromJunctionId = fromId,
        toJunctionId = toId,
        edgeFunction = function,
        edgePriority = priority,
        laneRaws = laneRaws)
  }

  /**
   * Parses a `<lane .../>` element into a [LaneRaw].
   *
   * @param reader XML stream reader positioned at `<lane>`.
   * @return Raw lane record.
   */
  private fun parseLaneRaw(reader: XMLStreamReader): LaneRaw =
      LaneRaw(
          laneId = reader.attribute("id") ?: "",
          laneIndex = reader.attribute("index")?.toIntOrNull() ?: 0,
          speedLimitMetersPerSecond = reader.attribute("speed")?.toFloatOrNull() ?: 0.0f,
          laneLengthMeters = reader.attribute("length")?.toFloatOrNull() ?: 0.0f,
          shapeRaw = reader.attribute("shape") ?: "")

  /**
   * Parses a `<junction .../>` element into a [JunctionRaw].
   *
   * The returned [Junction] is created immediately, but incoming/internal lane pointers are
   * resolved later when all lanes are known.
   *
   * @param reader XML stream reader positioned at `<junction>`.
   * @return Parsed [JunctionRaw].
   */
  private fun parseJunctionRaw(reader: XMLStreamReader): JunctionRaw {
    val junctionId = reader.attribute("id") ?: ""
    val junctionType = JunctionType.fromXml(reader.attribute("type") ?: "")
    val x = reader.attribute("x")?.toFloatOrNull() ?: 0.0f
    val y = reader.attribute("y")?.toFloatOrNull() ?: 0.0f
    val incLanesRaw = reader.attribute("incLanes") ?: ""
    val intLanesRaw = reader.attribute("intLanes") ?: ""
    val shapeRaw = reader.attribute("shape") ?: ""
    val shape = parseShape(shapeRaw)

    val junction =
        Junction(
            junctionId = junctionId,
            junctionType = junctionType,
            location = Point(x, y),
            shape = shape)

    return JunctionRaw(
        junction = junction,
        incomingLaneIds = splitSpaceList(incLanesRaw),
        internalLaneIds = splitSpaceList(intLanesRaw))
  }

  /**
   * Resolves raw edges into pointer-based [Edge] objects once junctions are known.
   *
   * @param edgeRaws Raw edges parsed from XML.
   * @param junctionById Junction lookup map.
   * @return Resolved edges.
   */
  private fun resolveEdges(
      edgeRaws: List<EdgeRaw>,
      junctionById: Map<String, Junction>
  ): List<Edge> {
    val edges = mutableListOf<Edge>()

    for (raw in edgeRaws) {
      val fromJunction =
          junctionById[raw.fromJunctionId]
              ?: run {
                // Internal edges often have empty from/to; that's fine.
                if (raw.fromJunctionId.isNotBlank()) {
                  warnings +=
                      "Unknown junction '${raw.fromJunctionId}' referenced by edge '${raw.edgeId}'."
                }
                Defaults.unknownJunction
              }

      val toJunction =
          junctionById[raw.toJunctionId]
              ?: run {
                if (raw.toJunctionId.isNotBlank()) {
                  warnings +=
                      "Unknown junction '${raw.toJunctionId}' referenced by edge '${raw.edgeId}'."
                }
                Defaults.unknownJunction
              }

      val edge =
          Edge(
              edgeId = raw.edgeId,
              fromJunction = fromJunction,
              toJunction = toJunction,
              edgeFunction = raw.edgeFunction,
              edgePriority = raw.edgePriority)

      // Create lanes with parentEdge pointer
      for (laneRaw in raw.laneRaws) {
        val lane =
            Lane(
                laneId = laneRaw.laneId,
                laneIndex = laneRaw.laneIndex,
                speedLimitMetersPerSecond = laneRaw.speedLimitMetersPerSecond,
                laneLengthMeters = laneRaw.laneLengthMeters,
                laneShape = parseShape(laneRaw.shapeRaw),
                parentEdge = edge)
        edge.lanes += lane
      }

      edges += edge
    }

    return edges
  }

  /**
   * Resolves and fills [Junction.incomingLanes] and [Junction.internalLanes] based on lane ids.
   *
   * @param junctions Junction objects to update.
   * @param laneById Lane lookup map.
   * @param incomingLaneIdsByJunctionId Incoming lane ids by junction id.
   * @param internalLaneIdsByJunctionId Internal lane ids by junction id.
   */
  private fun resolveJunctionLanePointers(
      junctions: List<Junction>,
      laneById: Map<String, Lane>,
      incomingLaneIdsByJunctionId: Map<String, List<String>>,
      internalLaneIdsByJunctionId: Map<String, List<String>>
  ) {
    for (junction in junctions) {
      junction.incomingLanes.clear()
      junction.internalLanes.clear()

      val incomingIds = incomingLaneIdsByJunctionId[junction.junctionId].orEmpty()
      val internalIds = internalLaneIdsByJunctionId[junction.junctionId].orEmpty()

      for (laneId in incomingIds) {
        val lane = laneById[laneId]
        if (lane != null) junction.incomingLanes += lane
        else
            warnings +=
                "Unresolved incoming laneId '$laneId' for junction '${junction.junctionId}'."
      }

      for (laneId in internalIds) {
        val lane = laneById[laneId]
        if (lane != null) junction.internalLanes += lane
        else
            warnings +=
                "Unresolved internal laneId '$laneId' for junction '${junction.junctionId}'."
      }
    }
  }

  /**
   * Parses a `<location .../>` element into a typed [Location].
   *
   * @param reader XML stream reader positioned at `<location>`.
   * @return Parsed [Location] (never null).
   */
  private fun parseLocation(reader: XMLStreamReader): Location {
    val netOffsetRaw = reader.attribute("netOffset") ?: "0.0,0.0"
    val convBoundaryRaw = reader.attribute("convBoundary") ?: "0.0,0.0,0.0,0.0"
    val origBoundaryRaw = reader.attribute("origBoundary") ?: "0.0,0.0,0.0,0.0"
    val projParameterRaw = reader.attribute("projParameter") ?: "!"

    return Location(
        netOffset = parsePoint(netOffsetRaw),
        convertedBoundary = parseBoundaryBox(convBoundaryRaw),
        originalBoundary = parseBoundaryBox(origBoundaryRaw),
        projection = parseProjection(projParameterRaw))
  }

  /**
   * Parses SUMO `projParameter`.
   *
   * @param raw Raw `projParameter` attribute.
   * @return Parsed [Projection].
   */
  private fun parseProjection(raw: String): Projection {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "!") return Projection.None

    // Typical format: "+proj=utm +zone=32 +datum=WGS84 +units=m +no_defs"
    val tokens =
        trimmed
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .mapNotNull { token ->
              val normalized = token.trim()
              if (!normalized.startsWith("+") || normalized.length == 1) return@mapNotNull null

              val withoutPlus = normalized.substring(1)
              val parts = withoutPlus.split("=", limit = 2)

              val key = parts[0].trim()
              if (key.isEmpty()) return@mapNotNull null

              val value =
                  if (parts.size == 1) {
                    ProjValue.Flag
                  } else {
                    val rawValue = parts[1].trim()
                    rawValue.toDoubleOrNull()?.let { ProjValue.Number(it) }
                        ?: ProjValue.Text(rawValue)
                  }

              ProjToken(key = key, value = value)
            }

    return Projection.Proj4(tokens)
  }

  /**
   * Parses a SUMO point attribute formatted as `"x,y"`.
   *
   * @param raw Raw attribute value.
   * @return Parsed [Point].
   */
  private fun parsePoint(raw: String): Point {
    val values = raw.split(",").mapNotNull { it.trim().toFloatOrNull() }
    if (values.size != 2) {
      warnings += "Invalid netOffset '$raw' in <location>; using (0,0)."
      return Point(0.0f, 0.0f)
    }
    return Point(values[0], values[1])
  }

  /**
   * Parses a SUMO boundary attribute formatted as `"minX,minY,maxX,maxY"`.
   *
   * @param raw Raw attribute value.
   * @return Parsed [BoundaryBox].
   */
  private fun parseBoundaryBox(raw: String): BoundaryBox {
    val values = raw.split(",").mapNotNull { it.trim().toDoubleOrNull() }
    if (values.size != 4) {
      warnings += "Invalid boundary '$raw' in <location>; using zeros."
      return BoundaryBox(0.0, 0.0, 0.0, 0.0)
    }
    return BoundaryBox(values[0], values[1], values[2], values[3])
  }

  /**
   * Parses a `<connection .../>` element into a raw record.
   *
   * The returned [ConnectionRaw] is resolved into an actual [Connection] object later via
   * [importConnection] once all lanes are known.
   *
   * @param reader XML stream reader positioned at `<connection>`.
   * @return Raw connection record.
   */
  private fun parseConnectionRaw(reader: XMLStreamReader): ConnectionRaw =
      ConnectionRaw(
          fromEdgeId = reader.attribute("from") ?: "",
          toEdgeId = reader.attribute("to") ?: "",
          fromLaneIndex = reader.attribute("fromLane")?.toIntOrNull() ?: 0,
          toLaneIndex = reader.attribute("toLane")?.toIntOrNull() ?: 0,
          viaLaneId = reader.attribute("via") ?: "",
          directionRaw = reader.attribute("dir") ?: "",
          signalStateRaw = reader.attribute("state") ?: "")

  /**
   * Resolves a [ConnectionRaw] into a [Connection] by mapping ids to actual [Lane] pointers.
   *
   * SUMO encodes the participating lanes by edge id + lane index:
   * - incoming lane id: `"<fromEdgeId>_<fromLaneIndex>"`
   * - outgoing lane id: `"<toEdgeId>_<toLaneIndex>"`
   *
   * @param raw Raw connection record.
   * @param laneById Lane lookup map.
   * @return Resolved [Connection].
   */
  private fun importConnection(raw: ConnectionRaw, laneById: Map<String, Lane>): Connection {
    val incomingLaneId = "${raw.fromEdgeId}_${raw.fromLaneIndex}"
    val outgoingLaneId = "${raw.toEdgeId}_${raw.toLaneIndex}"

    val incomingLane =
        laneById[incomingLaneId]
            ?: error("Unknown incoming lane id '$incomingLaneId' referenced by <connection>.")
    val outgoingLane =
        laneById[outgoingLaneId]
            ?: error("Unknown outgoing lane id '$outgoingLaneId' referenced by <connection>.")

    val viaLane =
        raw.viaLaneId
            .takeIf { it.isNotBlank() }
            ?.let { id ->
              laneById[id] ?: error("Unknown via lane id '$id' referenced by <connection>.")
            }

    return Connection(
        incomingLane = incomingLane,
        outgoingLane = outgoingLane,
        viaLane = viaLane,
        direction = ConnectionDirection.fromXml(raw.directionRaw),
        signalState = ConnectionSignalState.fromXml(raw.signalStateRaw))
  }

  /**
   * Splits a SUMO space-separated list attribute into a list.
   *
   * @param value Raw attribute value.
   * @return Parsed list (empty if blank).
   */
  private fun splitSpaceList(value: String): List<String> =
      value.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+")) ?: emptyList()
}
