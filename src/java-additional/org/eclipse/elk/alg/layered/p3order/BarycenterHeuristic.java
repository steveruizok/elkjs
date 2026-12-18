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
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import org.eclipse.elk.alg.layered.graph.LEdge;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LNode.NodeType;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.alg.layered.options.InternalProperties;
import org.eclipse.elk.alg.layered.options.LayeredOptions;
import org.eclipse.elk.alg.layered.options.PortType;

/**
 * Allocation-optimized BarycenterHeuristic:
 * - Eliminates LPort.getPredecessorPorts()/getSuccessorPorts() Guava Iterables.transform allocations
 * - Eliminates ListIterator allocations in fillInUnknownBarycenters
 * - Reuses a single scratch layer ArrayList across sweeps
 * - Pre-caches forceNodeModelOrder graph property
 */
public class BarycenterHeuristic implements ICrossingMinimizationHeuristic {

    protected float[] portRanks;
    protected final Random random;
    protected ForsterConstraintResolver constraintResolver;
    protected BarycenterState[][] barycenterState;
    protected final AbstractBarycenterPortDistributor portDistributor;
    private final ArrayList<LNode> scratchLayer = new ArrayList<LNode>();
    private boolean forceModelOrderCached = false;
    private boolean forceModelOrderValue = false;
    /** Noise amplitude added to barycenter weights (0.0f for exact deterministic polish, 0.07f default). */
    public float randomAmount = RANDOM_AMOUNT;

    public BarycenterHeuristic(final ForsterConstraintResolver constraintResolver, final Random random,
            final AbstractBarycenterPortDistributor portDistributor, final LNode[][] graph) {
        this.constraintResolver = constraintResolver;
        this.random = random;
        this.portDistributor = portDistributor;
        if (graph.length > 0 && graph[0].length > 0) {
            forceModelOrderValue = graph[0][0].getGraph()
                    .getProperty(LayeredOptions.CROSSING_MINIMIZATION_FORCE_NODE_MODEL_ORDER);
            forceModelOrderCached = true;
        }
    }

    public void minimizeCrossings(final List<LNode> layer, final boolean preOrdered,
            final boolean randomize, final boolean forward) {

        if (randomize) {
            randomizeBarycenters(layer);
        } else {
            calculateBarycenters(layer, forward);
            fillInUnknownBarycenters(layer, preOrdered);
        }

        if (layer.size() > 1) {
            boolean forceModelOrder = forceModelOrderCached
                    ? forceModelOrderValue
                    : layer.get(0).getGraph().getProperty(LayeredOptions.CROSSING_MINIMIZATION_FORCE_NODE_MODEL_ORDER);
            if (forceModelOrder) {
                ModelOrderBarycenterHeuristic.insertionSort(layer, barycenterStateComparator,
                        (ModelOrderBarycenterHeuristic) this);
            } else {
                Collections.sort(layer, barycenterStateComparator);
            }

            constraintResolver.processConstraints(layer);
        }
    }

    protected void randomizeBarycenters(final List<LNode> nodes) {
        for (int i = 0, n = nodes.size(); i < n; i++) {
            BarycenterState s = stateOf(nodes.get(i));
            double r = random.nextDouble();
            s.barycenter = r;
            s.summedWeight = r;
            s.degree = 1;
        }
    }

    protected void fillInUnknownBarycenters(final List<LNode> nodes, final boolean preOrdered) {
        final int n = nodes.size();
        if (preOrdered) {
            double lastValue = -1;
            for (int i = 0; i < n; i++) {
                BarycenterState s = stateOf(nodes.get(i));
                Double value = s.barycenter;
                if (value == null) {
                    double nextValue = lastValue + 1;
                    for (int j = i + 1; j < n; j++) {
                        Double x = stateOf(nodes.get(j)).barycenter;
                        if (x != null) {
                            nextValue = x.doubleValue();
                            break;
                        }
                    }
                    double mid = (lastValue + nextValue) * 0.5;
                    s.barycenter = mid;
                    s.summedWeight = mid;
                    s.degree = 1;
                    lastValue = mid;
                } else {
                    lastValue = value.doubleValue();
                }
            }
        } else {
            double maxBary = 0;
            boolean anyNull = false;
            for (int i = 0; i < n; i++) {
                Double b = stateOf(nodes.get(i)).barycenter;
                if (b != null) {
                    double bv = b.doubleValue();
                    if (bv > maxBary) {
                        maxBary = bv;
                    }
                } else {
                    anyNull = true;
                }
            }
            if (anyNull) {
                maxBary += 2;
                for (int i = 0; i < n; i++) {
                    BarycenterState s = stateOf(nodes.get(i));
                    if (s.barycenter == null) {
                        double value = random.nextFloat() * maxBary - 1;
                        s.barycenter = value;
                        s.summedWeight = value;
                        s.degree = 1;
                    }
                }
            }
        }
    }

    protected void calculateBarycenters(final List<LNode> nodes, final boolean forward) {
        final int n = nodes.size();
        for (int i = 0; i < n; i++) {
            stateOf(nodes.get(i)).visited = false;
        }
        for (int i = 0; i < n; i++) {
            calculateBarycenter(nodes.get(i), forward);
        }
    }

    private static final float RANDOM_AMOUNT = 0.07f;

    private void calculateBarycenter(final LNode node, final boolean forward) {
        final BarycenterState nodeState = stateOf(node);
        if (nodeState.visited) {
            return;
        }
        nodeState.visited = true;

        int degree = 0;
        double summedWeight = 0.0;
        nodeState.barycenter = null;

        final Layer nodeLayer = node.getLayer();
        final List<LPort> ports = node.getPorts();
        final float[] pRanks = this.portRanks;

        for (int pIdx = 0, pLen = ports.size(); pIdx < pLen; pIdx++) {
            final LPort freePort = ports.get(pIdx);
            if (forward) {
                final List<LEdge> inEdges = freePort.getIncomingEdges();
                for (int eIdx = 0, eLen = inEdges.size(); eIdx < eLen; eIdx++) {
                    final LPort fixedPort = inEdges.get(eIdx).getSource();
                    final LNode fixedNode = fixedPort.getNode();
                    if (fixedNode.getLayer() == nodeLayer) {
                        if (fixedNode != node) {
                            calculateBarycenter(fixedNode, true);
                            BarycenterState fs = stateOf(fixedNode);
                            degree += fs.degree;
                            summedWeight += fs.summedWeight;
                        }
                    } else {
                        summedWeight += pRanks[fixedPort.id];
                        degree++;
                    }
                }
            } else {
                final List<LEdge> outEdges = freePort.getOutgoingEdges();
                for (int eIdx = 0, eLen = outEdges.size(); eIdx < eLen; eIdx++) {
                    final LPort fixedPort = outEdges.get(eIdx).getTarget();
                    final LNode fixedNode = fixedPort.getNode();
                    if (fixedNode.getLayer() == nodeLayer) {
                        if (fixedNode != node) {
                            calculateBarycenter(fixedNode, false);
                            BarycenterState fs = stateOf(fixedNode);
                            degree += fs.degree;
                            summedWeight += fs.summedWeight;
                        }
                    } else {
                        summedWeight += pRanks[fixedPort.id];
                        degree++;
                    }
                }
            }
        }

        if (node.hasProperty(InternalProperties.BARYCENTER_ASSOCIATES)) {
            List<LNode> barycenterAssociates = node.getProperty(InternalProperties.BARYCENTER_ASSOCIATES);
            if (barycenterAssociates != null) {
                for (int i = 0, aLen = barycenterAssociates.size(); i < aLen; i++) {
                    LNode associate = barycenterAssociates.get(i);
                    if (nodeLayer == associate.getLayer()) {
                        calculateBarycenter(associate, forward);
                        BarycenterState as = stateOf(associate);
                        degree += as.degree;
                        summedWeight += as.summedWeight;
                    }
                }
            }
        }

        if (degree > 0) {
            if (randomAmount != 0.0f) {
                summedWeight += random.nextFloat() * randomAmount - randomAmount * 0.5f;
            }
            nodeState.degree = degree;
            nodeState.summedWeight = summedWeight;
            nodeState.barycenter = summedWeight / degree;
        } else {
            nodeState.degree = 0;
            nodeState.summedWeight = 0.0;
        }
    }

    protected BarycenterState stateOf(final LNode node) {
        return barycenterState[node.getLayer().id][node.id];
    }

    public static final class BarycenterState {
        public LNode node;
        public double summedWeight;
        public int degree;
        public Double barycenter;
        public boolean visited;

        public BarycenterState(final LNode node) {
            this.node = node;
        }

        @Override
        public String toString() {
            return "BarycenterState [node=" + node + ", summedWeight=" + summedWeight + ", degree=" + degree
                    + ", barycenter=" + barycenter + ", visited=" + visited + "]";
        }
    }

    protected Comparator<LNode> barycenterStateComparator = (n1, n2) -> {
        BarycenterState s1 = stateOf(n1);
        BarycenterState s2 = stateOf(n2);
        if (s1.barycenter != null && s2.barycenter != null) {
            return Double.compare(s1.barycenter.doubleValue(), s2.barycenter.doubleValue());
        } else if (s1.barycenter != null) {
            return -1;
        } else if (s2.barycenter != null) {
            return 1;
        }
        return 0;
    };

    @Override
    public boolean minimizeCrossings(final LNode[][] order, final int freeLayerIndex,
            final boolean forwardSweep, final boolean isFirstSweep) {
        if (!isFirstLayer(order, freeLayerIndex, forwardSweep)) {
            LNode[] fixedLayer = order[freeLayerIndex - (forwardSweep ? 1 : -1)];
            portDistributor.calculatePortRanks(fixedLayer, forwardSweep ? PortType.OUTPUT : PortType.INPUT);
        }

        final LNode[] targetLayer = order[freeLayerIndex];
        final int len = targetLayer.length;
        LNode firstNodeInLayer = targetLayer[0];
        boolean preOrdered = !isFirstSweep || firstNodeInLayer.getType() == NodeType.EXTERNAL_PORT;

        scratchLayer.clear();
        scratchLayer.ensureCapacity(len);
        for (int i = 0; i < len; i++) {
            scratchLayer.add(targetLayer[i]);
        }

        minimizeCrossings(scratchLayer, preOrdered, false, forwardSweep);

        for (int i = 0; i < len; i++) {
            targetLayer[i] = scratchLayer.get(i);
        }

        return false;
    }

    @Override
    public boolean setFirstLayerOrder(final LNode[][] order, final boolean isForwardSweep) {
        int startIndex = isForwardSweep ? 0 : Math.max(0, order.length - 1);
        final LNode[] targetLayer = order[startIndex];
        final int len = targetLayer.length;

        scratchLayer.clear();
        scratchLayer.ensureCapacity(len);
        for (int i = 0; i < len; i++) {
            scratchLayer.add(targetLayer[i]);
        }

        minimizeCrossings(scratchLayer, false, true, isForwardSweep);

        for (int i = 0; i < len; i++) {
            targetLayer[i] = scratchLayer.get(i);
        }

        return false;
    }

    private boolean isFirstLayer(final LNode[][] nodeOrder, final int currentIndex,
            final boolean forwardSweep) {
        return currentIndex == (forwardSweep ? 0 : Math.max(0, nodeOrder.length - 1));
    }

    @Override
    public boolean alwaysImproves() {
        return false;
    }

    @Override
    public boolean isDeterministic() {
        return false;
    }

    @Override
    public void initAfterTraversal() {
        barycenterState = constraintResolver.getBarycenterStates();
        portRanks = portDistributor.getPortRanks();
    }

    @Override
    public void initAtLayerLevel(final int l, final LNode[][] nodeOrder) {
        nodeOrder[l][0].getLayer().id = l;
    }
}
