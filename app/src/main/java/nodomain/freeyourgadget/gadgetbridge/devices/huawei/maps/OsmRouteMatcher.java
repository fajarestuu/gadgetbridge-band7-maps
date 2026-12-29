/*  Copyright (C) 2024-2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec;

/**
 * Pure local OpenStreetMap road-snapping and strict next-turn matcher.
 * <p>
 * Keeps the green route line locked onto real OSM road geometry up to the upcoming junction and
 * only bends onto a side branch when distance, turn angle, and/or street name pass a high-confidence gate.
 */
public final class OsmRouteMatcher {
    private static final double METERS_PER_DEG_LAT = 111_320.0;
    private static final double MAX_SNAP_METERS = 30.0;
    private static final double MAX_JUNCTION_SPLIT_METERS = 4.5;
    private static final double NODE_MERGE_METERS = 2.5;
    private static final double MAX_TRUNK_TURN_DEG = 65.0;
    private static final double BRANCH_TRACE_METERS = 130.0;
    private static final double MIN_REAL_BRANCH_METERS = 25.0;

    private OsmRouteMatcher() {}

    public static final class LatLonPoint {
        public final double lat;
        public final double lon;

        public LatLonPoint(double lat, double lon) {
            this.lat = lat;
            this.lon = lon;
        }
    }

    public static final class MatchedRoute {
        public final boolean snappedToRoad;
        public final boolean turnMatched;
        public final boolean reachedDestination;
        public final double snappedStartLat;
        public final double snappedStartLon;
        public final double effectiveBearingDeg;
        public final List<LatLonPoint> pathPoints;

        public MatchedRoute(boolean snappedToRoad,
                            boolean turnMatched,
                            boolean reachedDestination,
                            double snappedStartLat,
                            double snappedStartLon,
                            double effectiveBearingDeg,
                            List<LatLonPoint> pathPoints) {
            this.snappedToRoad = snappedToRoad;
            this.turnMatched = turnMatched;
            this.reachedDestination = reachedDestination;
            this.snappedStartLat = snappedStartLat;
            this.snappedStartLon = snappedStartLon;
            this.effectiveBearingDeg = effectiveBearingDeg;
            this.pathPoints = pathPoints != null ? pathPoints : Collections.emptyList();
        }

        public static MatchedRoute unmatched(double bearingDeg) {
            return new MatchedRoute(false, false, false, 0.0, 0.0, bearingDeg, Collections.emptyList());
        }
    }

    private static final class Pt2 {
        final double x; // East meters
        final double y; // North meters

        Pt2(double x, double y) {
            this.x = x;
            this.y = y;
        }
    }

    private static final class NormalizedWay {
        final int wayId;
        final OsmOverpassClient.RoadClass roadClass;
        final String normalizedName;
        final List<Pt2> pts;

        NormalizedWay(int wayId, OsmOverpassClient.RoadClass roadClass, String normalizedName, List<Pt2> pts) {
            this.wayId = wayId;
            this.roadClass = roadClass;
            this.normalizedName = normalizedName;
            this.pts = pts;
        }
    }

    private static final class GraphNode {
        final int id;
        double x;
        double y;
        int mergeCount = 1;
        final List<GraphEdge> edges = new ArrayList<>();

        GraphNode(int id, double x, double y) {
            this.id = id;
            this.x = x;
            this.y = y;
        }
    }

    private static final class GraphEdge {
        final int from;
        final int to;
        final int wayId;
        final OsmOverpassClient.RoadClass roadClass;
        final String normalizedName;
        final double length;
        final double azimuthDeg;

        GraphEdge(int from,
                  int to,
                  int wayId,
                  OsmOverpassClient.RoadClass roadClass,
                  String normalizedName,
                  double length,
                  double azimuthDeg) {
            this.from = from;
            this.to = to;
            this.wayId = wayId;
            this.roadClass = roadClass;
            this.normalizedName = normalizedName;
            this.length = length;
            this.azimuthDeg = azimuthDeg;
        }
    }

    private static final class LocalGraph {
        final double centerLat;
        final double centerLon;
        final double metersPerDegLon;
        final List<GraphNode> nodes;
        final List<GraphEdge> edges;

        LocalGraph(double centerLat,
                   double centerLon,
                   double metersPerDegLon,
                   List<GraphNode> nodes,
                   List<GraphEdge> edges) {
            this.centerLat = centerLat;
            this.centerLon = centerLon;
            this.metersPerDegLon = metersPerDegLon;
            this.nodes = nodes;
            this.edges = edges;
        }

        LatLonPoint toLatLon(double x, double y) {
            return new LatLonPoint(centerLat + (y / METERS_PER_DEG_LAT), centerLon + (x / metersPerDegLon));
        }
    }

    private static final class SnapCandidate {
        final GraphEdge edge;
        final double t;
        final double snapX;
        final double snapY;
        final double distMeters;
        final double angleErrDeg;
        final double score;

        SnapCandidate(GraphEdge edge,
                      double t,
                      double snapX,
                      double snapY,
                      double distMeters,
                      double angleErrDeg,
                      double score) {
            this.edge = edge;
            this.t = t;
            this.snapX = snapX;
            this.snapY = snapY;
            this.distMeters = distMeters;
            this.angleErrDeg = angleErrDeg;
            this.score = score;
        }
    }

    private static final class TrunkStep {
        final int nodeId;
        final double cumDist;
        final double inAzimuthDeg;
        final GraphEdge arrivedEdge;
        @Nullable
        final GraphEdge continuedEdge;

        TrunkStep(int nodeId,
                  double cumDist,
                  double inAzimuthDeg,
                  GraphEdge arrivedEdge,
                  @Nullable GraphEdge continuedEdge) {
            this.nodeId = nodeId;
            this.cumDist = cumDist;
            this.inAzimuthDeg = inAzimuthDeg;
            this.arrivedEdge = arrivedEdge;
            this.continuedEdge = continuedEdge;
        }
    }

    private static final class TurnBranchCandidate {
        final int trunkIndex;
        final double junctionCumDist;
        final double score;
        final boolean nameMatched;
        final boolean nameConflicted;
        final double branchLengthMeters;
        final List<Pt2> branchPts;

        TurnBranchCandidate(int trunkIndex,
                            double junctionCumDist,
                            double score,
                            boolean nameMatched,
                            boolean nameConflicted,
                            double branchLengthMeters,
                            List<Pt2> branchPts) {
            this.trunkIndex = trunkIndex;
            this.junctionCumDist = junctionCumDist;
            this.score = score;
            this.nameMatched = nameMatched;
            this.nameConflicted = nameConflicted;
            this.branchLengthMeters = branchLengthMeters;
            this.branchPts = branchPts;
        }
    }

    private static final class SplitInsert {
        final double t;
        final double x;
        final double y;

        SplitInsert(double t, double x, double y) {
            this.t = t;
            this.x = x;
            this.y = y;
        }
    }

    /**
     * When GPS has no moving bearing yet but Google Maps states an initial compass azimuth (e.g. 270 deg West),
     * aligns it to the nearest OSM road segment within maxAngleDeltaDeg to stabilize heading-up rendering.
     */
    public static double refineBearingWithNearestRoad(double centerLat,
                                                      double centerLon,
                                                      @Nullable List<OsmOverpassClient.OsmPolyline> roads,
                                                      double compassBearingDeg,
                                                      double maxAngleDeltaDeg) {
        if (roads == null || roads.isEmpty() || Double.isNaN(compassBearingDeg)) {
            return compassBearingDeg;
        }
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(centerLat)));
        double metersPerDegLon = METERS_PER_DEG_LAT * cosLat;
        double bestScore = Double.MAX_VALUE;
        double bestAzimuth = compassBearingDeg;

        for (OsmOverpassClient.OsmPolyline road : roads) {
            if (road == null || road.lats == null || road.lons == null || road.lats.length < 2) continue;
            for (int i = 0; i < road.lats.length - 1; i++) {
                double x1 = (road.lons[i] - centerLon) * metersPerDegLon;
                double y1 = (road.lats[i] - centerLat) * METERS_PER_DEG_LAT;
                double x2 = (road.lons[i + 1] - centerLon) * metersPerDegLon;
                double y2 = (road.lats[i + 1] - centerLat) * METERS_PER_DEG_LAT;

                double segLen = Math.hypot(x2 - x1, y2 - y1);
                if (segLen < 1.0) continue;
                double[] proj = closestPointOnSegment(0.0, 0.0, x1, y1, x2, y2);
                double perpDist = proj[2];
                if (perpDist > MAX_SNAP_METERS) continue;

                double fwdAz = vectorAzimuthDeg(x2 - x1, y2 - y1);
                double revAz = (fwdAz + 180.0) % 360.0;
                for (double candAz : new double[]{fwdAz, revAz}) {
                    double delta = absAngleDeltaDeg(compassBearingDeg, candAz);
                    if (delta <= maxAngleDeltaDeg) {
                        double sc = perpDist + delta * 0.4;
                        if (sc < bestScore) {
                            bestScore = sc;
                            bestAzimuth = candAz;
                        }
                    }
                }
            }
        }
        return bestAzimuth;
    }

    public static MatchedRoute matchNextManeuver(double centerLat,
                                                 double centerLon,
                                                 double bearingDeg,
                                                 boolean bearingReliable,
                                                 double radiusMeters,
                                                 @Nullable List<OsmOverpassClient.OsmPolyline> roads,
                                                 @Nullable GoogleMapsNavigationParser.NavState navState) {
        if (roads == null || roads.isEmpty() || navState == null || !navState.active) {
            return MatchedRoute.unmatched(bearingDeg);
        }

        LocalGraph graph = buildLocalGraph(centerLat, centerLon, Math.max(500.0, radiusMeters + 250.0), roads);
        if (graph.edges.isEmpty()) {
            return MatchedRoute.unmatched(bearingDeg);
        }

        if (bearingReliable) {
            List<SnapCandidate> snaps = findSnapCandidates(graph, bearingDeg, 75.0);
            if (snaps.isEmpty()) {
                return MatchedRoute.unmatched(bearingDeg);
            }
            SnapCandidate bestSnap = snaps.get(0);
            return buildRouteFromSnap(graph, bestSnap, bestSnap.edge.azimuthDeg, radiusMeters, navState);
        }

        // Stationary without movement or compass text: only snap if exactly one direction yields a confident turn.
        List<SnapCandidate> undirected = findSnapCandidates(graph, 0.0, 180.0);
        if (undirected.isEmpty()) {
            return MatchedRoute.unmatched(bearingDeg);
        }

        SnapCandidate firstDir = undirected.get(0);
        SnapCandidate oppDir = findReverseEdgeCandidate(undirected, firstDir);

        MatchedRoute r1 = buildRouteFromSnap(graph, firstDir, firstDir.edge.azimuthDeg, radiusMeters, navState);
        MatchedRoute r2 = oppDir != null
                ? buildRouteFromSnap(graph, oppDir, oppDir.edge.azimuthDeg, radiusMeters, navState)
                : MatchedRoute.unmatched(bearingDeg);

        if (r1.turnMatched && !r2.turnMatched) {
            return r1;
        }
        if (r2.turnMatched && !r1.turnMatched) {
            return r2;
        }
        return MatchedRoute.unmatched(bearingDeg);
    }

    @Nullable
    private static SnapCandidate findReverseEdgeCandidate(List<SnapCandidate> cands, SnapCandidate ref) {
        for (SnapCandidate c : cands) {
            if (c.edge.from == ref.edge.to && c.edge.to == ref.edge.from) {
                return c;
            }
        }
        return null;
    }

    private static MatchedRoute buildRouteFromSnap(LocalGraph graph,
                                                   SnapCandidate snap,
                                                   double chosenBearingDeg,
                                                   double radiusMeters,
                                                   GoogleMapsNavigationParser.NavState navState) {
        double maxWalkMeters = Math.max(radiusMeters * 1.65, 480.0);
        List<Pt2> trunkPts = new ArrayList<>();
        List<TrunkStep> trunkSteps = new ArrayList<>();
        String targetRoadNorm = GoogleMapsNavigationParser.normalizeRoadName(navState.roadName);

        walkForwardTrunk(graph, snap, maxWalkMeters, navState.action, targetRoadNorm, trunkPts, trunkSteps);
        if (trunkPts.size() < 2) {
            return MatchedRoute.unmatched(chosenBearingDeg);
        }

        LatLonPoint startLl = graph.toLatLon(snap.snapX, snap.snapY);

        if (navState.action == NavigationInfoSpec.ACTION_FINISH
                && !Double.isNaN(navState.distanceMeters)
                && navState.distanceMeters <= radiusMeters + 40.0) {
            List<Pt2> truncated = truncatePolylineAtDistance(trunkPts, Math.max(8.0, navState.distanceMeters));
            return new MatchedRoute(
                    true,
                    false,
                    true,
                    startLl.lat,
                    startLl.lon,
                    chosenBearingDeg,
                    toLatLonList(graph, truncated)
            );
        }

        TurnCategory turnCat = classifyTurnCategory(navState.action);
        if (turnCat != TurnCategory.NONE
                && !Double.isNaN(navState.distanceMeters)
                && navState.distanceMeters <= radiusMeters + 60.0) {
            TurnBranchCandidate confirmed = findConfirmedTurnBranch(
                    graph, trunkSteps, trunkPts, turnCat, navState.distanceMeters, targetRoadNorm);
            if (confirmed != null && confirmed.branchPts.size() >= 2) {
                List<Pt2> combined = new ArrayList<>(confirmed.trunkIndex + 1 + confirmed.branchPts.size());
                for (int i = 0; i <= confirmed.trunkIndex; i++) {
                    combined.add(trunkPts.get(i));
                }
                for (int i = 1; i < confirmed.branchPts.size(); i++) {
                    combined.add(confirmed.branchPts.get(i));
                }
                return new MatchedRoute(
                        true,
                        true,
                        false,
                        startLl.lat,
                        startLl.lon,
                        chosenBearingDeg,
                        toLatLonList(graph, combined)
                );
            }
        }

        // Strict fallback: keep green line strictly along the current OSM road ahead.
        List<Pt2> trunkOutput = trunkPts;
        if (turnCat != TurnCategory.NONE
                && !Double.isNaN(navState.distanceMeters)
                && navState.distanceMeters <= radiusMeters + 40.0) {
            double clampDist = Math.max(15.0, Math.min(navState.distanceMeters, totalPolylineLength(trunkPts)));
            trunkOutput = truncatePolylineAtDistance(trunkPts, clampDist);
        }
        return new MatchedRoute(
                true,
                false,
                false,
                startLl.lat,
                startLl.lon,
                chosenBearingDeg,
                toLatLonList(graph, trunkOutput)
        );
    }

    private enum TurnCategory {
        NONE,
        LEFT,
        LEFT_SLIGHT,
        RIGHT,
        RIGHT_SLIGHT
    }

    private static TurnCategory classifyTurnCategory(int action) {
        switch (action) {
            case NavigationInfoSpec.ACTION_TURN_LEFT:
            case NavigationInfoSpec.ACTION_TURN_LEFT_SHARPLY:
            case NavigationInfoSpec.ACTION_ROUNDABOUT_LEFT:
                return TurnCategory.LEFT;
            case NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_LEFT:
                return TurnCategory.LEFT_SLIGHT;
            case NavigationInfoSpec.ACTION_TURN_RIGHT:
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SHARPLY:
            case NavigationInfoSpec.ACTION_ROUNDABOUT_RIGHT:
                return TurnCategory.RIGHT;
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_RIGHT:
                return TurnCategory.RIGHT_SLIGHT;
            default:
                return TurnCategory.NONE;
        }
    }

    @Nullable
    private static TurnBranchCandidate findConfirmedTurnBranch(LocalGraph graph,
                                                                List<TrunkStep> trunkSteps,
                                                                List<Pt2> trunkPts,
                                                                TurnCategory turnCat,
                                                                double targetDistanceMeters,
                                                                String targetRoadNorm) {
        double distTol = Math.max(40.0, targetDistanceMeters * 0.40);
        double minDist = Math.max(0.0, targetDistanceMeters - distTol);
        double maxDist = targetDistanceMeters + distTol;
        boolean targetNameExplicit = targetRoadNorm.length() >= 4
                && !"kiri".equals(targetRoadNorm)
                && !"kanan".equals(targetRoadNorm)
                && !"tujuan".equals(targetRoadNorm);

        List<TurnBranchCandidate> valid = new ArrayList<>();

        for (int idx = 0; idx < trunkSteps.size(); idx++) {
            TrunkStep step = trunkSteps.get(idx);
            if (step.cumDist < minDist || step.cumDist > maxDist) {
                continue;
            }
            GraphNode node = graph.nodes.get(step.nodeId);
            // trunkPts index corresponding to step.nodeId:
            // trunkPts[0] is snap point, trunkPts[idx + 1] is step.nodeId
            int trunkPtIdx = idx + 1;
            if (trunkPtIdx >= trunkPts.size()) continue;

            for (GraphEdge candEdge : node.edges) {
                if (candEdge.to == step.arrivedEdge.from) continue; // no U-turn back
                if (step.continuedEdge != null && candEdge == step.continuedEdge) continue;

                List<Pt2> branchPts = traceBranch(graph, node.id, candEdge, BRANCH_TRACE_METERS);
                if (branchPts.size() < 2) continue;

                double branchLen = totalPolylineLength(branchPts);
                if (branchLen < 8.0) continue;

                double branchExitAz = computeExitAzimuthDeg(branchPts, 25.0);
                double signedTurnDeg = signedAngleDeltaDeg(step.inAzimuthDeg, branchExitAz);

                double idealTurnDeg;
                if (!matchesTurnCategory(turnCat, signedTurnDeg)) {
                    continue;
                }
                switch (turnCat) {
                    case LEFT:
                        idealTurnDeg = -90.0;
                        break;
                    case LEFT_SLIGHT:
                        idealTurnDeg = -35.0;
                        break;
                    case RIGHT:
                        idealTurnDeg = 90.0;
                        break;
                    case RIGHT_SLIGHT:
                        idealTurnDeg = 35.0;
                        break;
                    default:
                        continue;
                }

                double distScore = 40.0 * (1.0 - Math.min(1.0, Math.abs(step.cumDist - targetDistanceMeters) / distTol));
                double angleErr = Math.abs(signedTurnDeg - idealTurnDeg);
                double angleScore = 25.0 * Math.max(0.0, 1.0 - (angleErr / 65.0));

                boolean nameMatched = targetNameExplicit
                        && !candEdge.normalizedName.isEmpty()
                        && GoogleMapsNavigationParser.roadNamesMatch(targetRoadNorm, candEdge.normalizedName);
                boolean nameConflicted = targetNameExplicit
                        && !candEdge.normalizedName.isEmpty()
                        && !nameMatched;

                double nameScore = 0.0;
                if (nameMatched) nameScore = 100.0;
                else if (nameConflicted) nameScore = -60.0;

                double classScore = 0.0;
                if (candEdge.roadClass != OsmOverpassClient.RoadClass.LOCAL) classScore += 6.0;
                if (branchLen < MIN_REAL_BRANCH_METERS) classScore -= 18.0;

                double totalScore = distScore + angleScore + nameScore + classScore;
                valid.add(new TurnBranchCandidate(
                        trunkPtIdx, step.cumDist, totalScore, nameMatched, nameConflicted, branchLen, branchPts));
            }
        }

        if (valid.isEmpty()) {
            return null;
        }
        Collections.sort(valid, (a, b) -> Double.compare(b.score, a.score));

        TurnBranchCandidate best = valid.get(0);
        TurnBranchCandidate second = valid.size() > 1 ? valid.get(1) : null;

        // Strict Confidence Gate A: street name matches unambiguously
        if (best.nameMatched) {
            if (second == null || !second.nameMatched
                    || (best.score - second.score) >= 12.0
                    || Math.abs(best.junctionCumDist - second.junctionCumDist) < 15.0) {
                return best;
            }
        }

        // Strict Confidence Gate B: geometry & distance clear without competing close candidate
        if (!best.nameConflicted
                && best.branchLengthMeters >= MIN_REAL_BRANCH_METERS
                && best.score >= 38.0) {
            if (second == null) {
                return best;
            }
            boolean clearGap = (best.score - second.score) >= 18.0;
            boolean wellSeparated = Math.abs(best.junctionCumDist - second.junctionCumDist) >= 45.0;
            if (clearGap && (wellSeparated || second.score < 25.0)) {
                return best;
            }
        }

        return null;
    }

    private static boolean matchesTurnCategory(TurnCategory cat, double signedDeg) {
        switch (cat) {
            case LEFT:
                return signedDeg <= -35.0 && signedDeg >= -155.0;
            case LEFT_SLIGHT:
                return signedDeg <= -12.0 && signedDeg >= -85.0;
            case RIGHT:
                return signedDeg >= 35.0 && signedDeg <= 155.0;
            case RIGHT_SLIGHT:
                return signedDeg >= 12.0 && signedDeg <= 85.0;
            default:
                return false;
        }
    }

    private static void walkForwardTrunk(LocalGraph graph,
                                         SnapCandidate snap,
                                         double maxWalkMeters,
                                         int action,
                                         String targetRoadNorm,
                                         List<Pt2> outPts,
                                         List<TrunkStep> outSteps) {
        GraphNode targetNode = graph.nodes.get(snap.edge.to);
        outPts.add(new Pt2(snap.snapX, snap.snapY));

        double firstSegLen = Math.hypot(targetNode.x - snap.snapX, targetNode.y - snap.snapY);
        if (firstSegLen < 0.5) {
            // Almost exactly at targetNode; jump directly there
            targetNode = graph.nodes.get(snap.edge.to);
        }
        outPts.add(new Pt2(targetNode.x, targetNode.y));

        double cumDist = firstSegLen;
        GraphEdge prevEdge = snap.edge;
        int currNodeId = snap.edge.to;
        Set<Integer> visited = new HashSet<>();
        visited.add(snap.edge.from);
        visited.add(currNodeId);

        boolean preferNameOnFork = action == NavigationInfoSpec.ACTION_KEEP_LEFT
                || action == NavigationInfoSpec.ACTION_KEEP_RIGHT
                || action == NavigationInfoSpec.ACTION_MERGE;

        while (true) {
            GraphNode curr = graph.nodes.get(currNodeId);
            double inAz = computeEntryAzimuthDeg(outPts, 18.0);
            GraphEdge nextCont = selectTrunkContinuation(
                    curr, prevEdge, inAz, preferNameOnFork ? targetRoadNorm : "");

            outSteps.add(new TrunkStep(currNodeId, cumDist, inAz, prevEdge, nextCont));

            if (nextCont == null || cumDist >= maxWalkMeters || visited.contains(nextCont.to)) {
                break;
            }

            GraphNode nextNode = graph.nodes.get(nextCont.to);
            double segLen = Math.hypot(nextNode.x - curr.x, nextNode.y - curr.y);
            if (cumDist + segLen > maxWalkMeters) {
                double rem = maxWalkMeters - cumDist;
                if (rem > 1.0 && segLen > 0.1) {
                    double frac = rem / segLen;
                    outPts.add(new Pt2(
                            curr.x + (nextNode.x - curr.x) * frac,
                            curr.y + (nextNode.y - curr.y) * frac
                    ));
                }
                break;
            }

            outPts.add(new Pt2(nextNode.x, nextNode.y));
            cumDist += segLen;
            visited.add(nextNode.id);
            prevEdge = nextCont;
            currNodeId = nextCont.to;
        }
    }

    @Nullable
    private static GraphEdge selectTrunkContinuation(GraphNode curr,
                                                     GraphEdge prevEdge,
                                                     double inAz,
                                                     String preferredForkName) {
        GraphEdge best = null;
        double bestPenalty = Double.MAX_VALUE;
        for (GraphEdge e : curr.edges) {
            if (e.to == prevEdge.from) continue;
            double angDelta = absAngleDeltaDeg(inAz, e.azimuthDeg);
            if (angDelta > MAX_TRUNK_TURN_DEG) continue;

            double pen = angDelta;
            if (e.wayId == prevEdge.wayId) pen -= 35.0;
            if (!prevEdge.normalizedName.isEmpty() && prevEdge.normalizedName.equals(e.normalizedName)) pen -= 25.0;
            if (e.roadClass == prevEdge.roadClass) pen -= 5.0;
            if (!preferredForkName.isEmpty() && !e.normalizedName.isEmpty()
                    && GoogleMapsNavigationParser.roadNamesMatch(preferredForkName, e.normalizedName)) {
                pen -= 50.0;
            }

            if (pen < bestPenalty) {
                bestPenalty = pen;
                best = e;
            }
        }
        return best;
    }

    private static List<Pt2> traceBranch(LocalGraph graph,
                                         int junctionNodeId,
                                         GraphEdge firstEdge,
                                         double maxLenMeters) {
        List<Pt2> pts = new ArrayList<>();
        GraphNode start = graph.nodes.get(junctionNodeId);
        GraphNode next = graph.nodes.get(firstEdge.to);
        pts.add(new Pt2(start.x, start.y));
        pts.add(new Pt2(next.x, next.y));

        double len = Math.hypot(next.x - start.x, next.y - start.y);
        if (len >= maxLenMeters) {
            return truncatePolylineAtDistance(pts, maxLenMeters);
        }

        GraphEdge prev = firstEdge;
        int currId = firstEdge.to;
        Set<Integer> visited = new HashSet<>();
        visited.add(junctionNodeId);
        visited.add(currId);

        while (len < maxLenMeters) {
            GraphNode curr = graph.nodes.get(currId);
            double inAz = computeEntryAzimuthDeg(pts, 18.0);
            GraphEdge cont = null;
            double bestPen = Double.MAX_VALUE;
            for (GraphEdge e : curr.edges) {
                if (e.to == prev.from) continue;
                double delta = absAngleDeltaDeg(inAz, e.azimuthDeg);
                if (delta > 55.0) continue;
                double pen = delta;
                if (e.wayId == prev.wayId) pen -= 35.0;
                if (!prev.normalizedName.isEmpty() && prev.normalizedName.equals(e.normalizedName)) pen -= 20.0;
                if (pen < bestPen) {
                    bestPen = pen;
                    cont = e;
                }
            }
            if (cont == null || visited.contains(cont.to)) break;

            GraphNode nNode = graph.nodes.get(cont.to);
            double segLen = Math.hypot(nNode.x - curr.x, nNode.y - curr.y);
            if (len + segLen > maxLenMeters) {
                double frac = (maxLenMeters - len) / Math.max(0.1, segLen);
                pts.add(new Pt2(
                        curr.x + (nNode.x - curr.x) * frac,
                        curr.y + (nNode.y - curr.y) * frac
                ));
                break;
            }
            pts.add(new Pt2(nNode.x, nNode.y));
            len += segLen;
            visited.add(nNode.id);
            prev = cont;
            currId = cont.to;
        }
        return pts;
    }

    private static List<SnapCandidate> findSnapCandidates(LocalGraph graph,
                                                        double bearingDeg,
                                                        double maxAngleDeg) {
        List<SnapCandidate> list = new ArrayList<>();
        for (GraphEdge edge : graph.edges) {
            double angErr = absAngleDeltaDeg(bearingDeg, edge.azimuthDeg);
            if (angErr > maxAngleDeg) continue;

            GraphNode u = graph.nodes.get(edge.from);
            GraphNode v = graph.nodes.get(edge.to);
            double[] proj = closestPointOnSegment(0.0, 0.0, u.x, u.y, v.x, v.y);
            if (proj[2] > MAX_SNAP_METERS) continue;

            double score = proj[2] + angErr * 0.35;
            list.add(new SnapCandidate(edge, proj[3], proj[0], proj[1], proj[2], angErr, score));
        }
        Collections.sort(list, (a, b) -> Double.compare(a.score, b.score));
        return list;
    }

    private static LocalGraph buildLocalGraph(double centerLat,
                                              double centerLon,
                                              double maxExtentMeters,
                                              List<OsmOverpassClient.OsmPolyline> roads) {
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(centerLat)));
        double metersPerDegLon = METERS_PER_DEG_LAT * cosLat;

        List<NormalizedWay> ways = new ArrayList<>();
        for (int i = 0; i < roads.size(); i++) {
            OsmOverpassClient.OsmPolyline road = roads.get(i);
            if (road == null || road.lats == null || road.lons == null || road.lats.length < 2) continue;

            List<Pt2> pts = new ArrayList<>(road.lats.length);
            boolean anyInBounds = false;
            for (int j = 0; j < road.lats.length; j++) {
                double x = (road.lons[j] - centerLon) * metersPerDegLon;
                double y = (road.lats[j] - centerLat) * METERS_PER_DEG_LAT;
                if (Math.hypot(x, y) <= maxExtentMeters) {
                    anyInBounds = true;
                }
                if (pts.isEmpty() || Math.hypot(x - pts.get(pts.size() - 1).x, y - pts.get(pts.size() - 1).y) >= 0.5) {
                    pts.add(new Pt2(x, y));
                }
            }
            if (!anyInBounds || pts.size() < 2) continue;

            ways.add(new NormalizedWay(
                    i,
                    road.roadClass,
                    GoogleMapsNavigationParser.normalizeRoadName(road.name),
                    pts
            ));
        }

        // Snap near-junction endpoints (<= MAX_JUNCTION_SPLIT_METERS) onto other ways & split interior segments
        Map<Long, List<SplitInsert>> pendingSplits = new HashMap<>();
        List<int[]> snappedWayIdxAndEpIdx = new ArrayList<>();
        List<Pt2> snappedEpTargets = new ArrayList<>();

        for (int a = 0; a < ways.size(); a++) {
            NormalizedWay wayA = ways.get(a);
            int[] epIndices = {0, wayA.pts.size() - 1};

            for (int epIdx : epIndices) {
                Pt2 ep = wayA.pts.get(epIdx);
                double bestD = MAX_JUNCTION_SPLIT_METERS;
                int bestB = -1;
                int bestS = -1;
                double bestT = 0.0;
                double bestX = ep.x;
                double bestY = ep.y;

                for (int b = 0; b < ways.size(); b++) {
                    if (a == b) continue;
                    NormalizedWay wayB = ways.get(b);
                    for (int s = 0; s < wayB.pts.size() - 1; s++) {
                        Pt2 p1 = wayB.pts.get(s);
                        Pt2 p2 = wayB.pts.get(s + 1);
                        double[] proj = closestPointOnSegment(ep.x, ep.y, p1.x, p1.y, p2.x, p2.y);
                        if (proj[2] <= bestD) {
                            bestD = proj[2];
                            bestB = b;
                            bestS = s;
                            bestT = proj[3];
                            bestX = proj[0];
                            bestY = proj[1];
                        }
                    }
                }

                if (bestB >= 0) {
                    NormalizedWay targetWay = ways.get(bestB);
                    Pt2 p1 = targetWay.pts.get(bestS);
                    Pt2 p2 = targetWay.pts.get(bestS + 1);
                    double d1 = Math.hypot(bestX - p1.x, bestY - p1.y);
                    double d2 = Math.hypot(bestX - p2.x, bestY - p2.y);
                    if (d1 <= 1.5) {
                        if (Math.hypot(ep.x - p1.x, ep.y - p1.y) > 0.1) {
                            snappedWayIdxAndEpIdx.add(new int[]{a, epIdx});
                            snappedEpTargets.add(new Pt2(p1.x, p1.y));
                        }
                    } else if (d2 <= 1.5) {
                        if (Math.hypot(ep.x - p2.x, ep.y - p2.y) > 0.1) {
                            snappedWayIdxAndEpIdx.add(new int[]{a, epIdx});
                            snappedEpTargets.add(new Pt2(p2.x, p2.y));
                        }
                    } else {
                        if (bestD > 0.1) {
                            snappedWayIdxAndEpIdx.add(new int[]{a, epIdx});
                            snappedEpTargets.add(new Pt2(bestX, bestY));
                        }
                        long segKey = (((long) bestB) << 32) | (bestS & 0xFFFFFFFFL);
                        pendingSplits.computeIfAbsent(segKey, k -> new ArrayList<>())
                                .add(new SplitInsert(bestT, bestX, bestY));
                    }
                }
            }
        }

        for (int k = 0; k < snappedWayIdxAndEpIdx.size(); k++) {
            int[] pair = snappedWayIdxAndEpIdx.get(k);
            ways.get(pair[0]).pts.set(pair[1], snappedEpTargets.get(k));
        }

        if (!pendingSplits.isEmpty()) {
            for (int b = 0; b < ways.size(); b++) {
                NormalizedWay w = ways.get(b);
                List<Pt2> expanded = new ArrayList<>(w.pts.size() + 2);
                for (int s = 0; s < w.pts.size() - 1; s++) {
                    expanded.add(w.pts.get(s));
                    long segKey = (((long) b) << 32) | (s & 0xFFFFFFFFL);
                    List<SplitInsert> splits = pendingSplits.get(segKey);
                    if (splits != null) {
                        Collections.sort(splits, (u, v) -> Double.compare(u.t, v.t));
                        for (SplitInsert ins : splits) {
                            Pt2 prev = expanded.get(expanded.size() - 1);
                            if (Math.hypot(ins.x - prev.x, ins.y - prev.y) >= 0.5) {
                                expanded.add(new Pt2(ins.x, ins.y));
                            }
                        }
                    }
                }
                expanded.add(w.pts.get(w.pts.size() - 1));
                ways.set(b, new NormalizedWay(w.wayId, w.roadClass, w.normalizedName, expanded));
            }
        }

        // Spatial hash clustering into GraphNodes (NODE_MERGE_METERS = 2.5m)
        final double cellSize = 5.0;
        Map<Long, List<GraphNode>> grid = new HashMap<>();
        List<GraphNode> nodes = new ArrayList<>();
        List<GraphEdge> edges = new ArrayList<>();

        for (NormalizedWay w : ways) {
            int prevNodeId = -1;
            for (Pt2 pt : w.pts) {
                int nodeId = findOrCreateNode(pt.x, pt.y, cellSize, grid, nodes);
                if (prevNodeId >= 0 && prevNodeId != nodeId) {
                    GraphNode n1 = nodes.get(prevNodeId);
                    GraphNode n2 = nodes.get(nodeId);
                    double len = Math.hypot(n2.x - n1.x, n2.y - n1.y);
                    if (len >= 0.5) {
                        double fwdAz = vectorAzimuthDeg(n2.x - n1.x, n2.y - n1.y);
                        double revAz = (fwdAz + 180.0) % 360.0;
                        GraphEdge fwd = new GraphEdge(prevNodeId, nodeId, w.wayId, w.roadClass, w.normalizedName, len, fwdAz);
                        GraphEdge rev = new GraphEdge(nodeId, prevNodeId, w.wayId, w.roadClass, w.normalizedName, len, revAz);
                        n1.edges.add(fwd);
                        n2.edges.add(rev);
                        edges.add(fwd);
                        edges.add(rev);
                    }
                }
                prevNodeId = nodeId;
            }
        }

        return new LocalGraph(centerLat, centerLon, metersPerDegLon, nodes, edges);
    }

    private static int findOrCreateNode(double x,
                                        double y,
                                        double cellSize,
                                        Map<Long, List<GraphNode>> grid,
                                        List<GraphNode> nodes) {
        int gx = (int) Math.floor(x / cellSize);
        int gy = (int) Math.floor(y / cellSize);
        GraphNode best = null;
        double bestDist = NODE_MERGE_METERS;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                long key = gridKey(gx + dx, gy + dy);
                List<GraphNode> bucket = grid.get(key);
                if (bucket == null) continue;
                for (GraphNode n : bucket) {
                    double d = Math.hypot(x - n.x, y - n.y);
                    if (d <= bestDist) {
                        bestDist = d;
                        best = n;
                    }
                }
            }
        }
        if (best != null) {
            best.mergeCount++;
            return best.id;
        }
        GraphNode created = new GraphNode(nodes.size(), x, y);
        nodes.add(created);
        grid.computeIfAbsent(gridKey(gx, gy), k -> new ArrayList<>(2)).add(created);
        return created.id;
    }

    private static long gridKey(int gx, int gy) {
        return (((long) gx) << 32) | (gy & 0xFFFFFFFFL);
    }

    private static double[] closestPointOnSegment(double px, double py,
                                                  double x1, double y1,
                                                  double x2, double y2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double lenSq = dx * dx + dy * dy;
        double t = lenSq < 1e-9 ? 0.0 : ((px - x1) * dx + (py - y1) * dy) / lenSq;
        t = Math.max(0.0, Math.min(1.0, t));
        double cx = x1 + t * dx;
        double cy = y1 + t * dy;
        double dist = Math.hypot(px - cx, py - cy);
        return new double[]{cx, cy, dist, t};
    }

    private static double computeEntryAzimuthDeg(List<Pt2> pts, double lookbackMeters) {
        if (pts.size() < 2) return 0.0;
        Pt2 end = pts.get(pts.size() - 1);
        double accum = 0.0;
        for (int i = pts.size() - 1; i >= 1; i--) {
            Pt2 a = pts.get(i - 1);
            Pt2 b = pts.get(i);
            double seg = Math.hypot(b.x - a.x, b.y - a.y);
            accum += seg;
            if (accum >= lookbackMeters || i == 1) {
                return vectorAzimuthDeg(end.x - a.x, end.y - a.y);
            }
        }
        Pt2 p0 = pts.get(0);
        return vectorAzimuthDeg(end.x - p0.x, end.y - p0.y);
    }

    private static double computeExitAzimuthDeg(List<Pt2> pts, double lookaheadMeters) {
        if (pts.size() < 2) return 0.0;
        Pt2 start = pts.get(0);
        double accum = 0.0;
        for (int i = 0; i < pts.size() - 1; i++) {
            Pt2 a = pts.get(i);
            Pt2 b = pts.get(i + 1);
            double seg = Math.hypot(b.x - a.x, b.y - a.y);
            accum += seg;
            if (accum >= lookaheadMeters || i == pts.size() - 2) {
                return vectorAzimuthDeg(b.x - start.x, b.y - start.y);
            }
        }
        Pt2 last = pts.get(pts.size() - 1);
        return vectorAzimuthDeg(last.x - start.x, last.y - start.y);
    }

    private static List<Pt2> truncatePolylineAtDistance(List<Pt2> pts, double maxDist) {
        if (pts.size() < 2) return pts;
        List<Pt2> out = new ArrayList<>();
        out.add(pts.get(0));
        double accum = 0.0;
        for (int i = 0; i < pts.size() - 1; i++) {
            Pt2 a = pts.get(i);
            Pt2 b = pts.get(i + 1);
            double seg = Math.hypot(b.x - a.x, b.y - a.y);
            if (accum + seg >= maxDist) {
                double rem = maxDist - accum;
                if (seg > 0.1 && rem > 0.2) {
                    double f = rem / seg;
                    out.add(new Pt2(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f));
                }
                break;
            }
            out.add(b);
            accum += seg;
        }
        return out.size() >= 2 ? out : Arrays.asList(pts.get(0), pts.get(1));
    }

    private static double totalPolylineLength(List<Pt2> pts) {
        double sum = 0.0;
        for (int i = 0; i < pts.size() - 1; i++) {
            Pt2 a = pts.get(i);
            Pt2 b = pts.get(i + 1);
            sum += Math.hypot(b.x - a.x, b.y - a.y);
        }
        return sum;
    }

    private static List<LatLonPoint> toLatLonList(LocalGraph graph, List<Pt2> pts) {
        List<LatLonPoint> out = new ArrayList<>(pts.size());
        for (Pt2 p : pts) {
            out.add(graph.toLatLon(p.x, p.y));
        }
        return out;
    }

    public static double vectorAzimuthDeg(double dEast, double dNorth) {
        double deg = Math.toDegrees(Math.atan2(dEast, dNorth));
        return (deg + 360.0) % 360.0;
    }

    public static double absAngleDeltaDeg(double a, double b) {
        double diff = Math.abs(a - b) % 360.0;
        return diff > 180.0 ? 360.0 - diff : diff;
    }

    /** Signed delta in (-180, +180]: positive = clockwise (right), negative = counterclockwise (left). */
    public static double signedAngleDeltaDeg(double fromDeg, double toDeg) {
        double diff = ((toDeg - fromDeg) % 360.0 + 540.0) % 360.0 - 180.0;
        return diff <= -180.0 ? diff + 360.0 : diff;
    }
}
