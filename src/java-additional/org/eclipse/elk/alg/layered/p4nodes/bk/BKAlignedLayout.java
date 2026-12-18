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

import java.util.Arrays;
import java.util.List;

import org.eclipse.elk.alg.layered.graph.LGraph;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.alg.layered.options.InternalProperties;
import org.eclipse.elk.alg.layered.options.Spacings;

/**
 * Unboxed primitive-array BKAlignedLayout (eliminates Double[] and Boolean[] boxing across 4 BK passes).
 */
public final class BKAlignedLayout {

    LNode[] root;
    double[] blockSize;
    LNode[] align;
    double[] innerShift;
    LNode[] sink;
    double[] shift;
    double[] y;
    boolean[] hasY;
    VDirection vdir;
    HDirection hdir;
    boolean[] su;
    boolean[] od;

    LGraph layeredGraph;
    Spacings spacings;

    public BKAlignedLayout(final LGraph layeredGraph, final int nodeCount,
            final VDirection vdir, final HDirection hdir) {
        this.layeredGraph = layeredGraph;
        this.spacings = layeredGraph.getProperty(InternalProperties.SPACINGS);

        root = new LNode[nodeCount];
        blockSize = new double[nodeCount];
        align = new LNode[nodeCount];
        innerShift = new double[nodeCount];
        sink = new LNode[nodeCount];
        shift = new double[nodeCount];
        y = new double[nodeCount];
        hasY = new boolean[nodeCount];
        su = new boolean[nodeCount];
        od = new boolean[nodeCount];
        Arrays.fill(od, true);
        this.vdir = vdir;
        this.hdir = hdir;
    }

    public void cleanup() {
        root = null;
        blockSize = null;
        align = null;
        innerShift = null;
        sink = null;
        shift = null;
        y = null;
        hasY = null;
        su = null;
        od = null;
    }

    public double layoutSize() {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        final List<Layer> layers = layeredGraph.getLayers();
        for (int l = 0, ln = layers.size(); l < ln; l++) {
            final List<LNode> nodes = layers.get(l).getNodes();
            for (int i = 0, nn = nodes.size(); i < nn; i++) {
                LNode n = nodes.get(i);
                double yMin = y[n.id];
                double yMax = yMin + blockSize[root[n.id].id];
                if (yMin < min) min = yMin;
                if (yMax > max) max = yMax;
            }
        }
        return max - min;
    }

    public double calculateDelta(final LPort src, final LPort tgt) {
        double srcPos = y[src.getNode().id] + innerShift[src.getNode().id]
                + src.getPosition().y + src.getAnchor().y;
        double tgtPos = y[tgt.getNode().id] + innerShift[tgt.getNode().id]
                + tgt.getPosition().y + tgt.getAnchor().y;
        return tgtPos - srcPos;
    }

    public void shiftBlock(final LNode rootNode, final double delta) {
        LNode current = rootNode;
        do {
            y[current.id] += delta;
            current = align[current.id];
        } while (current != rootNode);
    }

    public double checkSpaceAbove(final LNode blockRoot, final double delta, final NeighborhoodInformation ni) {
        double availableSpace = delta;
        final LNode rootNode = blockRoot;
        LNode current = rootNode;
        do {
            current = align[current.id];
            double minYCurrent = getMinY(current);
            LNode neighbor = getUpperNeighbor(current, ni);
            if (neighbor != null) {
                double maxYNeighbor = getMaxY(neighbor);
                double space = minYCurrent - (maxYNeighbor + spacings.getVerticalSpacing(current, neighbor));
                if (space < availableSpace) {
                    availableSpace = space;
                }
            }
        } while (rootNode != current);
        return availableSpace;
    }

    public double checkSpaceBelow(final LNode blockRoot, final double delta, final NeighborhoodInformation ni) {
        double availableSpace = delta;
        final LNode rootNode = blockRoot;
        LNode current = rootNode;
        do {
            current = align[current.id];
            double maxYCurrent = getMaxY(current);
            LNode neighbor = getLowerNeighbor(current, ni);
            if (neighbor != null) {
                double minYNeighbor = getMinY(neighbor);
                double space = minYNeighbor - (maxYCurrent + spacings.getVerticalSpacing(current, neighbor));
                if (space < availableSpace) {
                    availableSpace = space;
                }
            }
        } while (rootNode != current);
        return availableSpace;
    }

    public double getMinY(final LNode n) {
        return y[root[n.id].id] + innerShift[n.id] - n.getMargin().top;
    }

    public double getMaxY(final LNode n) {
        return y[root[n.id].id] + innerShift[n.id] + n.getSize().y + n.getMargin().bottom;
    }

    private LNode getLowerNeighbor(final LNode n, final NeighborhoodInformation ni) {
        List<LNode> nodes = n.getLayer().getNodes();
        int layerIndex = ni.nodeIndex[n.id];
        if (layerIndex < nodes.size() - 1) {
            return nodes.get(layerIndex + 1);
        }
        return null;
    }

    private LNode getUpperNeighbor(final LNode n, final NeighborhoodInformation ni) {
        int layerIndex = ni.nodeIndex[n.id];
        if (layerIndex > 0) {
            return n.getLayer().getNodes().get(layerIndex - 1);
        }
        return null;
    }

    @Override
    public String toString() {
        String result = "";
        if (hdir == HDirection.RIGHT) {
            result += "RIGHT";
        } else if (hdir == HDirection.LEFT) {
            result += "LEFT";
        }
        if (vdir == VDirection.DOWN) {
            result += "DOWN";
        } else if (vdir == VDirection.UP) {
            result += "UP";
        } else {
            result += "BALANCED";
        }
        return result;
    }

    public enum VDirection {
        DOWN,
        UP;
    }

    public enum HDirection {
        RIGHT,
        LEFT;
    }
}
