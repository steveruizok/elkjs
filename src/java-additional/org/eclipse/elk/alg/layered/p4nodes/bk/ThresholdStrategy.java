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

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;

import org.eclipse.elk.alg.layered.graph.LEdge;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.p4nodes.bk.BKAlignedLayout.HDirection;
import org.eclipse.elk.alg.layered.p4nodes.bk.BKAlignedLayout.VDirection;

/**
 * Allocation-optimized ThresholdStrategy for Brandes-Koepf edge straightening:
 * - Replaces HashSet<LNode> blockFinished with direct boolean[] indexed by node.id
 * - Eliminates LNode.getIncomingEdges()/getOutgoingEdges() Guava Iterables.concat allocations
 * - Replaces LinkedList & Stack with reusable ArrayDeque buffers
 */
public abstract class ThresholdStrategy {

    private static final double THRESHOLD = Double.MAX_VALUE;

    protected BKAlignedLayout bal;
    protected NeighborhoodInformation ni;
    protected boolean[] blockFinished = new boolean[32];
    protected final ArrayDeque<Postprocessable> postProcessablesQueue = new ArrayDeque<Postprocessable>();
    protected final ArrayDeque<Postprocessable> postProcessablesStack = new ArrayDeque<Postprocessable>();

    public void init(final BKAlignedLayout theBal, final NeighborhoodInformation theNi) {
        this.bal = theBal;
        this.ni = theNi;
        if (theNi.nodeCount > blockFinished.length) {
            blockFinished = new boolean[Math.max(theNi.nodeCount, blockFinished.length * 2)];
        } else {
            Arrays.fill(blockFinished, 0, theNi.nodeCount, false);
        }
        postProcessablesQueue.clear();
        postProcessablesStack.clear();
    }

    public void finishBlock(final LNode n) {
        blockFinished[n.id] = true;
    }

    public abstract double calculateThreshold(double oldThresh, LNode blockRoot, LNode currentNode);

    public abstract void postProcess();

    protected LNode getOther(final LEdge edge, final LNode n) {
        LNode src = edge.getSource().getNode();
        if (src == n) {
            return edge.getTarget().getNode();
        }
        LNode tgt = edge.getTarget().getNode();
        if (tgt == n) {
            return src;
        }
        throw new IllegalArgumentException("Node " + n + " is neither source nor target of edge " + edge);
    }

    public static class NullThresholdStrategy extends ThresholdStrategy {
        @Override
        public double calculateThreshold(final double oldThresh, final LNode blockRoot,
                final LNode currentNode) {
            return bal.vdir == VDirection.UP ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        }

        @Override
        public void postProcess() {
        }
    }

    public static class SimpleThresholdStrategy extends ThresholdStrategy {

        @Override
        public double calculateThreshold(final double oldThresh,
                final LNode blockRoot, final LNode currentNode) {
            boolean isRoot = (blockRoot == currentNode);
            boolean isLast = (bal.align[currentNode.id] == blockRoot);
            if (!(isRoot || isLast)) {
                return oldThresh;
            }

            double t = oldThresh;
            if (isRoot) {
                t = getBound(blockRoot, true);
            }
            if (Double.isInfinite(t) && isLast) {
                t = getBound(currentNode, false);
            }
            return t;
        }

        private Postprocessable pickEdge(final Postprocessable pp) {
            final LNode freeNode = pp.free;
            final int freeRootId = bal.root[freeNode.id].id;
            if (bal.su[freeRootId]) {
                pp.hasEdges = false;
                pp.edge = null;
                return pp;
            }

            final boolean wantIncoming = pp.isRoot
                    ? (bal.hdir == HDirection.RIGHT)
                    : (bal.hdir == HDirection.LEFT);
            final boolean onlyDummies = bal.od[freeRootId];
            final List<LPort> ports = freeNode.getPorts();

            boolean hasEdges = false;
            for (int p = 0, pn = ports.size(); p < pn; p++) {
                LPort port = ports.get(p);
                List<LEdge> edges = wantIncoming ? port.getIncomingEdges() : port.getOutgoingEdges();
                for (int i = 0, en = edges.size(); i < en; i++) {
                    LEdge e = edges.get(i);
                    if (!onlyDummies && e.isInLayerEdge()) {
                        continue;
                    }
                    hasEdges = true;
                    LNode other = getOther(e, freeNode);
                    if (blockFinished[bal.root[other.id].id]) {
                        pp.hasEdges = true;
                        pp.edge = e;
                        return pp;
                    }
                }
            }

            pp.hasEdges = hasEdges;
            pp.edge = null;
            return pp;
        }

        private double getBound(final LNode blockNode, final boolean isRoot) {
            double invalid = bal.vdir == VDirection.UP
                    ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;

            final Postprocessable pick = pickEdge(new Postprocessable(blockNode, isRoot));
            if (pick.edge == null && pick.hasEdges) {
                postProcessablesQueue.addLast(pick);
                return invalid;
            } else if (pick.edge != null) {
                LPort left = pick.edge.getSource();
                LPort right = pick.edge.getTarget();

                LPort rootPort;
                LPort otherPort;
                if (isRoot) {
                    rootPort = (bal.hdir == HDirection.RIGHT) ? right : left;
                    otherPort = (bal.hdir == HDirection.RIGHT) ? left : right;
                } else {
                    rootPort = (bal.hdir == HDirection.LEFT) ? right : left;
                    otherPort = (bal.hdir == HDirection.LEFT) ? left : right;
                }

                LNode otherRoot = bal.root[otherPort.getNode().id];
                double threshold = bal.y[otherRoot.id]
                        + bal.innerShift[otherPort.getNode().id]
                        + otherPort.getPosition().y
                        + otherPort.getAnchor().y
                        - bal.innerShift[rootPort.getNode().id]
                        - rootPort.getPosition().y
                        - rootPort.getAnchor().y;

                bal.su[bal.root[left.getNode().id].id] = true;
                bal.su[bal.root[right.getNode().id].id] = true;
                return threshold;
            }
            return invalid;
        }

        @Override
        public void postProcess() {
            while (!postProcessablesQueue.isEmpty()) {
                Postprocessable pp = postProcessablesQueue.pollFirst();
                Postprocessable pick = pickEdge(pp);
                if (pick.edge == null) {
                    continue;
                }
                LEdge edge = pick.edge;
                boolean onlyDummies = bal.od[bal.root[pp.free.id].id];
                if (!onlyDummies && edge.isInLayerEdge()) {
                    continue;
                }
                if (!process(pp)) {
                    postProcessablesStack.push(pp);
                }
            }

            while (!postProcessablesStack.isEmpty()) {
                process(postProcessablesStack.pop());
            }
        }

        private boolean process(final Postprocessable pp) {
            LEdge edge = pp.edge;
            LPort fix;
            LPort block;
            if (edge.getSource().getNode() == pp.free) {
                fix = edge.getTarget();
                block = edge.getSource();
            } else {
                fix = edge.getSource();
                block = edge.getTarget();
            }

            double delta = bal.calculateDelta(fix, block);
            if (delta > 0 && delta < THRESHOLD) {
                double availableSpace = bal.checkSpaceAbove(block.getNode(), delta, ni);
                bal.shiftBlock(block.getNode(), -availableSpace);
                return availableSpace > 0;
            } else if (delta < 0 && -delta < THRESHOLD) {
                double availableSpace = bal.checkSpaceBelow(block.getNode(), -delta, ni);
                bal.shiftBlock(block.getNode(), availableSpace);
                return availableSpace > 0;
            }
            return false;
        }
    }

    private static final class Postprocessable {
        final LNode free;
        final boolean isRoot;
        boolean hasEdges;
        LEdge edge;

        Postprocessable(final LNode free, final boolean isRoot) {
            this.free = free;
            this.isRoot = isRoot;
        }
    }
}
