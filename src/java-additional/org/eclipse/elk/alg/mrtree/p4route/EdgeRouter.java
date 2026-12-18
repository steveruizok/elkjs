/*******************************************************************************
 * Copyright (c) 2013 - 2025 Kiel University and others.
 * 
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0.
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License v. 2.0 are satisfied: GPL-3.0 which is available at
 * https://www.gnu.org/licenses/gpl-3.0-standalone.html.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/
package org.eclipse.elk.alg.mrtree.p4route;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.elk.alg.mrtree.TreeLayoutPhases;
import org.eclipse.elk.alg.mrtree.TreeUtil;
import org.eclipse.elk.alg.mrtree.graph.TEdge;
import org.eclipse.elk.alg.mrtree.graph.TGraph;
import org.eclipse.elk.alg.mrtree.graph.TNode;
import org.eclipse.elk.alg.mrtree.intermediate.IntermediateProcessorStrategy;
import org.eclipse.elk.alg.mrtree.options.EdgeRoutingMode;
import org.eclipse.elk.alg.mrtree.options.InternalProperties;
import org.eclipse.elk.alg.mrtree.options.MrTreeOptions;
import org.eclipse.elk.core.alg.ILayoutPhase;
import org.eclipse.elk.core.alg.LayoutProcessorConfiguration;
import org.eclipse.elk.core.math.ElkMath;
import org.eclipse.elk.core.math.ElkRectangle;
import org.eclipse.elk.core.math.KVector;
import org.eclipse.elk.core.math.KVectorChain;
import org.eclipse.elk.core.options.Direction;
import org.eclipse.elk.core.util.IElkProgressMonitor;
import org.eclipse.elk.core.util.Pair;
import org.eclipse.elk.core.util.Triple;

/**
 * O(N log d) indexed MrTree EdgeRouter:
 * - Replaces three O(N * M) & O(N * N) full-graph scans (TreeUtil.getAllOutgoingEdges,
 *   TreeUtil.getAllIncomingEdges, and approachCrossesNode) with O(N + M) pre-bucketed
 *   per-node edge lists and per-level node lists + AABB quick-reject.
 */
public class EdgeRouter implements ILayoutPhase<TreeLayoutPhases, TGraph> {

    private static final double ONE_HALF = 0.5;
    private static final double STEEP_END_THRESHOLD = 50;
    private static final double STEEP_END_RATIO = 5.3;
    private static final double STEEP_END_SAMPLE_HEIGHT = 40;

    private static final LayoutProcessorConfiguration<TreeLayoutPhases, TGraph> INTERMEDIATE_PROCESSING_CONFIG =
            LayoutProcessorConfiguration.<TreeLayoutPhases, TGraph>create()
                    .before(TreeLayoutPhases.P4_EDGE_ROUTING)
                        .add(IntermediateProcessorStrategy.LEVEL_COORDS)
                        .add(IntermediateProcessorStrategy.COMPACTION_PROC)
                        .add(IntermediateProcessorStrategy.GRAPH_BOUNDS_PROC);

    @Override
    public LayoutProcessorConfiguration<TreeLayoutPhases, TGraph> getLayoutProcessorConfiguration(final TGraph graph) {
        return INTERMEDIATE_PROCESSING_CONFIG;
    }

    @Override
    public void process(final TGraph tGraph, final IElkProgressMonitor progressMonitor) {
        progressMonitor.begin("Edge routing", 1);

        EdgeRoutingMode mode = tGraph.getProperty(MrTreeOptions.EDGE_ROUTING_MODE);
        if (mode == EdgeRoutingMode.MIDDLE_TO_MIDDLE) {
            middleToMiddle(tGraph);
        } else if (mode == EdgeRoutingMode.AVOID_OVERLAP) {
            avoidOverlap(tGraph);
            List<TEdge> edges = tGraph.getEdges();
            for (int i = 0, m = edges.size(); i < m; i++) {
                TEdge e = edges.get(i);
                if (e.getBendPoints().size() < 2) {
                    middleToMiddleEdgeRoute(e);
                }
            }
        }

        progressMonitor.done();
    }

    private void middleToMiddle(final TGraph tGraph) {
        List<TEdge> edges = tGraph.getEdges();
        for (int i = 0, m = edges.size(); i < m; i++) {
            middleToMiddleEdgeRoute(edges.get(i));
        }
    }

    private void middleToMiddleEdgeRoute(final TEdge tEdge) {
        KVectorChain bendPoints = tEdge.getBendPoints();
        TNode source = tEdge.getSource();
        TNode target = tEdge.getTarget();

        KVector sourcePoint = new KVector(source.getPosition().x + source.getSize().x * 0.5,
                source.getPosition().y + source.getSize().y * 0.5);
        KVector targetPoint = new KVector(target.getPosition().x + target.getSize().x * 0.5,
                target.getPosition().y + target.getSize().y * 0.5);

        bendPoints.addFirst(sourcePoint);
        bendPoints.addLast(targetPoint);

        TreeUtil.toNodeBorder(sourcePoint, bendPoints.get(1), source.getSize());
        TreeUtil.toNodeBorder(targetPoint, bendPoints.get(bendPoints.size() - 2), target.getSize());
    }

    @SuppressWarnings("unchecked")
    private void avoidOverlap(final TGraph tGraph) {
        final List<TNode> nodes = tGraph.getNodes();
        final List<TEdge> edges = tGraph.getEdges();
        if (nodes.isEmpty()) {
            return;
        }

        final double nodeBendpointPadding = tGraph.getProperty(MrTreeOptions.SPACING_EDGE_NODE);
        final double edgeEndTexturePadding = tGraph.getProperty(MrTreeOptions.EDGE_END_TEXTURE_LENGTH);
        final Direction d = tGraph.getProperty(MrTreeOptions.DIRECTION);
        final boolean horiz = d.isHorizontal();

        // Single O(N) pass: assign sequential slot, cache TREE_LEVEL, find maxNodeId & maxLevel & superRoot flags
        int maxNodeId = 0;
        int maxLevel = 0;
        final int nCount = nodes.size();
        final boolean[] isSuperRoot = new boolean[nCount];
        final int[] nodeLevelBySlot = new int[nCount];
        for (int i = 0; i < nCount; i++) {
            TNode nd = nodes.get(i);
            if (nd.id > maxNodeId) maxNodeId = nd.id;
            int lv = nd.getProperty(MrTreeOptions.TREE_LEVEL);
            nodeLevelBySlot[i] = lv;
            if (lv > maxLevel) maxLevel = lv;
            isSuperRoot[i] = "SUPER_ROOT".equals(nd.getLabel());
        }

        final int[] idToSlot = new int[maxNodeId + 1];
        for (int i = 0; i < nCount; i++) {
            idToSlot[nodes.get(i).id] = i;
        }

        final List<TNode>[] nodesByLevel = new List[maxLevel + 1];
        for (int lv = 0; lv <= maxLevel; lv++) {
            nodesByLevel[lv] = new ArrayList<TNode>();
        }
        for (int i = 0; i < nCount; i++) {
            if (!isSuperRoot[i]) {
                nodesByLevel[nodeLevelBySlot[i]].add(nodes.get(i));
            }
        }
        for (int lv = 0; lv <= maxLevel; lv++) {
            if (horiz) {
                nodesByLevel[lv].sort((a, b) -> Double.compare(a.getPosition().y, b.getPosition().y));
            } else {
                nodesByLevel[lv].sort((a, b) -> Double.compare(a.getPosition().x, b.getPosition().x));
            }
        }

        // Single O(M) pass: bucket unique non-same-level edges into outsBySlot and insBySlot
        final List<TEdge>[] outsBySlot = new List[nCount];
        final List<TEdge>[] insBySlot = new List[nCount];
        final List<TEdge> distinctEdges = new ArrayList<TEdge>(edges.size());
        final Set<TEdge> seenEdgeObjs = new HashSet<TEdge>(edges.size() * 2);
        final Set<String> seenOutStr = new HashSet<String>();

        for (int i = 0, m = edges.size(); i < m; i++) {
            TEdge e = edges.get(i);
            if (seenEdgeObjs.add(e)) {
                distinctEdges.add(e);
            }
            int sSlot = idToSlot[e.getSource().id];
            int tSlot = idToSlot[e.getTarget().id];
            if (nodeLevelBySlot[sSlot] == nodeLevelBySlot[tSlot]) {
                continue;
            }
            String key = e.getSource().id + "->" + e.getTarget().id + ":" + e.toString();
            if (!seenOutStr.add(key)) {
                continue;
            }
            if (!isSuperRoot[sSlot]) {
                if (outsBySlot[sSlot] == null) outsBySlot[sSlot] = new ArrayList<TEdge>(4);
                outsBySlot[sSlot].add(e);
            }
            if (insBySlot[tSlot] == null) insBySlot[tSlot] = new ArrayList<TEdge>(2);
            insBySlot[tSlot].add(e);
        }

        // 1. Set start points
        for (int slot = 0; slot < nCount; slot++) {
            if (isSuperRoot[slot]) continue;
            List<TEdge> outs = outsBySlot[slot];
            if (outs == null || outs.isEmpty()) continue;
            TNode n = nodes.get(slot);

            if (horiz) {
                outs.sort((x, y) -> Double.compare(firstPointY(x), firstPointY(y)));
            } else {
                outs.sort((x, y) -> Double.compare(firstPointX(x), firstPointX(y)));
            }

            boolean compactAsc = n.getProperty(InternalProperties.COMPACT_LEVEL_ASCENSION);
            int srcLv = nodeLevelBySlot[slot];
            int num = outs.size();
            for (int i = 0; i < num; i++) {
                TEdge oe = outs.get(i);
                int tgtLv = nodeLevelBySlot[idToSlot[oe.getTarget().id]];
                if (compactAsc && !(srcLv > tgtLv)) {
                    continue;
                }
                double interpolation = num == 1 ? ONE_HALF : (i + 1) / (double) (num + 1);
                if (d == Direction.LEFT) {
                    double levelEndCoord = n.getProperty(InternalProperties.LEVELMIN);
                    double y = n.getPosition().y + n.getSize().y * interpolation;
                    oe.getBendPoints().addFirst(Math.min(levelEndCoord, n.getPosition().x - nodeBendpointPadding), y);
                    oe.getBendPoints().addFirst(n.getPosition().x, y);
                } else if (d == Direction.RIGHT) {
                    double levelEndCoord = n.getProperty(InternalProperties.LEVELMAX) + nodeBendpointPadding;
                    double y = n.getPosition().y + n.getSize().y * interpolation;
                    oe.getBendPoints().addFirst(levelEndCoord, y);
                    oe.getBendPoints().addFirst(n.getPosition().x + n.getSize().x, y);
                } else if (d == Direction.UP) {
                    double levelEndCoord = n.getProperty(InternalProperties.LEVELMIN);
                    double x = n.getPosition().x + n.getSize().x * interpolation;
                    oe.getBendPoints().addFirst(x, Math.min(n.getPosition().y - nodeBendpointPadding, levelEndCoord));
                    oe.getBendPoints().addFirst(x, n.getPosition().y);
                } else {
                    double levelEndCoord = n.getProperty(InternalProperties.LEVELMAX) + nodeBendpointPadding;
                    double x = n.getPosition().x + n.getSize().x * interpolation;
                    oe.getBendPoints().addFirst(x, levelEndCoord);
                    oe.getBendPoints().addFirst(x, n.getPosition().y + n.getSize().y);
                }
            }
        }

        // 2. Special edges (multi-level & back-edges)
        avoidOverlapSpecialEdgesFast(tGraph, distinctEdges, idToSlot, nodeLevelBySlot, nodesByLevel,
                maxLevel + 1, d, nodeBendpointPadding, edgeEndTexturePadding);

        // 3. Set end points using level-bucketed obstacle check!
        final ElkRectangle scratchRect = new ElkRectangle();
        for (int slot = 0; slot < nCount; slot++) {
            if (isSuperRoot[slot]) continue;
            List<TEdge> ins = insBySlot[slot];
            if (ins == null || ins.isEmpty()) continue;
            TNode n = nodes.get(slot);

            if (horiz) {
                ins.sort((x, y) -> Double.compare(lastPointY(x), lastPointY(y)));
            } else {
                ins.sort((x, y) -> Double.compare(lastPointX(x), lastPointX(y)));
            }

            int targetLv = nodeLevelBySlot[slot];
            int num = ins.size();
            for (int i = 0; i < num; i++) {
                TEdge ie = ins.get(i);
                int sourceLv = nodeLevelBySlot[idToSlot[ie.getSource().id]];
                double interpolation = num == 1 ? ONE_HALF : (1 + i) / (double) (num + 1);
                if (!routeEdgeBetweenAdjacentLevelsFast(ie, sourceLv, n, targetLv, nodesByLevel,
                        d, interpolation, edgeEndTexturePadding, nodeBendpointPadding, scratchRect)) {
                    appendFallbackEndPoints(tGraph, ie, sourceLv, n, targetLv, d, interpolation,
                            nodeBendpointPadding, edgeEndTexturePadding);
                }
            }
        }
    }

    private static double firstPointX(final TEdge e) {
        return e.getBendPoints().isEmpty() ? e.getTarget().getPosition().x : e.getBendPoints().getFirst().x;
    }

    private static double firstPointY(final TEdge e) {
        return e.getBendPoints().isEmpty() ? e.getTarget().getPosition().y : e.getBendPoints().getFirst().y;
    }

    private static double lastPointX(final TEdge e) {
        return e.getBendPoints().isEmpty() ? e.getSource().getPosition().x : e.getBendPoints().getLast().x;
    }

    private static double lastPointY(final TEdge e) {
        return e.getBendPoints().isEmpty() ? e.getSource().getPosition().y : e.getBendPoints().getLast().y;
    }

    private void avoidOverlapSpecialEdgesFast(final TGraph tGraph, final List<TEdge> distinctEdges,
            final int[] idToSlot, final int[] nodeLevelBySlot, final List<TNode>[] nodesByLevel,
            final int maxLevel, final Direction d,
            final double nodeBendpointPadding, final double edgeEndTexturePadding) {
        int sideOneEdges = 0, sideTwoEdges = 0;
        HashMap<Long, MultiLevelEdgeNodeNodeGap> nodeGaps = null;
        int[] outsPerLevel = null;
        int[] insPerLevel = null;

        for (int idx = 0, m = distinctEdges.size(); idx < m; idx++) {
            TEdge e = distinctEdges.get(idx);
            int sourceLevel = nodeLevelBySlot[idToSlot[e.getSource().id]];
            int targetLevel = nodeLevelBySlot[idToSlot[e.getTarget().id]];
            int levelDiff = targetLevel - sourceLevel;
            if (levelDiff == 1) {
                continue; // Fast common case (99.9% of tree edges!)
            }
            if (levelDiff > 1) {
                if (nodeGaps == null) {
                    nodeGaps = new HashMap<Long, MultiLevelEdgeNodeNodeGap>();
                }
                for (int curLevel = sourceLevel + 1; curLevel < targetLevel; curLevel++) {
                    List<TNode> nextLevelNodes = nodesByLevel[curLevel];
                    int nlSize = nextLevelNodes.size();
                    int i = 0;
                    double interpolation = (curLevel - sourceLevel) / (double) (targetLevel - sourceLevel);
                    if (d.isHorizontal()) {
                        double interpY = e.getSource().getPosition().y * (1 - interpolation)
                                + e.getTarget().getPosition().y * interpolation;
                        for (i = 0; i < nlSize; i++) {
                            if (nextLevelNodes.get(i).getPosition().y > interpY) break;
                        }
                        if (nlSize > 0) {
                            KVector start = e.getBendPoints().isEmpty()
                                    ? e.getSource().getPosition() : e.getBendPoints().getLast();
                            TNode lastNode = nextLevelNodes.get(nlSize - 1);
                            TNode firstNode = nextLevelNodes.get(0);
                            double lastY = lastNode.getPosition().y + lastNode.getSize().y;
                            double firstX = firstNode.getPosition().x + firstNode.getSize().x;
                            double firstY = firstNode.getPosition().y + firstNode.getSize().y;
                            if (i >= nlSize - 1 && start.y > lastY && e.getTarget().getPosition().y > lastY) continue;
                            if (i <= 0 && start.y < firstX && e.getTarget().getPosition().y < firstY) continue;
                        }
                    } else {
                        double interpX = e.getSource().getPosition().x * (1 - interpolation)
                                + e.getTarget().getPosition().x * interpolation;
                        for (i = 0; i < nlSize; i++) {
                            if (nextLevelNodes.get(i).getPosition().x > interpX) break;
                        }
                        if (nlSize > 0) {
                            KVector start = e.getBendPoints().isEmpty()
                                    ? e.getSource().getPosition() : e.getBendPoints().getLast();
                            TNode lastNode = nextLevelNodes.get(nlSize - 1);
                            TNode firstNode = nextLevelNodes.get(0);
                            double lastX = lastNode.getPosition().x + lastNode.getSize().x;
                            double firstX = firstNode.getPosition().x + firstNode.getSize().x;
                            if (i >= nlSize - 1 && start.x > lastX && e.getTarget().getPosition().x > lastX) continue;
                            if (i <= 0 && start.x < firstX && e.getTarget().getPosition().x < firstX) continue;
                        }
                    }

                    KVector bend1 = new KVector(), bend2 = new KVector();
                    e.getBendPoints().add(bend1);
                    e.getBendPoints().add(bend2);
                    Triple<KVector, KVector, TEdge> bendTriple = new Triple<KVector, KVector, TEdge>(bend1, bend2, e);
                    Long key = Long.valueOf(TreeUtil.getUniqueLong(curLevel, i));
                    MultiLevelEdgeNodeNodeGap gap = nodeGaps.get(key);
                    if (gap == null) {
                        gap = new MultiLevelEdgeNodeNodeGap(i == 0 ? null : nextLevelNodes.get(i - 1),
                                i == nlSize ? null : nextLevelNodes.get(i), bendTriple, tGraph);
                        nodeGaps.put(key, gap);
                    } else {
                        gap.addBendPoints(bendTriple);
                    }

                    if (!d.isHorizontal()) {
                        if (gap.isOnFirstNodeSide() && gap.getNeighborTwo().getPosition().x
                                <= tGraph.getProperty(InternalProperties.GRAPH_XMIN)) {
                            sideOneEdges++;
                        }
                        if (gap.isOnLastNodeSide()
                                && gap.getNeighborOne().getPosition().x + gap.getNeighborOne().getSize().x
                                >= tGraph.getProperty(InternalProperties.GRAPH_XMAX)) {
                            sideTwoEdges++;
                        }
                    } else {
                        if (gap.isOnFirstNodeSide() && gap.getNeighborTwo().getPosition().y
                                <= tGraph.getProperty(InternalProperties.GRAPH_YMIN)) {
                            sideOneEdges++;
                        }
                        if (gap.isOnLastNodeSide()
                                && gap.getNeighborOne().getPosition().y + gap.getNeighborOne().getSize().y
                                >= tGraph.getProperty(InternalProperties.GRAPH_YMAX)) {
                            sideTwoEdges++;
                        }
                    }
                }
            } else if (levelDiff == 0) {
                middleToMiddleEdgeRoute(e);
            } else {
                if (outsPerLevel == null) {
                    outsPerLevel = new int[maxLevel];
                    insPerLevel = new int[maxLevel];
                }
                outsPerLevel[sourceLevel]++;
                insPerLevel[targetLevel]++;
                Pair<Integer, Integer> sides = handleCycleEdge(e, d, tGraph, sideOneEdges, sideTwoEdges,
                        nodeBendpointPadding, edgeEndTexturePadding,
                        insPerLevel[targetLevel], outsPerLevel[sourceLevel]);
                sideOneEdges = sides.getFirst();
                sideTwoEdges = sides.getSecond();
            }
        }
    }

    private Pair<Integer, Integer> handleCycleEdge(final TEdge e, final Direction d,
            final TGraph tGraph, int sideOneEdges, int sideTwoEdges,
            final double nodeBendpointPadding, final double edgeEndTexturePadding,
            final int inCount, final int outCount) {
        TNode s = e.getSource(), t = e.getTarget();
        List<TNode> allNodes = tGraph.getNodes();
        double sum = 0, minCoord = Double.POSITIVE_INFINITY, maxCoord = Double.NEGATIVE_INFINITY;
        final boolean horiz = d.isHorizontal();
        for (int i = 0, n = allNodes.size(); i < n; i++) {
            TNode x = allNodes.get(i);
            if (horiz) {
                double py = x.getPosition().y, sy = x.getSize().y;
                sum += py + sy * 0.5;
                if (py < minCoord) minCoord = py;
                if (py + sy > maxCoord) maxCoord = py + sy;
            } else {
                double px = x.getPosition().x, sx = x.getSize().x;
                sum += px + sx * 0.5;
                if (px < minCoord) minCoord = px;
                if (px + sx > maxCoord) maxCoord = px + sx;
            }
        }
        double middleTree = sum / Math.max(1, allNodes.size());
        double sCenter = horiz
                ? (s.getPosition().y + s.getSize().y * 0.5)
                : (s.getPosition().x + s.getSize().x * 0.5);
        double bendTmp;
        if (sCenter > middleTree) {
            sideTwoEdges++;
            bendTmp = maxCoord + nodeBendpointPadding * sideTwoEdges;
        } else {
            sideOneEdges++;
            bendTmp = minCoord - nodeBendpointPadding * sideOneEdges;
        }

        if (d == Direction.LEFT) {
            e.getBendPoints().add(s.getProperty(InternalProperties.LEVELMIN) - nodeBendpointPadding, bendTmp);
            e.getBendPoints().add(t.getPosition().x + t.getSize().x + nodeBendpointPadding + edgeEndTexturePadding, bendTmp);
            e.getBendPoints().add(t.getPosition().x + t.getSize().x + nodeBendpointPadding + edgeEndTexturePadding,
                    t.getPosition().y + t.getSize().y * 0.5);
            e.getBendPoints().add(t.getPosition().x + t.getSize().x, t.getPosition().y + t.getSize().y * 0.5);
        } else if (d == Direction.RIGHT) {
            e.getBendPoints().add(s.getProperty(InternalProperties.LEVELMAX) + nodeBendpointPadding,
                    s.getPosition().y + s.getSize().y * 0.5);
            e.getBendPoints().add(s.getPosition().x + s.getSize().x + nodeBendpointPadding, bendTmp);
            e.getBendPoints().add(t.getPosition().x - nodeBendpointPadding - edgeEndTexturePadding, bendTmp);
            e.getBendPoints().add(t.getPosition().x - nodeBendpointPadding - edgeEndTexturePadding,
                    t.getPosition().y + t.getSize().y * 0.5);
            e.getBendPoints().add(t.getPosition().x, t.getPosition().y + t.getSize().y * 0.5);
        } else if (d == Direction.UP) {
            e.getBendPoints().add(bendTmp, s.getProperty(InternalProperties.LEVELMIN) - nodeBendpointPadding);
            e.getBendPoints().add(bendTmp,
                    t.getPosition().y + t.getSize().y + nodeBendpointPadding + edgeEndTexturePadding);
            e.getBendPoints().add(t.getPosition().x + t.getSize().x * 0.5,
                    t.getPosition().y + t.getSize().y + nodeBendpointPadding + edgeEndTexturePadding);
            e.getBendPoints().add(t.getPosition().x + t.getSize().x * 0.5,
                    t.getPosition().y + t.getSize().y + nodeBendpointPadding);
        } else {
            if (!e.getBendPoints().isEmpty()) {
                e.getBendPoints().getLast().y = s.getProperty(InternalProperties.LEVELMAX)
                        + nodeBendpointPadding * outCount;
            }
            e.getBendPoints().add(bendTmp,
                    s.getProperty(InternalProperties.LEVELMAX) + nodeBendpointPadding * outCount);
            e.getBendPoints().add(bendTmp,
                    t.getPosition().y - nodeBendpointPadding * inCount - edgeEndTexturePadding);
        }
        return new Pair<Integer, Integer>(sideOneEdges, sideTwoEdges);
    }

    private boolean routeEdgeBetweenAdjacentLevelsFast(final TEdge edge, final int sourceLevel,
            final TNode target, final int targetLevel, final List<TNode>[] nodesByLevel,
            final Direction direction, final double interpolation, final double requestedLength,
            final double nodeBendpointPadding, final ElkRectangle scratchRect) {
        KVectorChain bends = edge.getBendPoints();
        if (requestedLength <= 0 || targetLevel != sourceLevel + 1 || bends.isEmpty()) {
            return false;
        }

        double targetX = target.getPosition().x;
        double targetY = target.getPosition().y;
        double flowX = 0, flowY = 0;
        switch (direction) {
            case DOWN:
                targetX += target.getSize().x * interpolation;
                flowY = 1;
                break;
            case UP:
                targetX += target.getSize().x * interpolation;
                targetY += target.getSize().y;
                flowY = -1;
                break;
            case RIGHT:
                targetY += target.getSize().y * interpolation;
                flowX = 1;
                break;
            case LEFT:
                targetX += target.getSize().x;
                targetY += target.getSize().y * interpolation;
                flowX = -1;
                break;
            default:
                return false;
        }

        KVector previousBend = bends.getLast();
        double availableDistance = (targetX - previousBend.x) * flowX + (targetY - previousBend.y) * flowY;
        if (availableDistance <= 0) {
            return false;
        }

        double approachLength = Math.min(requestedLength, availableDistance);
        double approachX = targetX - flowX * approachLength;
        double approachY = targetY - flowY * approachLength;
        double levelStart = target.getProperty(direction == Direction.DOWN || direction == Direction.RIGHT
                ? InternalProperties.LEVELMIN : InternalProperties.LEVELMAX);
        double targetInset = direction.isHorizontal() ? (targetX - levelStart) * flowX
                : (targetY - levelStart) * flowY;
        double clearanceLength = Math.min(availableDistance, targetInset + nodeBendpointPadding);

        if (clearanceLength > approachLength && approachCrossesLevelNodes(edge, sourceLevel, targetLevel,
                nodesByLevel, previousBend, new KVector(approachX, approachY), nodeBendpointPadding, scratchRect)) {
            KVector levelBend = new KVector(targetX - flowX * clearanceLength,
                    targetY - flowY * clearanceLength);
            if (!previousBend.equals(levelBend)) {
                bends.add(levelBend);
                previousBend = levelBend;
            }
        }
        if (previousBend.x != approachX || previousBend.y != approachY) {
            bends.add(approachX, approachY);
        }
        bends.add(new KVector(targetX, targetY));
        return true;
    }

    private boolean approachCrossesLevelNodes(final TEdge edge, final int sourceLevel, final int targetLevel,
            final List<TNode>[] nodesByLevel, final KVector start, final KVector end,
            final double padding, final ElkRectangle obstacle) {
        final double segMinX = Math.min(start.x, end.x);
        final double segMaxX = Math.max(start.x, end.x);
        final double segMinY = Math.min(start.y, end.y);
        final double segMaxY = Math.max(start.y, end.y);
        final TNode src = edge.getSource();
        final TNode tgt = edge.getTarget();

        for (int lv = Math.max(0, sourceLevel); lv <= Math.min(nodesByLevel.length - 1, targetLevel); lv++) {
            List<TNode> lvlNodes = nodesByLevel[lv];
            for (int i = 0, n = lvlNodes.size(); i < n; i++) {
                TNode node = lvlNodes.get(i);
                if (node == src || node == tgt) {
                    continue;
                }
                double ox = node.getPosition().x - padding;
                double ow = node.getSize().x + 2 * padding;
                if (ox + ow < segMinX || ox > segMaxX) {
                    continue;
                }
                double oy = node.getPosition().y - padding;
                double oh = node.getSize().y + 2 * padding;
                if (oy + oh < segMinY || oy > segMaxY) {
                    continue;
                }
                obstacle.setRect(ox, oy, ow, oh);
                if (ElkMath.intersects(obstacle, start, end)
                        || ElkMath.contains(obstacle, start)
                        || ElkMath.contains(obstacle, end)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void appendFallbackEndPoints(final TGraph tGraph, final TEdge edge, final int sourceLevel,
            final TNode n, final int targetLevel, final Direction d, final double interpolation,
            final double nodeBendpointPadding, final double edgeEndTexturePadding) {
        KVectorChain bends = edge.getBendPoints();
        if (d == Direction.LEFT) {
            double levelStartCoord = n.getProperty(InternalProperties.LEVELMAX);
            if (n.getPosition().x + n.getSize().x + edgeEndTexturePadding < levelStartCoord) {
                bends.add(levelStartCoord + nodeBendpointPadding, n.getPosition().y + n.getSize().y * interpolation);
            } else if (!bends.isEmpty()) {
                double lastX = bends.getLast().x;
                double nextX = n.getPosition().x + n.getSize().x * 0.5;
                double lastY = bends.getLast().y;
                double nextY = n.getPosition().y + n.getSize().y * 0.5;
                if (edgeEndTexturePadding > 0 && Math.abs(lastY - nextY)
                        / (Math.abs(lastX - nextX) / STEEP_END_SAMPLE_HEIGHT) > STEEP_END_THRESHOLD) {
                    bends.add(n.getPosition().x + n.getSize().x + edgeEndTexturePadding / STEEP_END_RATIO,
                            n.getPosition().y + n.getSize().y * interpolation
                                    + (nextY > lastY ? -edgeEndTexturePadding * 0.5 : edgeEndTexturePadding * 0.5));
                }
            }
            bends.add(n.getPosition().x + n.getSize().x, n.getPosition().y + n.getSize().y * interpolation);
        } else if (d == Direction.RIGHT) {
            double levelStartCoord = n.getProperty(InternalProperties.LEVELMIN);
            if (n.getPosition().x - edgeEndTexturePadding > levelStartCoord) {
                bends.add(levelStartCoord - nodeBendpointPadding, n.getPosition().y + n.getSize().y * interpolation);
            } else if (!bends.isEmpty()) {
                double lastX = bends.getLast().x;
                double nextX = n.getPosition().x + n.getSize().x * 0.5;
                double lastY = bends.getLast().y;
                double nextY = n.getPosition().y + n.getSize().y * 0.5;
                if (edgeEndTexturePadding > 0 && Math.abs(lastY - nextY)
                        / (Math.abs(lastX - nextX) / STEEP_END_SAMPLE_HEIGHT) > STEEP_END_THRESHOLD) {
                    bends.add(n.getPosition().x - edgeEndTexturePadding / STEEP_END_RATIO,
                            n.getPosition().y + n.getSize().y * interpolation
                                    + (nextY > lastY ? -edgeEndTexturePadding * 0.5 : edgeEndTexturePadding * 0.5));
                }
            }
            bends.add(n.getPosition().x, n.getPosition().y + n.getSize().y * interpolation);
        } else if (d == Direction.UP) {
            double levelStartCoord = n.getProperty(InternalProperties.LEVELMAX);
            if (n.getPosition().y + n.getSize().y + edgeEndTexturePadding < levelStartCoord) {
                bends.add(n.getPosition().x + n.getSize().x * interpolation, levelStartCoord + nodeBendpointPadding);
            } else if (!bends.isEmpty()) {
                double lastX = bends.getLast().x;
                double nextX = n.getPosition().x + n.getSize().x * 0.5;
                double lastY = bends.getLast().y;
                double nextY = n.getPosition().y + n.getSize().y * 0.5;
                if (edgeEndTexturePadding > 0 && Math.abs(lastX - nextX)
                        / (Math.abs(lastY - nextY) / STEEP_END_SAMPLE_HEIGHT) > STEEP_END_THRESHOLD) {
                    bends.add(n.getPosition().x + n.getSize().x * interpolation
                            + (nextX > lastX ? -edgeEndTexturePadding * 0.5 : edgeEndTexturePadding * 0.5),
                            n.getPosition().y + edgeEndTexturePadding / STEEP_END_RATIO + n.getSize().y);
                }
            }
            bends.add(n.getPosition().x + n.getSize().x * interpolation, n.getPosition().y + n.getSize().y);
        } else {
            double levelStartCoord = n.getProperty(InternalProperties.LEVELMIN);
            if (sourceLevel > targetLevel) {
                bends.add(n.getPosition().x + n.getSize().x * interpolation, bends.getLast().y);
            } else if (n.getPosition().y - edgeEndTexturePadding > levelStartCoord) {
                bends.add(n.getPosition().x + n.getSize().x * interpolation, levelStartCoord - nodeBendpointPadding);
            } else if (!bends.isEmpty()) {
                double lastX = bends.getLast().x;
                double nextX = n.getPosition().x + n.getSize().x * 0.5;
                double lastY = bends.getLast().y;
                double nextY = n.getPosition().y + n.getSize().y * 0.5;
                if (edgeEndTexturePadding > 0 && Math.abs(lastX - nextX)
                        / (Math.abs(lastY - nextY) / STEEP_END_SAMPLE_HEIGHT) > STEEP_END_THRESHOLD) {
                    bends.add(n.getPosition().x + n.getSize().x * interpolation
                            + (nextX > lastX ? -edgeEndTexturePadding * 0.5 : edgeEndTexturePadding * 0.5),
                            n.getPosition().y - edgeEndTexturePadding / STEEP_END_RATIO);
                }
            }
            bends.add(n.getPosition().x + n.getSize().x * interpolation, n.getPosition().y);
        }
    }
}
