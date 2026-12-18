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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.eclipse.elk.alg.layered.graph.LGraph;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.alg.layered.options.EdgeStraighteningStrategy;
import org.eclipse.elk.alg.layered.options.InternalProperties;
import org.eclipse.elk.alg.layered.options.LayeredOptions;
import org.eclipse.elk.alg.layered.options.Spacings;
import org.eclipse.elk.alg.layered.p4nodes.bk.BKAlignedLayout.HDirection;
import org.eclipse.elk.alg.layered.p4nodes.bk.BKAlignedLayout.VDirection;
import org.eclipse.elk.alg.layered.p4nodes.bk.ThresholdStrategy.NullThresholdStrategy;
import org.eclipse.elk.alg.layered.p4nodes.bk.ThresholdStrategy.SimpleThresholdStrategy;

/**
 * Unboxed & array-indexed BKCompactor:
 * - Replaces HashMap<LNode, ClassNode> with direct ClassNode[] indexed by node.id
 * - Pre-caches SPACING_NODE_NODE outside the inner loop
 * - Replaces LinkedList Queue & Lists.reverse wrappers with primitive cursor queue & indexed loops
 */
public class BKCompactor implements ICompactor {

    private final LGraph layeredGraph;
    private final ThresholdStrategy threshStrategy;
    private final NeighborhoodInformation ni;
    private final Spacings spacings;
    private final double nodeNodeSpacing;
    private final ClassNode[] sinkById;
    private final ArrayList<ClassNode> activeSinks = new ArrayList<ClassNode>();
    private final ArrayList<ClassNode> sinkQueue = new ArrayList<ClassNode>();

    public BKCompactor(final LGraph layeredGraph, final NeighborhoodInformation ni) {
        this.layeredGraph = layeredGraph;
        this.ni = ni;
        this.spacings = layeredGraph.getProperty(InternalProperties.SPACINGS);
        this.nodeNodeSpacing = layeredGraph.getProperty(LayeredOptions.SPACING_NODE_NODE).doubleValue();
        this.sinkById = new ClassNode[ni.nodeCount];

        if (layeredGraph.getProperty(LayeredOptions.NODE_PLACEMENT_BK_EDGE_STRAIGHTENING)
                == EdgeStraighteningStrategy.IMPROVE_STRAIGHTNESS) {
            threshStrategy = new SimpleThresholdStrategy();
        } else {
            threshStrategy = new NullThresholdStrategy();
        }
    }

    @Override
    public void horizontalCompaction(final BKAlignedLayout bal) {
        final List<Layer> layers = layeredGraph.getLayers();
        final int numLayers = layers.size();
        final boolean upDir = (bal.vdir == VDirection.UP);
        final boolean leftDir = (bal.hdir == HDirection.LEFT);
        final double initShift = upDir ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;

        for (int l = 0; l < numLayers; l++) {
            final List<LNode> nodes = layers.get(l).getNodes();
            for (int i = 0, nn = nodes.size(); i < nn; i++) {
                LNode node = nodes.get(i);
                int id = node.id;
                bal.sink[id] = node;
                bal.shift[id] = initShift;
            }
        }

        for (int i = 0, n = activeSinks.size(); i < n; i++) {
            ClassNode cn = activeSinks.get(i);
            sinkById[cn.node.id] = null;
        }
        activeSinks.clear();

        threshStrategy.init(bal, ni);
        Arrays.fill(bal.hasY, false);

        final int lStart = leftDir ? numLayers - 1 : 0;
        final int lStep = leftDir ? -1 : 1;

        for (int l = lStart; leftDir ? (l >= 0) : (l < numLayers); l += lStep) {
            final List<LNode> nodes = layers.get(l).getNodes();
            final int nn = nodes.size();
            final int nStart = upDir ? nn - 1 : 0;
            final int nStep = upDir ? -1 : 1;
            for (int i = nStart; upDir ? (i >= 0) : (i < nn); i += nStep) {
                LNode v = nodes.get(i);
                if (bal.root[v.id] == v) {
                    placeBlock(v, bal);
                }
            }
        }

        placeClasses(bal);

        for (int l = lStart; leftDir ? (l >= 0) : (l < numLayers); l += lStep) {
            final List<LNode> nodes = layers.get(l).getNodes();
            for (int i = 0, nn = nodes.size(); i < nn; i++) {
                LNode v = nodes.get(i);
                int vid = v.id;
                LNode r = bal.root[vid];
                bal.y[vid] = bal.y[r.id];

                if (v == r) {
                    double sinkShift = bal.shift[bal.sink[vid].id];
                    if ((upDir && sinkShift > Double.NEGATIVE_INFINITY)
                            || (!upDir && sinkShift < Double.POSITIVE_INFINITY)) {
                        bal.y[vid] += sinkShift;
                    }
                }
            }
        }

        threshStrategy.postProcess();
    }

    private void placeBlock(final LNode root, final BKAlignedLayout bal) {
        final int rootId = root.id;
        if (bal.hasY[rootId]) {
            return;
        }

        boolean isInitialAssignment = true;
        bal.hasY[rootId] = true;
        bal.y[rootId] = 0.0;

        final boolean upDir = (bal.vdir == VDirection.UP);
        LNode currentNode = root;
        double thresh = upDir ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;

        do {
            final int currentId = currentNode.id;
            final int currentIndexInLayer = ni.nodeIndex[currentId];
            final List<LNode> layerNodes = currentNode.getLayer().getNodes();
            final int currentLayerSize = layerNodes.size();

            if ((!upDir && currentIndexInLayer > 0)
                    || (upDir && currentIndexInLayer < (currentLayerSize - 1))) {

                final LNode neighbor = upDir
                        ? layerNodes.get(currentIndexInLayer + 1)
                        : layerNodes.get(currentIndexInLayer - 1);
                final LNode neighborRoot = bal.root[neighbor.id];
                final int neighborRootId = neighborRoot.id;

                placeBlock(neighborRoot, bal);

                thresh = threshStrategy.calculateThreshold(thresh, root, currentNode);

                if (bal.sink[rootId] == root) {
                    bal.sink[rootId] = bal.sink[neighborRootId];
                }

                if (bal.sink[rootId] == bal.sink[neighborRootId]) {
                    double spacing = spacings.getVerticalSpacing(currentNode, neighbor);
                    if (upDir) {
                        double currentBlockPosition = bal.y[rootId];
                        double newPosition = bal.y[neighborRootId]
                                + bal.innerShift[neighbor.id]
                                - neighbor.getMargin().top
                                - spacing
                                - currentNode.getMargin().bottom
                                - currentNode.getSize().y
                                - bal.innerShift[currentId];

                        double cand = newPosition < thresh ? newPosition : thresh;
                        if (isInitialAssignment) {
                            isInitialAssignment = false;
                            bal.y[rootId] = cand;
                        } else if (cand < currentBlockPosition) {
                            bal.y[rootId] = cand;
                        }
                    } else {
                        double currentBlockPosition = bal.y[rootId];
                        double newPosition = bal.y[neighborRootId]
                                + bal.innerShift[neighbor.id]
                                + neighbor.getSize().y
                                + neighbor.getMargin().bottom
                                + spacing
                                + currentNode.getMargin().top
                                - bal.innerShift[currentId];

                        double cand = newPosition > thresh ? newPosition : thresh;
                        if (isInitialAssignment) {
                            isInitialAssignment = false;
                            bal.y[rootId] = cand;
                        } else if (cand > currentBlockPosition) {
                            bal.y[rootId] = cand;
                        }
                    }
                } else {
                    ClassNode sinkNode = getOrCreateClassNode(bal.sink[rootId]);
                    ClassNode neighborSink = getOrCreateClassNode(bal.sink[neighborRootId]);

                    if (upDir) {
                        double requiredSpace = bal.y[rootId]
                                + bal.innerShift[currentId]
                                + currentNode.getSize().y
                                + currentNode.getMargin().bottom
                                + nodeNodeSpacing
                                - (bal.y[neighborRootId]
                                   + bal.innerShift[neighbor.id]
                                   - neighbor.getMargin().top);
                        sinkNode.addEdge(neighborSink, requiredSpace);
                    } else {
                        double requiredSpace = bal.y[rootId]
                                + bal.innerShift[currentId]
                                - currentNode.getMargin().top
                                - bal.y[neighborRootId]
                                - bal.innerShift[neighbor.id]
                                - neighbor.getSize().y
                                - neighbor.getMargin().bottom
                                - nodeNodeSpacing;
                        sinkNode.addEdge(neighborSink, requiredSpace);
                    }
                }
            } else {
                thresh = threshStrategy.calculateThreshold(thresh, root, currentNode);
            }

            currentNode = bal.align[currentId];
        } while (currentNode != root);

        threshStrategy.finishBlock(root);
    }

    private void placeClasses(final BKAlignedLayout bal) {
        final int numSinks = activeSinks.size();
        if (numSinks == 0) {
            return;
        }
        sinkQueue.clear();
        for (int i = 0; i < numSinks; i++) {
            ClassNode n = activeSinks.get(i);
            if (n.indegree == 0) {
                sinkQueue.add(n);
            }
        }

        final boolean downDir = (bal.vdir == VDirection.DOWN);
        int head = 0;
        while (head < sinkQueue.size()) {
            ClassNode n = sinkQueue.get(head++);
            if (!n.hasShift) {
                n.classShift = 0.0;
                n.hasShift = true;
            }

            final ArrayList<ClassEdge> out = n.outgoing;
            for (int i = 0, en = out.size(); i < en; i++) {
                ClassEdge e = out.get(i);
                ClassNode tgt = e.target;
                double cand = n.classShift + e.separation;
                if (!tgt.hasShift) {
                    tgt.classShift = cand;
                    tgt.hasShift = true;
                } else if (downDir) {
                    if (cand < tgt.classShift) tgt.classShift = cand;
                } else {
                    if (cand > tgt.classShift) tgt.classShift = cand;
                }

                if (--tgt.indegree == 0) {
                    sinkQueue.add(tgt);
                }
            }
        }

        for (int i = 0; i < numSinks; i++) {
            ClassNode n = activeSinks.get(i);
            if (n.hasShift) {
                bal.shift[n.node.id] = n.classShift;
            }
        }
    }

    private ClassNode getOrCreateClassNode(final LNode sinkNode) {
        int id = sinkNode.id;
        ClassNode node = sinkById[id];
        if (node == null) {
            node = new ClassNode(sinkNode);
            sinkById[id] = node;
            activeSinks.add(node);
        }
        return node;
    }

    private static final class ClassNode {
        double classShift = 0.0;
        boolean hasShift = false;
        final LNode node;
        final ArrayList<ClassEdge> outgoing = new ArrayList<ClassEdge>(4);
        int indegree = 0;

        ClassNode(final LNode node) {
            this.node = node;
        }

        void addEdge(final ClassNode target, final double separation) {
            outgoing.add(new ClassEdge(target, separation));
            target.indegree++;
        }
    }

    private static final class ClassEdge {
        final double separation;
        final ClassNode target;

        ClassEdge(final ClassNode target, final double separation) {
            this.target = target;
            this.separation = separation;
        }
    }
}
