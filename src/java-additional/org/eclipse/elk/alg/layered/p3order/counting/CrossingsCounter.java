/*******************************************************************************
 * Copyright (c) 2014, 2025 Kiel University and others.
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
package org.eclipse.elk.alg.layered.p3order.counting;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.elk.alg.layered.graph.LEdge;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LNode.NodeType;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.alg.layered.options.InternalProperties;
import org.eclipse.elk.core.options.PortSide;
import org.eclipse.elk.core.util.Pair;

/**
 * Zero-allocation crossings counter for between-layer, in-layer, and north-south port crossings.
 *
 * Eliminates per-sweep BinaryIndexedTree int[] allocations, ArrayList/subList/ReverseList wrappers,
 * CombineIter iterator allocations on LPort.getConnectedEdges(), ArrayDeque<Integer> autoboxing,
 * and TreeSet allocations during greedy port/node switch checks.
 */
public final class CrossingsCounter {
    private final int[] portPositions;
    private final BinaryIndexedTree indexTree;

    // Reusable primitive stack for edge end positions (replaces Deque<Integer>)
    private int[] endsStack;
    // Reusable port array buffer for counting passes
    private LPort[] portBuf;
    // Reusable dummy node stack for north/south port counting
    private LNode[] nodeStack = new LNode[32];
    // Reusable target port & degree buffers for north/south counting
    private LPort[] nsTargetPorts = new LPort[16];
    private int[] nsTargetDegrees = new int[16];

    // Epoch-stamped deduplication table for local port/node switch queries
    private final int[] seenStamp;
    private int seenEpoch = 0;
    private LPort[] localPorts = new LPort[32];

    private int[] nodeCardinalities = new int[32];

    public CrossingsCounter(final int[] portPositions) {
        this.portPositions = portPositions;
        int n = Math.max(16, portPositions.length);
        this.indexTree = new BinaryIndexedTree(n);
        this.endsStack = new int[Math.max(32, n * 2)];
        this.portBuf = new LPort[n + 16];
        this.seenStamp = new int[portPositions.length];
    }

    private void ensurePortBuf(final int minCap) {
        if (minCap > portBuf.length) {
            LPort[] next = new LPort[Math.max(minCap, portBuf.length * 2)];
            System.arraycopy(portBuf, 0, next, 0, portBuf.length);
            portBuf = next;
        }
    }

    private void pushEnd(final int pos, final int top) {
        if (top >= endsStack.length) {
            int[] next = new int[endsStack.length * 2];
            System.arraycopy(endsStack, 0, next, 0, endsStack.length);
            endsStack = next;
        }
        endsStack[top] = pos;
    }

    // -------------------------------------------------------------------------
    // PUBLIC API
    // -------------------------------------------------------------------------

    public int countCrossingsBetweenLayers(final LNode[] leftLayerNodes,
            final LNode[] rightLayerNodes) {
        int count = fillPositionsCounterClockwise(leftLayerNodes, rightLayerNodes);
        if (count <= 1) {
            return 0;
        }
        indexTree.reset(count);
        return countCrossingsOnPortBuf(portBuf, count);
    }

    public int countInLayerCrossingsOnSide(final LNode[] nodes, final PortSide side) {
        int count = fillPositionsSide(nodes, 0, side, true, true);
        if (count <= 1) {
            return 0;
        }
        indexTree.reset(count);
        return countInLayerCrossingsOnPortBuf(portBuf, count);
    }

    public int countNorthSouthPortCrossingsInLayer(final LNode[] layer) {
        int count = fillPositionsForNorthSouthCounting(layer);
        if (count <= 1) {
            return 0;
        }
        indexTree.reset(count);
        return countNorthSouthCrossingsOnPortBuf(portBuf, count);
    }

    public Pair<Integer, Integer> countCrossingsBetweenPortsInBothOrders(final LPort upperPort,
            final LPort lowerPort) {
        int count = collectConnectedPortsSorted(upperPort, lowerPort);
        int upperLowerCrossings = countCrossingsOnPortBuf(localPorts, count);
        indexTree.clear();
        switchPorts(upperPort, lowerPort);
        insertionSortByPosition(localPorts, count);
        int lowerUpperCrossings = countCrossingsOnPortBuf(localPorts, count);
        indexTree.clear();
        switchPorts(lowerPort, upperPort);
        return Pair.of(upperLowerCrossings, lowerUpperCrossings);
    }

    public Pair<Integer, Integer> countInLayerCrossingsBetweenNodesInBothOrders(final LNode upperNode,
            final LNode lowerNode, final PortSide side) {
        int count = collectConnectedInLayerPortsSorted(upperNode, lowerNode, side);
        int upperLowerCrossings = countInLayerCrossingsOnPortBuf(localPorts, count);
        switchNodes(upperNode, lowerNode, side);
        indexTree.clear();
        insertionSortByPosition(localPorts, count);
        int lowerUpperCrossings = countInLayerCrossingsOnPortBuf(localPorts, count);
        switchNodes(lowerNode, upperNode, side);
        indexTree.clear();
        return Pair.of(upperLowerCrossings, lowerUpperCrossings);
    }

    public void initForCountingBetween(final LNode[] leftLayerNodes, final LNode[] rightLayerNodes) {
        int count = fillPositionsCounterClockwise(leftLayerNodes, rightLayerNodes);
        indexTree.reset(count);
    }

    public List<LPort> initPortPositionsForInLayerCrossings(final LNode[] nodes, final PortSide side) {
        int count = fillPositionsSide(nodes, 0, side, true, true);
        indexTree.reset(count);
        List<LPort> ports = new ArrayList<LPort>(count);
        for (int i = 0; i < count; i++) {
            ports.add(portBuf[i]);
        }
        return ports;
    }

    public void switchPorts(final LPort topPort, final LPort bottomPort) {
        int topPortPos = portPositions[topPort.id];
        portPositions[topPort.id] = portPositions[bottomPort.id];
        portPositions[bottomPort.id] = topPortPos;
    }

    public void switchNodes(final LNode wasUpperNode, final LNode wasLowerNode, final PortSide side) {
        final int lowerCard = nodeCardinalities[wasLowerNode.id];
        final List<LPort> upperPorts = wasUpperNode.getPorts();
        for (int i = 0, n = upperPorts.size(); i < n; i++) {
            LPort port = upperPorts.get(i);
            if (port.getSide() == side) {
                portPositions[port.id] += lowerCard;
            }
        }

        final int upperCard = nodeCardinalities[wasUpperNode.id];
        final List<LPort> lowerPorts = wasLowerNode.getPorts();
        for (int i = 0, n = lowerPorts.size(); i < n; i++) {
            LPort port = lowerPorts.get(i);
            if (port.getSide() == side) {
                portPositions[port.id] -= upperCard;
            }
        }
    }

    // -------------------------------------------------------------------------
    // INTERNAL ZERO-ALLOCATION COUNTING KERNELS
    // -------------------------------------------------------------------------

    private int nextSeenEpoch() {
        int e = ++seenEpoch;
        if (e <= 0) {
            for (int i = 0; i < seenStamp.length; i++) {
                seenStamp[i] = 0;
            }
            e = seenEpoch = 1;
        }
        return e;
    }

    private int addUniqueLocalPort(final LPort port, int count, final int epoch) {
        final int pid = port.id;
        if (seenStamp[pid] == epoch) {
            return count;
        }
        seenStamp[pid] = epoch;
        if (count >= localPorts.length) {
            LPort[] next = new LPort[localPorts.length * 2];
            System.arraycopy(localPorts, 0, next, 0, localPorts.length);
            localPorts = next;
        }
        localPorts[count] = port;
        return count + 1;
    }

    private void insertionSortByPosition(final LPort[] arr, final int n) {
        final int[] pPos = this.portPositions;
        for (int i = 1; i < n; i++) {
            LPort cur = arr[i];
            int curPos = pPos[cur.id];
            int j = i - 1;
            while (j >= 0 && pPos[arr[j].id] > curPos) {
                arr[j + 1] = arr[j];
                j--;
            }
            arr[j + 1] = cur;
        }
    }

    private int collectConnectedInLayerPortsSorted(final LNode upperNode, final LNode lowerNode,
            final PortSide side) {
        final int epoch = nextSeenEpoch();
        int count = 0;
        for (int step = 0; step < 2; step++) {
            LNode node = (step == 0) ? upperNode : lowerNode;
            List<LPort> nodePorts = node.getPorts();
            for (int i = 0, n = nodePorts.size(); i < n; i++) {
                LPort port = nodePorts.get(i);
                if (port.getSide() != side) {
                    continue;
                }
                List<LEdge> inEdges = port.getIncomingEdges();
                for (int e = 0, en = inEdges.size(); e < en; e++) {
                    LEdge edge = inEdges.get(e);
                    if (!edge.isSelfLoop()) {
                        count = addUniqueLocalPort(port, count, epoch);
                        LPort other = edge.getSource();
                        if (other.getNode().getLayer() == node.getLayer()) {
                            count = addUniqueLocalPort(other, count, epoch);
                        }
                    }
                }
                List<LEdge> outEdges = port.getOutgoingEdges();
                for (int e = 0, en = outEdges.size(); e < en; e++) {
                    LEdge edge = outEdges.get(e);
                    if (!edge.isSelfLoop()) {
                        count = addUniqueLocalPort(port, count, epoch);
                        LPort other = edge.getTarget();
                        if (other.getNode().getLayer() == node.getLayer()) {
                            count = addUniqueLocalPort(other, count, epoch);
                        }
                    }
                }
            }
        }
        insertionSortByPosition(localPorts, count);
        return count;
    }

    private int collectConnectedPortsSorted(final LPort upperPort, final LPort lowerPort) {
        final int epoch = nextSeenEpoch();
        int count = 0;
        for (int step = 0; step < 2; step++) {
            LPort port = (step == 0) ? upperPort : lowerPort;
            count = addUniqueLocalPort(port, count, epoch);
            List<LEdge> inEdges = port.getIncomingEdges();
            for (int e = 0, en = inEdges.size(); e < en; e++) {
                LEdge edge = inEdges.get(e);
                LPort src = edge.getSource();
                if (src != edge.getTarget()) {
                    count = addUniqueLocalPort(src == port ? edge.getTarget() : src, count, epoch);
                }
            }
            List<LEdge> outEdges = port.getOutgoingEdges();
            for (int e = 0, en = outEdges.size(); e < en; e++) {
                LEdge edge = outEdges.get(e);
                LPort tgt = edge.getTarget();
                if (edge.getSource() != tgt) {
                    count = addUniqueLocalPort(tgt == port ? edge.getSource() : tgt, count, epoch);
                }
            }
        }
        insertionSortByPosition(localPorts, count);
        return count;
    }

    private int countCrossingsOnPortBuf(final LPort[] ports, final int count) {
        int crossings = 0;
        final int[] pPos = this.portPositions;
        final BinaryIndexedTree tree = this.indexTree;

        for (int i = 0; i < count; i++) {
            final LPort port = ports[i];
            final int portPos = pPos[port.id];
            tree.removeAll(portPos);

            int endsTop = 0;
            final List<LEdge> inEdges = port.getIncomingEdges();
            for (int e = 0, en = inEdges.size(); e < en; e++) {
                LEdge edge = inEdges.get(e);
                LPort other = (port == edge.getSource()) ? edge.getTarget() : edge.getSource();
                int endPos = pPos[other.id];
                if (endPos > portPos) {
                    crossings += tree.rank(endPos);
                    pushEnd(endPos, endsTop++);
                }
            }
            final List<LEdge> outEdges = port.getOutgoingEdges();
            for (int e = 0, en = outEdges.size(); e < en; e++) {
                LEdge edge = outEdges.get(e);
                LPort other = (port == edge.getSource()) ? edge.getTarget() : edge.getSource();
                int endPos = pPos[other.id];
                if (endPos > portPos) {
                    crossings += tree.rank(endPos);
                    pushEnd(endPos, endsTop++);
                }
            }

            final int[] stack = this.endsStack;
            while (endsTop > 0) {
                tree.add(stack[--endsTop]);
            }
        }
        return crossings;
    }

    private int countInLayerCrossingsOnPortBuf(final LPort[] ports, final int count) {
        int crossings = 0;
        final int[] pPos = this.portPositions;
        final BinaryIndexedTree tree = this.indexTree;

        for (int i = 0; i < count; i++) {
            final LPort port = ports[i];
            final int portPos = pPos[port.id];
            final Layer portLayer = port.getNode().getLayer();
            tree.removeAll(portPos);

            int numBetweenLayerEdges = 0;
            int endsTop = 0;

            final List<LEdge> inEdges = port.getIncomingEdges();
            for (int e = 0, en = inEdges.size(); e < en; e++) {
                LEdge edge = inEdges.get(e);
                LPort other = (port == edge.getSource()) ? edge.getTarget() : edge.getSource();
                if (other.getNode().getLayer() == portLayer) {
                    int endPos = pPos[other.id];
                    if (endPos > portPos) {
                        crossings += tree.rank(endPos);
                        pushEnd(endPos, endsTop++);
                    }
                } else {
                    numBetweenLayerEdges++;
                }
            }

            final List<LEdge> outEdges = port.getOutgoingEdges();
            for (int e = 0, en = outEdges.size(); e < en; e++) {
                LEdge edge = outEdges.get(e);
                LPort other = (port == edge.getSource()) ? edge.getTarget() : edge.getSource();
                if (other.getNode().getLayer() == portLayer) {
                    int endPos = pPos[other.id];
                    if (endPos > portPos) {
                        crossings += tree.rank(endPos);
                        pushEnd(endPos, endsTop++);
                    }
                } else {
                    numBetweenLayerEdges++;
                }
            }

            if (numBetweenLayerEdges > 0) {
                crossings += tree.size() * numBetweenLayerEdges;
            }

            final int[] stack = this.endsStack;
            while (endsTop > 0) {
                tree.add(stack[--endsTop]);
            }
        }
        return crossings;
    }

    private int countNorthSouthCrossingsOnPortBuf(final LPort[] ports, final int count) {
        int crossings = 0;
        final int[] pPos = this.portPositions;
        final BinaryIndexedTree tree = this.indexTree;

        for (int i = 0; i < count; i++) {
            final LPort port = ports[i];
            final int portPos = pPos[port.id];
            tree.removeAll(portPos);

            int tdCount = 0;
            final LNode owner = port.getNode();
            switch (owner.getType()) {
                case NORMAL: {
                    LNode dummy = port.getProperty(InternalProperties.PORT_DUMMY);
                    if (dummy != null) {
                        List<LPort> dPorts = dummy.getPorts();
                        int dn = dPorts.size();
                        if (dn > nsTargetPorts.length) {
                            nsTargetPorts = new LPort[dn * 2];
                            nsTargetDegrees = new int[dn * 2];
                        }
                        for (int k = 0; k < dn; k++) {
                            LPort dp = dPorts.get(k);
                            nsTargetPorts[tdCount] = dp;
                            nsTargetDegrees[tdCount] = dp.getDegree();
                            tdCount++;
                        }
                    }
                    break;
                }
                case LONG_EDGE: {
                    List<LPort> oPorts = owner.getPorts();
                    for (int k = 0, on = oPorts.size(); k < on; k++) {
                        LPort op = oPorts.get(k);
                        if (op != port) {
                            nsTargetPorts[0] = op;
                            nsTargetDegrees[0] = op.getDegree();
                            tdCount = 1;
                            break;
                        }
                    }
                    break;
                }
                case NORTH_SOUTH_PORT: {
                    LPort originPort = (LPort) port.getProperty(InternalProperties.ORIGIN);
                    if (originPort != null) {
                        nsTargetPorts[0] = originPort;
                        nsTargetDegrees[0] = port.getDegree();
                        tdCount = 1;
                    }
                    break;
                }
                default:
                    break;
            }

            int endsTop = 0;
            for (int k = 0; k < tdCount; k++) {
                int endPos = pPos[nsTargetPorts[k].id];
                if (endPos > portPos) {
                    crossings += tree.rank(endPos) * nsTargetDegrees[k];
                    pushEnd(endPos, endsTop++);
                }
            }

            final int[] stack = this.endsStack;
            while (endsTop > 0) {
                tree.add(stack[--endsTop]);
            }
        }
        return crossings;
    }

    private int fillPositionsSide(final LNode[] nodes, final int startNumPorts,
            final PortSide side, final boolean topDown, final boolean getCardinalities) {
        int numPorts = startNumPorts;
        if (getCardinalities) {
            if (nodes.length > nodeCardinalities.length) {
                nodeCardinalities = new int[Math.max(nodes.length, nodeCardinalities.length * 2)];
            }
        }

        // Clockwise port order in LNode.getPorts(): NORTH, EAST, SOUTH, WEST.
        // EAST topDown=true -> natural forward order; EAST topDown=false -> reverse order.
        // WEST topDown=true -> reverse order; WEST topDown=false -> natural forward order.
        final boolean forwardPortList = (side == PortSide.EAST) ? topDown : !topDown;
        final int[] pPos = this.portPositions;

        final int start = topDown ? 0 : nodes.length - 1;
        final int step = topDown ? 1 : -1;
        for (int i = start; topDown ? (i < nodes.length) : (i >= 0); i += step) {
            final LNode node = nodes[i];
            final List<LPort> nodePorts = node.getPorts();
            final int pLen = nodePorts.size();
            ensurePortBuf(numPorts + pLen);
            int card = 0;

            if (forwardPortList) {
                for (int k = 0; k < pLen; k++) {
                    LPort port = nodePorts.get(k);
                    if (port.getSide() == side) {
                        portBuf[numPorts] = port;
                        pPos[port.id] = numPorts++;
                        card++;
                    }
                }
            } else {
                for (int k = pLen - 1; k >= 0; k--) {
                    LPort port = nodePorts.get(k);
                    if (port.getSide() == side) {
                        portBuf[numPorts] = port;
                        pPos[port.id] = numPorts++;
                        card++;
                    }
                }
            }

            if (getCardinalities) {
                nodeCardinalities[node.id] = card;
            }
        }
        return numPorts;
    }

    private int fillPositionsCounterClockwise(final LNode[] leftLayerNodes,
            final LNode[] rightLayerNodes) {
        int count = fillPositionsSide(leftLayerNodes, 0, PortSide.EAST, true, false);
        return fillPositionsSide(rightLayerNodes, count, PortSide.WEST, false, false);
    }

    private static final PortSide INDEXING_SIDE = PortSide.WEST;
    private static final PortSide STACK_SIDE = PortSide.EAST;

    private void pushNodeStack(final LNode dummy, final int top) {
        if (top >= nodeStack.length) {
            LNode[] next = new LNode[nodeStack.length * 2];
            System.arraycopy(nodeStack, 0, next, 0, nodeStack.length);
            nodeStack = next;
        }
        nodeStack[top] = dummy;
    }

    private int drainNodeStack(int stackTop, final PortSide side, int index) {
        while (stackTop > 0) {
            LNode dummy = nodeStack[--stackTop];
            LPort p = firstPortOnSide(dummy, side);
            if (p != null) {
                ensurePortBuf(index + 1);
                portBuf[index] = p;
                portPositions[p.id] = index++;
            }
        }
        return index;
    }

    private static LPort firstPortOnSide(final LNode node, final PortSide side) {
        final List<LPort> ports = node.getPorts();
        for (int i = 0, n = ports.size(); i < n; i++) {
            LPort p = ports.get(i);
            if (p.getSide() == side) {
                return p;
            }
        }
        return null;
    }

    private int fillPositionsForNorthSouthCounting(final LNode[] nodes) {
        int stackTop = 0;
        LNode lastLayoutUnit = null;
        int index = 0;
        final int[] pPos = this.portPositions;

        for (int i = 0; i < nodes.length; ++i) {
            final LNode current = nodes[i];

            if (isLayoutUnitChanged(lastLayoutUnit, current) && stackTop > 0) {
                index = drainNodeStack(stackTop, STACK_SIDE, index);
                stackTop = 0;
            }
            if (current.hasProperty(InternalProperties.IN_LAYER_LAYOUT_UNIT)) {
                lastLayoutUnit = current.getProperty(InternalProperties.IN_LAYER_LAYOUT_UNIT);
            }

            switch (current.getType()) {
                case NORMAL: {
                    final List<LPort> cPorts = current.getPorts();
                    final int cn = cPorts.size();
                    ensurePortBuf(index + cn);
                    for (int k = 0; k < cn; k++) {
                        LPort p = cPorts.get(k);
                        if (p.getSide() == PortSide.NORTH && p.hasProperty(InternalProperties.PORT_DUMMY)) {
                            portBuf[index] = p;
                            pPos[p.id] = index++;
                        }
                    }

                    if (stackTop > 0) {
                        index = drainNodeStack(stackTop, STACK_SIDE, index);
                        stackTop = 0;
                    }

                    ensurePortBuf(index + cn);
                    for (int k = 0; k < cn; k++) {
                        LPort p = cPorts.get(k);
                        if (p.getSide() == PortSide.SOUTH && p.hasProperty(InternalProperties.PORT_DUMMY)) {
                            portBuf[index] = p;
                            pPos[p.id] = index++;
                        }
                    }
                    break;
                }
                case NORTH_SOUTH_PORT: {
                    LPort westP = firstPortOnSide(current, INDEXING_SIDE);
                    if (westP != null) {
                        ensurePortBuf(index + 1);
                        portBuf[index] = westP;
                        pPos[westP.id] = index++;
                    }
                    if (firstPortOnSide(current, STACK_SIDE) != null) {
                        pushNodeStack(current, stackTop++);
                    }
                    break;
                }
                case LONG_EDGE: {
                    final List<LPort> cPorts = current.getPorts();
                    final int cn = cPorts.size();
                    ensurePortBuf(index + cn);
                    for (int k = 0; k < cn; k++) {
                        LPort p = cPorts.get(k);
                        if (p.getSide() == PortSide.WEST) {
                            portBuf[index] = p;
                            pPos[p.id] = index++;
                        } else if (p.getSide() == PortSide.EAST) {
                            pushNodeStack(current, stackTop++);
                        }
                    }
                    break;
                }
                default:
                    break;
            }
        }

        if (stackTop > 0) {
            index = drainNodeStack(stackTop, STACK_SIDE, index);
        }
        return index;
    }

    private boolean isLayoutUnitChanged(final LNode lastUnit, final LNode node) {
        if (lastUnit == null || lastUnit == node || !node.hasProperty(InternalProperties.IN_LAYER_LAYOUT_UNIT)) {
            return false;
        }
        LNode unit = node.getProperty(InternalProperties.IN_LAYER_LAYOUT_UNIT);
        return lastUnit != unit;
    }
}
