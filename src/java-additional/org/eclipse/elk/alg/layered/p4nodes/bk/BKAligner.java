/*******************************************************************************
 * Copyright (c) 2015, 2025 Kiel University and others.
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
package org.eclipse.elk.alg.layered.p4nodes.bk;

import java.util.List;
import java.util.Set;

import org.eclipse.elk.alg.layered.graph.LEdge;
import org.eclipse.elk.alg.layered.graph.LGraph;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LNode.NodeType;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.alg.layered.p4nodes.bk.BKAlignedLayout.HDirection;
import org.eclipse.elk.alg.layered.p4nodes.bk.BKAlignedLayout.VDirection;
import org.eclipse.elk.core.util.Pair;

/**
 * Allocation-free BKAligner:
 * - Eliminates getBlocks(bal) LinkedHashMap + ArrayList<LNode> allocations in insideBlockShift
 * - Eliminates Lists.reverse wrapper allocations and LNode.getConnectedEdges() CombineIter allocations
 */
public class BKAligner {

    private final LGraph layeredGraph;
    private final NeighborhoodInformation ni;

    public BKAligner(final LGraph layeredGraph, final NeighborhoodInformation ni) {
        this.layeredGraph = layeredGraph;
        this.ni = ni;
    }

    public void verticalAlignment(final BKAlignedLayout bal, final Set<LEdge> markedEdges) {
        final List<Layer> layers = layeredGraph.getLayers();
        final int numLayers = layers.size();
        for (int l = 0; l < numLayers; l++) {
            final List<LNode> nodes = layers.get(l).getNodes();
            for (int i = 0, nn = nodes.size(); i < nn; i++) {
                LNode v = nodes.get(i);
                int id = v.id;
                bal.root[id] = v;
                bal.align[id] = v;
                bal.innerShift[id] = 0.0;
            }
        }

        final boolean leftDir = (bal.hdir == HDirection.LEFT);
        final boolean upDir = (bal.vdir == VDirection.UP);
        final boolean hasMarked = !markedEdges.isEmpty();

        final int lStart = leftDir ? numLayers - 1 : 0;
        final int lStep = leftDir ? -1 : 1;

        for (int l = lStart; leftDir ? (l >= 0) : (l < numLayers); l += lStep) {
            final List<LNode> nodes = layers.get(l).getNodes();
            final int nn = nodes.size();
            int r = upDir ? Integer.MAX_VALUE : -1;

            final int nStart = upDir ? nn - 1 : 0;
            final int nStep = upDir ? -1 : 1;

            for (int nIdx = nStart; upDir ? (nIdx >= 0) : (nIdx < nn); nIdx += nStep) {
                final LNode vik = nodes.get(nIdx);
                final int vikId = vik.id;
                final List<Pair<LNode, LEdge>> neighbors = leftDir
                        ? ni.rightNeighbors.get(vikId)
                        : ni.leftNeighbors.get(vikId);

                final int d = neighbors.size();
                if (d > 0) {
                    int low = ((d + 1) >> 1) - 1;
                    int high = (d >> 1);

                    if (upDir) {
                        for (int m = high; m >= low; m--) {
                            if (bal.align[vikId] == vik) {
                                Pair<LNode, LEdge> umPair = neighbors.get(m);
                                LNode um = umPair.getFirst();
                                int umIndex = ni.nodeIndex[um.id];
                                if (r > umIndex && (!hasMarked || !markedEdges.contains(umPair.getSecond()))) {
                                    bal.align[um.id] = vik;
                                    LNode root = bal.root[um.id];
                                    bal.root[vikId] = root;
                                    bal.align[vikId] = root;
                                    if (vik.getType() != NodeType.LONG_EDGE) {
                                        bal.od[root.id] = false;
                                    }
                                    r = umIndex;
                                }
                            }
                        }
                    } else {
                        for (int m = low; m <= high; m++) {
                            if (bal.align[vikId] == vik) {
                                Pair<LNode, LEdge> umPair = neighbors.get(m);
                                LNode um = umPair.getFirst();
                                int umIndex = ni.nodeIndex[um.id];
                                if (r < umIndex && (!hasMarked || !markedEdges.contains(umPair.getSecond()))) {
                                    bal.align[um.id] = vik;
                                    LNode root = bal.root[um.id];
                                    bal.root[vikId] = root;
                                    bal.align[vikId] = root;
                                    if (vik.getType() != NodeType.LONG_EDGE) {
                                        bal.od[root.id] = false;
                                    }
                                    r = umIndex;
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static LEdge findEdgeFast(final LNode source, final LNode target) {
        final List<LPort> ports = source.getPorts();
        for (int p = 0, pn = ports.size(); p < pn; p++) {
            LPort port = ports.get(p);
            List<LEdge> inEdges = port.getIncomingEdges();
            for (int e = 0, en = inEdges.size(); e < en; e++) {
                LEdge edge = inEdges.get(e);
                if (edge.getSource().getNode() == target || edge.getTarget().getNode() == target) {
                    return edge;
                }
            }
            List<LEdge> outEdges = port.getOutgoingEdges();
            for (int e = 0, en = outEdges.size(); e < en; e++) {
                LEdge edge = outEdges.get(e);
                if (edge.getTarget().getNode() == target || edge.getSource().getNode() == target) {
                    return edge;
                }
            }
        }
        return null;
    }

    public void insideBlockShift(final BKAlignedLayout bal) {
        final List<Layer> layers = layeredGraph.getLayers();
        final boolean leftDir = (bal.hdir == HDirection.LEFT);

        for (int l = 0, ln = layers.size(); l < ln; l++) {
            final List<LNode> nodes = layers.get(l).getNodes();
            for (int i = 0, nn = nodes.size(); i < nn; i++) {
                final LNode root = nodes.get(i);
                if (bal.root[root.id] != root) {
                    continue;
                }

                double spaceAbove = root.getMargin().top;
                double spaceBelow = root.getSize().y + root.getMargin().bottom;
                bal.innerShift[root.id] = 0.0;

                LNode current = root;
                LNode next;
                while ((next = bal.align[current.id]) != root) {
                    LEdge edge = findEdgeFast(current, next);
                    double portPosDiff;
                    if (leftDir) {
                        portPosDiff = edge.getTarget().getPosition().y + edge.getTarget().getAnchor().y
                                - edge.getSource().getPosition().y - edge.getSource().getAnchor().y;
                    } else {
                        portPosDiff = edge.getSource().getPosition().y + edge.getSource().getAnchor().y
                                - edge.getTarget().getPosition().y - edge.getTarget().getAnchor().y;
                    }

                    double nextInnerShift = bal.innerShift[current.id] + portPosDiff;
                    bal.innerShift[next.id] = nextInnerShift;

                    double reqAbove = next.getMargin().top - nextInnerShift;
                    if (reqAbove > spaceAbove) spaceAbove = reqAbove;
                    double reqBelow = nextInnerShift + next.getSize().y + next.getMargin().bottom;
                    if (reqBelow > spaceBelow) spaceBelow = reqBelow;

                    current = next;
                }

                current = root;
                do {
                    bal.innerShift[current.id] += spaceAbove;
                    current = bal.align[current.id];
                } while (current != root);

                bal.blockSize[root.id] = spaceAbove + spaceBelow;
            }
        }
    }
}
