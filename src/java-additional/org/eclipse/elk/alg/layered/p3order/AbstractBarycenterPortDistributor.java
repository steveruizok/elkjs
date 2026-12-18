/*******************************************************************************
 * Copyright (c) 2010, 2025 Kiel University and others.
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
package org.eclipse.elk.alg.layered.p3order;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.elk.alg.layered.graph.LEdge;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LNode.NodeType;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.alg.layered.options.InternalProperties;
import org.eclipse.elk.alg.layered.options.LayeredOptions;
import org.eclipse.elk.alg.layered.options.PortType;
import org.eclipse.elk.alg.layered.p3order.counting.IInitializable;
import org.eclipse.elk.core.options.PortSide;

/**
 * Allocation-free port rank calculator & sweep port distributor.
 *
 * Eliminates Guava Iterables.filter allocations on every node/sweep and short-circuits
 * port distribution completely when a node has at most 1 port on each active side.
 */
public abstract class AbstractBarycenterPortDistributor implements ISweepPortDistributor, IInitializable {

    private float[] portRanks;
    private float minBarycenter;
    private float maxBarycenter;
    private final int[][] nodePositions;
    private float[] portBarycenter;
    private final List<LPort> inLayerPorts;
    private int nPorts;

    public AbstractBarycenterPortDistributor(final int numLayers) {
        inLayerPorts = new ArrayList<LPort>();
        nodePositions = new int[numLayers][];
    }

    public float[] getPortRanks() {
        return portRanks;
    }

    @Override
    public boolean distributePortsWhileSweeping(final LNode[][] nodeOrder,
            final int currentIndex,
            final boolean isForwardSweep) {

        updateNodePositions(nodeOrder, currentIndex);
        final LNode[] freeLayer = nodeOrder[currentIndex];
        final PortSide side = isForwardSweep ? PortSide.WEST : PortSide.EAST;
        if (isForwardSweep ? (currentIndex != 0) : (currentIndex != nodeOrder.length - 1)) {
            final LNode[] fixedLayer = nodeOrder[isForwardSweep ? currentIndex - 1 : currentIndex + 1];
            calculatePortRanks(fixedLayer, isForwardSweep ? PortType.OUTPUT : PortType.INPUT);
            for (int i = 0, n = freeLayer.length; i < n; i++) {
                distributePorts(freeLayer[i], side);
            }

            calculatePortRanks(freeLayer, isForwardSweep ? PortType.INPUT : PortType.OUTPUT);
            final PortSide opposedSide = side.opposed();
            for (int i = 0, n = fixedLayer.length; i < n; i++) {
                LNode node = fixedLayer[i];
                if (node.getNestedGraph() == null) {
                    distributePorts(node, opposedSide);
                }
            }
        } else {
            for (int i = 0, n = freeLayer.length; i < n; i++) {
                distributePorts(freeLayer[i], side);
            }
        }
        return false;
    }

    public final void calculatePortRanks(final LNode[] layer, final PortType portType) {
        float consumedRank = 0;
        for (int nodeIx = 0, n = layer.length; nodeIx < n; nodeIx++) {
            consumedRank += calculatePortRanks(layer[nodeIx], consumedRank, portType);
        }
    }

    protected abstract float calculatePortRanks(LNode node, float rankSum, PortType type);

    // -------------------------------------------------------------------------
    // Port Distribution
    // -------------------------------------------------------------------------

    private void distributePorts(final LNode node, final PortSide side) {
        final List<LPort> ports = node.getPorts();
        final int n = ports.size();
        if (n <= 1 || node.getType() == NodeType.LONG_EDGE) {
            return;
        }

        // Count ports on active sides & verify if side order is already monotonic.
        // If no active side (side, SOUTH, NORTH) has >= 2 ports and sides are already sorted,
        // port sorting cannot change the list order at all!
        int sideCount = 0;
        int southCount = 0;
        int northCount = 0;
        boolean sidesSorted = true;
        int prevOrd = -1;
        for (int i = 0; i < n; i++) {
            PortSide ps = ports.get(i).getSide();
            int ord = ps.ordinal();
            if (ord < prevOrd) {
                sidesSorted = false;
            }
            prevOrd = ord;
            if (ps == side) {
                sideCount++;
            } else if (ps == PortSide.SOUTH) {
                southCount++;
            } else if (ps == PortSide.NORTH) {
                northCount++;
            }
        }

        if (sideCount <= 1 && southCount <= 1 && northCount <= 1 && sidesSorted) {
            return;
        }

        if (node.getProperty(LayeredOptions.PORT_CONSTRAINTS).isOrderFixed()) {
            return;
        }

        if (sideCount > 0) {
            distributePortsOnSide(node, ports, side);
        }
        if (southCount > 0) {
            distributePortsOnSide(node, ports, PortSide.SOUTH);
        }
        if (northCount > 0) {
            distributePortsOnSide(node, ports, PortSide.NORTH);
        }

        sortPortsInPlace(ports);
    }

    private void distributePortsOnSide(final LNode node, final List<LPort> allPorts, final PortSide targetSide) {
        inLayerPorts.clear();
        minBarycenter = 0.0f;
        maxBarycenter = 0.0f;

        final Layer nodeLayer = node.getLayer();
        final float absurdlyLargeFloat = 2 * nodeLayer.getNodes().size() + 1;
        final boolean northSouthSide = (targetSide == PortSide.NORTH || targetSide == PortSide.SOUTH);
        final float[] pRanks = this.portRanks;
        final float[] pBary = this.portBarycenter;

        PortIteration:
        for (int i = 0, n = allPorts.size(); i < n; i++) {
            final LPort port = allPorts.get(i);
            if (port.getSide() != targetSide) {
                continue;
            }

            float sum = 0.0f;
            if (northSouthSide) {
                LNode portDummy = port.getProperty(InternalProperties.PORT_DUMMY);
                if (portDummy == null) {
                    continue;
                }
                sum += dealWithNorthSouthPorts(absurdlyLargeFloat, port, portDummy);
            } else {
                final List<LEdge> outEdges = port.getOutgoingEdges();
                for (int e = 0, en = outEdges.size(); e < en; e++) {
                    LPort connectedPort = outEdges.get(e).getTarget();
                    if (connectedPort.getNode().getLayer() == nodeLayer) {
                        inLayerPorts.add(port);
                        continue PortIteration;
                    } else {
                        sum += pRanks[connectedPort.id];
                    }
                }
                final List<LEdge> inEdges = port.getIncomingEdges();
                for (int e = 0, en = inEdges.size(); e < en; e++) {
                    LPort connectedPort = inEdges.get(e).getSource();
                    if (connectedPort.getNode().getLayer() == nodeLayer) {
                        inLayerPorts.add(port);
                        continue PortIteration;
                    } else {
                        sum -= pRanks[connectedPort.id];
                    }
                }
            }

            final int deg = port.getDegree();
            if (deg > 0) {
                float val = sum / deg;
                pBary[port.id] = val;
                if (val < minBarycenter) minBarycenter = val;
                if (val > maxBarycenter) maxBarycenter = val;
            } else if (northSouthSide) {
                pBary[port.id] = sum;
            }
        }

        if (!inLayerPorts.isEmpty()) {
            calculateInLayerPortsBarycenterValues(node);
        }
    }

    private void calculateInLayerPortsBarycenterValues(final LNode node) {
        final Layer nodeLayer = node.getLayer();
        final int nodeIndexInLayer = positionOf(node) + 1;
        final int layerSize = nodeLayer.getNodes().size() + 1;

        for (int pIdx = 0, pLen = inLayerPorts.size(); pIdx < pLen; pIdx++) {
            final LPort inLayerPort = inLayerPorts.get(pIdx);
            int sum = 0;
            int inLayerConnections = 0;

            final List<LEdge> inEdges = inLayerPort.getIncomingEdges();
            for (int e = 0, en = inEdges.size(); e < en; e++) {
                LNode otherNode = inEdges.get(e).getSource().getNode();
                if (otherNode.getLayer() == nodeLayer) {
                    sum += positionOf(otherNode) + 1;
                    inLayerConnections++;
                }
            }
            final List<LEdge> outEdges = inLayerPort.getOutgoingEdges();
            for (int e = 0, en = outEdges.size(); e < en; e++) {
                LNode otherNode = outEdges.get(e).getTarget().getNode();
                if (otherNode.getLayer() == nodeLayer) {
                    sum += positionOf(otherNode) + 1;
                    inLayerConnections++;
                }
            }

            float barycenter = (float) sum / inLayerConnections;
            PortSide portSide = inLayerPort.getSide();
            if (portSide == PortSide.EAST) {
                if (barycenter < nodeIndexInLayer) {
                    portBarycenter[inLayerPort.id] = minBarycenter - barycenter;
                } else {
                    portBarycenter[inLayerPort.id] = maxBarycenter + (layerSize - barycenter);
                }
            } else if (portSide == PortSide.WEST) {
                if (barycenter < nodeIndexInLayer) {
                    portBarycenter[inLayerPort.id] = maxBarycenter + barycenter;
                } else {
                    portBarycenter[inLayerPort.id] = minBarycenter - (layerSize - barycenter);
                }
            }
        }
    }

    private float dealWithNorthSouthPorts(final float absurdlyLargeFloat, final LPort port,
            final LNode portDummy) {
        boolean input = false;
        boolean output = false;
        final List<LPort> dummyPorts = portDummy.getPorts();
        for (int i = 0, n = dummyPorts.size(); i < n; i++) {
            LPort portDummyPort = dummyPorts.get(i);
            if (portDummyPort.getProperty(InternalProperties.ORIGIN) == port) {
                if (!portDummyPort.getOutgoingEdges().isEmpty()) {
                    output = true;
                } else if (!portDummyPort.getIncomingEdges().isEmpty()) {
                    input = true;
                }
            }
        }
        if (input && (input ^ output)) {
            return port.getSide() == PortSide.NORTH
                    ? -positionOf(portDummy)
                    : absurdlyLargeFloat - positionOf(portDummy);
        } else if (output && (input ^ output)) {
            return positionOf(portDummy) + 1.0f;
        } else if (input && output) {
            return port.getSide() == PortSide.NORTH ? 0.0f : absurdlyLargeFloat / 2f;
        }
        return 0.0f;
    }

    private int positionOf(final LNode node) {
        return nodePositions[node.getLayer().id][node.id];
    }

    private void updateNodePositions(final LNode[][] nodeOrder, final int currentIndex) {
        final LNode[] layer = nodeOrder[currentIndex];
        for (int i = 0, n = layer.length; i < n; i++) {
            LNode node = layer[i];
            nodePositions[node.getLayer().id][node.id] = i;
        }
    }

    private int comparePorts(final LPort port1, final LPort port2) {
        PortSide side1 = port1.getSide();
        PortSide side2 = port2.getSide();
        if (side1 != side2) {
            return side1.ordinal() - side2.ordinal();
        }
        float b1 = portBarycenter[port1.id];
        float b2 = portBarycenter[port2.id];
        if (b1 == 0 && b2 == 0) {
            return 0;
        } else if (b1 == 0) {
            return -1;
        } else if (b2 == 0) {
            return 1;
        }
        return Float.compare(b1, b2);
    }

    /** Stable in-place insertion sort for small port lists, falling back to List.sort for high-degree nodes. */
    private void sortPortsInPlace(final List<LPort> ports) {
        final int n = ports.size();
        if (n <= 24) {
            for (int i = 1; i < n; i++) {
                LPort cur = ports.get(i);
                int j = i - 1;
                while (j >= 0 && comparePorts(ports.get(j), cur) > 0) {
                    ports.set(j + 1, ports.get(j));
                    j--;
                }
                ports.set(j + 1, cur);
            }
        } else {
            ports.sort(this::comparePorts);
        }
    }

    @Override
    public void initAtLayerLevel(final int l, final LNode[][] nodeOrder) {
        nodePositions[l] = new int[nodeOrder[l].length];
    }

    @Override
    public void initAtNodeLevel(final int l, final int n, final LNode[][] nodeOrder) {
        LNode node = nodeOrder[l][n];
        node.id = n;
        nodePositions[l][n] = n;
    }

    @Override
    public void initAtPortLevel(final int l, final int n, final int p, final LNode[][] nodeOrder) {
        nodeOrder[l][n].getPorts().get(p).id = nPorts++;
    }

    @Override
    public void initAfterTraversal() {
        portRanks = new float[nPorts];
        portBarycenter = new float[nPorts];
    }
}
