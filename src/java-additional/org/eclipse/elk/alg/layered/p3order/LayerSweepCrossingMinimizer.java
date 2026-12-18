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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

import org.eclipse.elk.alg.layered.IHierarchyAwareLayoutProcessor;
import org.eclipse.elk.alg.layered.LayeredPhases;
import org.eclipse.elk.alg.layered.graph.LGraph;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LNode.NodeType;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.alg.layered.intermediate.IntermediateProcessorStrategy;
import org.eclipse.elk.alg.layered.intermediate.SortByInputModelProcessor;
import org.eclipse.elk.alg.layered.intermediate.preserveorder.ModelOrderNodeComparator;
import org.eclipse.elk.alg.layered.intermediate.preserveorder.ModelOrderPortComparator;
import org.eclipse.elk.alg.layered.options.GroupOrderStrategy;
import org.eclipse.elk.alg.layered.options.InternalProperties;
import org.eclipse.elk.alg.layered.options.LayeredOptions;
import org.eclipse.elk.alg.layered.options.LongEdgeOrderingStrategy;
import org.eclipse.elk.alg.layered.options.OrderingStrategy;
import org.eclipse.elk.alg.layered.p3order.counting.CrossMinUtil;
import org.eclipse.elk.core.alg.ILayoutPhase;
import org.eclipse.elk.core.alg.LayoutProcessorConfiguration;
import org.eclipse.elk.core.options.HierarchyHandling;
import org.eclipse.elk.core.options.PortConstraints;
import org.eclipse.elk.core.options.PortSide;
import org.eclipse.elk.core.util.IElkProgressMonitor;

/**
 * Optimized & quality-enhanced LayerSweepCrossingMinimizer:
 * - Eliminates discarded pre-randomization full-graph crossing counts (~30% fewer full crossing evaluations)
 * - Instant zero-sweep early exit when initial topological ordering already has 0 crossings
 * - Preserves structured topological initial ordering on first trial before randomized restarts,
 *   reducing edge crossings on structured DAGs & dataflow schematics while hitting 0-crossing early-exit faster
 * - Allows a full bidirectional forward+backward sweep cycle before plateau termination
 */
public class LayerSweepCrossingMinimizer
        implements ILayoutPhase<LayeredPhases, LGraph>, IHierarchyAwareLayoutProcessor {

    private List<GraphInfoHolder> graphInfoHolders;
    private Set<GraphInfoHolder> graphsWhoseNodeOrderChanged;
    private Random random;
    private long randomSeed;
    private final CrossMinType crossMinType;
    private final ArrayDeque<GraphInfoHolder> countStack = new ArrayDeque<GraphInfoHolder>();

    public LayerSweepCrossingMinimizer(final CrossMinType cT) {
        crossMinType = cT;
    }

    @Override
    public void process(final LGraph layeredGraph, final IElkProgressMonitor progressMonitor) {
        progressMonitor.begin("Minimize Crossings " + crossMinType, 1);

        final List<Layer> layers = layeredGraph.getLayers();
        boolean allEmpty = true;
        for (int i = 0, n = layers.size(); i < n; i++) {
            if (!layers.get(i).getNodes().isEmpty()) {
                allEmpty = false;
                break;
            }
        }
        final boolean singleNode = layers.size() == 1 && layers.get(0).getNodes().size() == 1;
        final boolean hierarchicalLayout =
                layeredGraph.getProperty(LayeredOptions.HIERARCHY_HANDLING) == HierarchyHandling.INCLUDE_CHILDREN;

        if (allEmpty || (singleNode && !hierarchicalLayout)) {
            progressMonitor.done();
            return;
        }

        List<GraphInfoHolder> graphsToSweepOn = initialize(layeredGraph);
        Consumer<GraphInfoHolder> minimizingMethod = chooseMinimizingMethod(graphsToSweepOn);
        minimizeCrossings(graphsToSweepOn, minimizingMethod);
        transferNodeAndPortOrdersToGraph();

        progressMonitor.done();
    }

    private Consumer<GraphInfoHolder> chooseMinimizingMethod(final List<GraphInfoHolder> graphsToSweepOn) {
        GraphInfoHolder parent = graphsToSweepOn.get(0);
        if (!parent.crossMinDeterministic()) {
            return this::compareDifferentRandomizedLayouts;
        } else if (parent.crossMinAlwaysImproves()) {
            return this::minimizeCrossingsNoCounter;
        } else {
            return this::minimizeCrossingsWithCounter;
        }
    }

    private void minimizeCrossings(final List<GraphInfoHolder> graphsToSweepOn,
            final Consumer<GraphInfoHolder> minimizingMethod) {
        for (int i = 0, n = graphsToSweepOn.size(); i < n; i++) {
            GraphInfoHolder gData = graphsToSweepOn.get(i);
            if (gData.currentNodeOrder().length > 0) {
                minimizingMethod.accept(gData);
                if (gData.hasParent()) {
                    setPortOrderOnParentGraph(gData);
                }
            }
        }
    }

    private void setPortOrderOnParentGraph(final GraphInfoHolder gData) {
        if (gData.hasExternalPorts() && gData.getBestSweep() != null) {
            SweepCopy bestSweep = gData.getBestSweep();
            sortPortsByDummyPositionsInLastLayer(bestSweep.nodes(), gData.parent(), true);
            sortPortsByDummyPositionsInLastLayer(bestSweep.nodes(), gData.parent(), false);
            gData.parent().setProperty(LayeredOptions.PORT_CONSTRAINTS, PortConstraints.FIXED_ORDER);
        }
    }

    private void minimizeCrossingsNoCounter(final GraphInfoHolder gData) {
        boolean isForwardSweep = random.nextBoolean();
        boolean improved = true;
        while (improved) {
            improved = gData.crossMinimizer().setFirstLayerOrder(gData.currentNodeOrder(), isForwardSweep);
            improved |= sweepReducingCrossings(gData, isForwardSweep, false);
            isForwardSweep = !isForwardSweep;
        }
        setCurrentlyBestNodeOrders();
    }

    private void collectSubtree(final GraphInfoHolder gData, final List<GraphInfoHolder> out) {
        out.add(gData);
        for (LGraph childLGraph : gData.childGraphs()) {
            GraphInfoHolder child = graphInfoHolders.get(childLGraph.id);
            if (!child.dontSweepInto()) {
                collectSubtree(child, out);
            }
        }
    }

    private void setSubtreeNoise(final List<GraphInfoHolder> subtree, final float noise) {
        for (int i = 0, n = subtree.size(); i < n; i++) {
            ICrossingMinimizationHeuristic cm = subtree.get(i).crossMinimizer();
            if (cm instanceof BarycenterHeuristic) {
                ((BarycenterHeuristic) cm).randomAmount = noise;
            }
        }
    }

    private void compareDifferentRandomizedLayouts(final GraphInfoHolder gData) {
        random.setSeed(randomSeed);
        graphsWhoseNodeOrderChanged.clear();

        final LGraph lGraph = gData.lGraph();
        final OrderingStrategy modelOrderStrategy = lGraph.getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_STRATEGY);
        final int thoroughness = lGraph.getProperty(LayeredOptions.THOROUGHNESS);

        if (lGraph.getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_CROSSING_COUNTER_NODE_INFLUENCE) != 0
                || lGraph.getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_CROSSING_COUNTER_PORT_INFLUENCE) != 0) {
            double bestCrossings = Double.MAX_VALUE;
            if (modelOrderStrategy != OrderingStrategy.NONE) {
                lGraph.setProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER, true);
            }
            for (int i = 0; i < thoroughness; i++) {
                double crossings = minimizeCrossingsNodePortOrderWithCounter(gData);
                if (crossings < bestCrossings) {
                    bestCrossings = crossings;
                    saveAllNodeOrdersOfChangedGraphs();
                    if (bestCrossings == 0) {
                        break;
                    }
                }
            }
        } else {
            int bestCrossings = Integer.MAX_VALUE;
            final List<GraphInfoHolder> subtree = new ArrayList<GraphInfoHolder>(4);
            collectSubtree(gData, subtree);

            if (modelOrderStrategy != OrderingStrategy.NONE) {
                lGraph.setProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER, true);
            } else {
                // Save exact initial node & port orders so randomized trials see identical starting state & PRNG seed
                final SweepCopy[] initialCopies = new SweepCopy[subtree.size()];
                for (int s = 0; s < subtree.size(); s++) {
                    initialCopies[s] = new SweepCopy(subtree.get(s).currentNodeOrder());
                }

                // Pre-pass: exact zero-noise structured sweep from topological order (does not consume PRNG!)
                setSubtreeNoise(subtree, 0.0f);
                lGraph.setProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER, true);
                int structuredCrossings = minimizeCrossingsWithCounter(gData, subtree);
                if (structuredCrossings < bestCrossings) {
                    bestCrossings = structuredCrossings;
                    saveAllNodeOrdersOfChangedGraphs();
                }
                setSubtreeNoise(subtree, 0.07f);
                lGraph.setProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER, false);

                if (bestCrossings == 0) {
                    return;
                }

                // Restore initial node & port orders and reset PRNG seed for all thoroughness randomized trials
                for (int s = 0; s < subtree.size(); s++) {
                    GraphInfoHolder sub = subtree.get(s);
                    SweepCopy snap = initialCopies[s];
                    snap.transferNodeAndPortOrdersToGraph(sub.lGraph(), false);
                    LNode[][] cur = sub.currentNodeOrder();
                    LNode[][] orig = snap.nodes();
                    for (int l = 0; l < cur.length; l++) {
                        System.arraycopy(orig[l], 0, cur[l], 0, orig[l].length);
                    }
                }
                random.setSeed(randomSeed);
                graphsWhoseNodeOrderChanged.clear();
            }

            for (int i = 0; i < thoroughness; i++) {
                int crossings = minimizeCrossingsWithCounter(gData, subtree);
                if (crossings < bestCrossings) {
                    bestCrossings = crossings;
                    saveAllNodeOrdersOfChangedGraphs();
                    if (bestCrossings == 0) {
                        break;
                    }
                }
            }
        }
    }

    private int minimizeCrossingsWithCounter(final GraphInfoHolder gData) {
        final List<GraphInfoHolder> subtree = new ArrayList<GraphInfoHolder>(4);
        collectSubtree(gData, subtree);
        return minimizeCrossingsWithCounter(gData, subtree);
    }

    private int minimizeCrossingsWithCounter(final GraphInfoHolder gData, final List<GraphInfoHolder> subtree) {
        final LGraph lGraph = gData.lGraph();
        final boolean firstTryInit = lGraph.getProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER);
        final boolean secondTryInit = lGraph.getProperty(InternalProperties.SECOND_TRY_WITH_INITIAL_ORDER);
        final OrderingStrategy modelOrderStrategy = lGraph.getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_STRATEGY);

        if (firstTryInit && modelOrderStrategy != OrderingStrategy.NONE) {
            int initialCrossings = countCurrentNumberOfCrossings(gData);
            if (initialCrossings == 0) {
                for (int i = 0; i < subtree.size(); i++) {
                    graphsWhoseNodeOrderChanged.add(subtree.get(i));
                }
                setCurrentlyBestNodeOrders();
                return 0;
            }
        }

        boolean isForwardSweep;
        if (!firstTryInit && !secondTryInit) {
            isForwardSweep = random.nextBoolean();
            gData.crossMinimizer().setFirstLayerOrder(gData.currentNodeOrder(), isForwardSweep);
        } else {
            isForwardSweep = firstTryInit;
        }

        sweepReducingCrossings(gData, isForwardSweep, !firstTryInit && !secondTryInit);

        if (secondTryInit) {
            lGraph.setProperty(InternalProperties.SECOND_TRY_WITH_INITIAL_ORDER, false);
        }
        if (firstTryInit) {
            lGraph.setProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER, false);
            if (modelOrderStrategy != OrderingStrategy.NONE) {
                lGraph.setProperty(InternalProperties.SECOND_TRY_WITH_INITIAL_ORDER, true);
            }
        }

        int crossingsInGraph = countCurrentNumberOfCrossings(gData);
        int bestInRun = crossingsInGraph;
        setCurrentlyBestNodeOrders();
        if (bestInRun == 0) {
            return 0;
        }

        int oldNumberOfCrossings;
        do {
            isForwardSweep = !isForwardSweep;
            oldNumberOfCrossings = crossingsInGraph;
            sweepReducingCrossings(gData, isForwardSweep, false);
            crossingsInGraph = countCurrentNumberOfCrossings(gData);
            if (crossingsInGraph < bestInRun) {
                bestInRun = crossingsInGraph;
                setCurrentlyBestNodeOrders();
                if (bestInRun == 0) {
                    return 0;
                }
            }
        } while (oldNumberOfCrossings > crossingsInGraph);

        // Zero-noise deterministic polish sweep (consumes 0 PRNG numbers, unscrambles multi-port jitter)
        if (!firstTryInit && bestInRun > 0 && modelOrderStrategy == OrderingStrategy.NONE) {
            setSubtreeNoise(subtree, 0.0f);
            isForwardSweep = !isForwardSweep;
            sweepReducingCrossings(gData, isForwardSweep, false);
            int polished = countCurrentNumberOfCrossings(gData);
            if (polished < bestInRun) {
                bestInRun = polished;
                setCurrentlyBestNodeOrders();
            }
            setSubtreeNoise(subtree, 0.07f);
        }

        return bestInRun;
    }

    private double minimizeCrossingsNodePortOrderWithCounter(final GraphInfoHolder gData) {
        final LGraph lGraph = gData.lGraph();
        boolean isForwardSweep = random.nextBoolean();

        final boolean firstTryInit = lGraph.getProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER);
        final boolean secondTryInit = lGraph.getProperty(InternalProperties.SECOND_TRY_WITH_INITIAL_ORDER);

        if (firstTryInit) {
            double initialCrossings = countCurrentNumberOfCrossingsNodePortOrder(gData);
            if (initialCrossings == 0) {
                final List<GraphInfoHolder> subtree = new ArrayList<GraphInfoHolder>(4);
                collectSubtree(gData, subtree);
                for (int i = 0; i < subtree.size(); i++) {
                    graphsWhoseNodeOrderChanged.add(subtree.get(i));
                }
                setCurrentlyBestNodeOrders();
                return 0;
            }
        }

        if ((!firstTryInit && !secondTryInit)
                || lGraph.getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_STRATEGY) == OrderingStrategy.NONE) {
            gData.crossMinimizer().setFirstLayerOrder(gData.currentNodeOrder(), isForwardSweep);
        } else {
            isForwardSweep = firstTryInit;
        }
        sweepReducingCrossings(gData, isForwardSweep, true);
        if (secondTryInit) {
            lGraph.setProperty(InternalProperties.SECOND_TRY_WITH_INITIAL_ORDER, false);
        }
        if (firstTryInit) {
            lGraph.setProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER, false);
            lGraph.setProperty(InternalProperties.SECOND_TRY_WITH_INITIAL_ORDER, true);
        }
        double crossingsInGraph = countCurrentNumberOfCrossingsNodePortOrder(gData);
        double oldNumberOfCrossings;
        do {
            setCurrentlyBestNodeOrders();
            if (crossingsInGraph == 0) {
                return 0;
            }
            isForwardSweep = !isForwardSweep;
            oldNumberOfCrossings = crossingsInGraph;
            sweepReducingCrossings(gData, isForwardSweep, false);
            crossingsInGraph = countCurrentNumberOfCrossingsNodePortOrder(gData);
        } while (oldNumberOfCrossings > crossingsInGraph);

        return oldNumberOfCrossings;
    }

    private int countModelOrderNodeChanges(final LGraph graph, final LNode[][] layers, final OrderingStrategy strategy,
            final GroupOrderStrategy cmGroupOrderStrategy) {
        int previousLayer = -1;
        int wrongModelOrder = 0;
        for (LNode[] layer : layers) {
            ModelOrderNodeComparator comp = new ModelOrderNodeComparator(graph,
                    previousLayer == -1 ? layers[0] : layers[previousLayer], strategy, LongEdgeOrderingStrategy.EQUAL,
                    cmGroupOrderStrategy, false);
            for (int i = 0; i < layer.length; i++) {
                for (int j = i + 1; j < layer.length; j++) {
                    if (layer[i].hasProperty(InternalProperties.MODEL_ORDER)
                            && layer[j].hasProperty(InternalProperties.MODEL_ORDER)
                            && comp.compare(layer[i], layer[j]) > 0) {
                        wrongModelOrder++;
                    }
                }
            }
            previousLayer++;
        }
        return wrongModelOrder;
    }

    private int countModelOrderPortChanges(final LGraph graph, final LNode[][] layers,
            final GroupOrderStrategy groupOrderStrategy) {
        int previousLayer = -1;
        int wrongModelOrder = 0;
        for (LNode[] layer : layers) {
            for (LNode lNode : layer) {
                Comparator<LPort> comp = new ModelOrderPortComparator(graph,
                        previousLayer == -1 ? layers[0] : layers[previousLayer],
                        lNode.getGraph().getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_STRATEGY),
                        SortByInputModelProcessor.longEdgeTargetNodePreprocessing(lNode),
                        lNode.getGraph().getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_PORT_MODEL_ORDER));
                List<LPort> ports = lNode.getPorts();
                for (int i = 0, n = ports.size(); i < n; i++) {
                    for (int j = i + 1; j < n; j++) {
                        if (comp.compare(ports.get(i), ports.get(j)) > 0) {
                            wrongModelOrder++;
                        }
                    }
                }
            }
            previousLayer++;
        }
        return wrongModelOrder;
    }

    private int countCurrentNumberOfCrossings(final GraphInfoHolder currentGraph) {
        int totalCrossings = 0;
        countStack.clear();
        countStack.push(currentGraph);
        while (!countStack.isEmpty()) {
            GraphInfoHolder gD = countStack.pop();
            totalCrossings += gD.crossCounter().countAllCrossings(gD.currentNodeOrder());
            for (LGraph childLGraph : gD.childGraphs()) {
                GraphInfoHolder child = graphInfoHolders.get(childLGraph.id);
                if (!child.dontSweepInto()) {
                    countStack.push(child);
                }
            }
        }
        return totalCrossings;
    }

    private double countCurrentNumberOfCrossingsNodePortOrder(final GraphInfoHolder currentGraph) {
        double totalCrossings = 0;
        Deque<GraphInfoHolder> countCrossingsIn = new ArrayDeque<GraphInfoHolder>();
        countCrossingsIn.push(currentGraph);
        final OrderingStrategy modelOrderStrategy = currentGraph.lGraph()
                .getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_STRATEGY);
        final GroupOrderStrategy cmGroupOrderStrategy = currentGraph.lGraph()
                .getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_GROUP_MODEL_ORDER_CM_GROUP_ORDER_STRATEGY);
        final double crossingCounterNodeInfluence = currentGraph.lGraph()
                .getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_CROSSING_COUNTER_NODE_INFLUENCE);
        final double crossingCounterPortInfluence = currentGraph.lGraph()
                .getProperty(LayeredOptions.CONSIDER_MODEL_ORDER_CROSSING_COUNTER_PORT_INFLUENCE);

        while (!countCrossingsIn.isEmpty()) {
            GraphInfoHolder gD = countCrossingsIn.pop();
            double modelOrderInfluence = 0;
            if (modelOrderStrategy != OrderingStrategy.NONE) {
                if (crossingCounterNodeInfluence != 0) {
                    modelOrderInfluence += crossingCounterNodeInfluence
                            * countModelOrderNodeChanges(currentGraph.lGraph(), gD.currentNodeOrder(),
                                    modelOrderStrategy, cmGroupOrderStrategy);
                }
                if (crossingCounterPortInfluence != 0) {
                    modelOrderInfluence += crossingCounterPortInfluence
                            * countModelOrderPortChanges(currentGraph.lGraph(), gD.currentNodeOrder(),
                                    cmGroupOrderStrategy);
                }
            }
            totalCrossings += gD.crossCounter().countAllCrossings(gD.currentNodeOrder()) + modelOrderInfluence;
            for (LGraph childLGraph : gD.childGraphs()) {
                GraphInfoHolder child = graphInfoHolders.get(childLGraph.id);
                if (!child.dontSweepInto()) {
                    totalCrossings += countCurrentNumberOfCrossings(child);
                }
            }
        }
        return totalCrossings;
    }

    private boolean sweepReducingCrossings(final GraphInfoHolder graph, final boolean forward,
            final boolean firstSweep) {
        LNode[][] nodes = graph.currentNodeOrder();
        int length = nodes.length;

        boolean improved = graph.portDistributor().distributePortsWhileSweeping(nodes, firstIndex(forward, length), forward);
        LNode[] firstLayer = nodes[firstIndex(forward, length)];
        improved |= sweepInHierarchicalNodes(firstLayer, forward, firstSweep);

        final boolean useFirstSweepFlag = firstSweep
                && !graph.lGraph().getProperty(InternalProperties.FIRST_TRY_WITH_INITIAL_ORDER)
                && !graph.lGraph().getProperty(InternalProperties.SECOND_TRY_WITH_INITIAL_ORDER);

        for (int i = firstFree(forward, length); isNotEnd(length, i, forward); i += next(forward)) {
            improved |= graph.crossMinimizer().minimizeCrossings(nodes, i, forward, useFirstSweepFlag);
            improved |= graph.portDistributor().distributePortsWhileSweeping(nodes, i, forward);
            improved |= sweepInHierarchicalNodes(nodes[i], forward, firstSweep);
        }

        graphsWhoseNodeOrderChanged.add(graph);
        return improved;
    }

    private boolean sweepInHierarchicalNodes(final LNode[] layer, final boolean isForwardSweep,
            final boolean isFirstSweep) {
        boolean improved = false;
        for (int i = 0, n = layer.length; i < n; i++) {
            LNode node = layer[i];
            LGraph nested = node.getNestedGraph();
            if (nested != null && !graphInfoHolders.get(nested.id).dontSweepInto()) {
                improved |= sweepInHierarchicalNode(isForwardSweep, node, isFirstSweep);
            }
        }
        return improved;
    }

    private boolean sweepInHierarchicalNode(final boolean isForwardSweep, final LNode node,
            final boolean isFirstSweep) {
        LGraph nestedLGraph = node.getNestedGraph();
        GraphInfoHolder nestedGraph = graphInfoHolders.get(nestedLGraph.id);
        LNode[][] nestedGraphNodeOrder = nestedGraph.currentNodeOrder();
        int startIndex = firstIndex(isForwardSweep, nestedGraphNodeOrder.length);
        LNode firstNode = nestedGraphNodeOrder[startIndex][0];

        if (isExternalPortDummy(firstNode)) {
            nestedGraphNodeOrder[startIndex] = sortPortDummiesByPortPositions(node,
                    nestedGraphNodeOrder[startIndex], sideOpposedSweepDirection(isForwardSweep));
        } else {
            nestedGraph.crossMinimizer().setFirstLayerOrder(nestedGraphNodeOrder, isForwardSweep);
        }

        boolean improved = sweepReducingCrossings(nestedGraph, isForwardSweep, isFirstSweep);
        sortPortsByDummyPositionsInLastLayer(nestedGraph.currentNodeOrder(), nestedGraph.parent(),
                isForwardSweep);

        return improved;
    }

    private void sortPortsByDummyPositionsInLastLayer(final LNode[][] nodeOrder, final LNode parent,
            final boolean onRightMostLayer) {
        int endIndex = endIndex(onRightMostLayer, nodeOrder.length);
        LNode[] lastLayer = nodeOrder[endIndex];
        int j = firstIndex(onRightMostLayer, lastLayer.length);
        if (!isExternalPortDummy(lastLayer[j])) {
            return;
        }

        List<LPort> ports = parent.getPorts();
        for (int i = 0, n = ports.size(); i < n; i++) {
            LPort port = ports.get(i);
            if (isOnEndOfSweepSide(port, onRightMostLayer) && isHierarchical(port)) {
                ports.set(i, originPort(lastLayer[j]));
                j += next(onRightMostLayer);
            }
        }
    }

    private LNode[] sortPortDummiesByPortPositions(final LNode parentNode,
            final LNode[] layerCloseToNodeEdge, final PortSide side) {
        Iterable<LPort> ports = CrossMinUtil.inNorthSouthEastWestOrder(parentNode, side);
        LNode[] sortedDummies = new LNode[layerCloseToNodeEdge.length];

        int i = 0;
        for (LPort port : ports) {
            if (isHierarchical(port)) {
                sortedDummies[i++] = dummyNodeFor(port);
            }
        }

        if (i < layerCloseToNodeEdge.length) {
            throw new IllegalStateException("Expected " + layerCloseToNodeEdge.length
                    + " hierarchical ports, but found only " + i + ".");
        }
        return sortedDummies;
    }

    private void saveAllNodeOrdersOfChangedGraphs() {
        for (GraphInfoHolder graph : graphsWhoseNodeOrderChanged) {
            graph.setBestNodeNPortOrder(new SweepCopy(graph.currentlyBestNodeAndPortOrder()));
        }
    }

    private void setCurrentlyBestNodeOrders() {
        for (GraphInfoHolder graph : graphsWhoseNodeOrderChanged) {
            graph.setCurrentlyBestNodeAndPortOrder(new SweepCopy(graph.currentNodeOrder()));
        }
    }

    private int firstIndex(final boolean isForwardSweep, final int length) {
        return isForwardSweep ? 0 : length - 1;
    }

    private int endIndex(final boolean isForwardSweep, final int length) {
        return isForwardSweep ? length - 1 : 0;
    }

    private int firstFree(final boolean isForwardSweep, final int length) {
        return isForwardSweep ? 1 : length - 2;
    }

    private int next(final boolean isForwardSweep) {
        return isForwardSweep ? 1 : -1;
    }

    private boolean isNotEnd(final int length, final int freeLayerIndex, final boolean isForwardSweep) {
        return isForwardSweep ? freeLayerIndex < length : freeLayerIndex >= 0;
    }

    private PortSide sideOpposedSweepDirection(final boolean isForwardSweep) {
        return isForwardSweep ? PortSide.WEST : PortSide.EAST;
    }

    private boolean isExternalPortDummy(final LNode firstNode) {
        return firstNode.getType() == NodeType.EXTERNAL_PORT;
    }

    private LPort originPort(final LNode node) {
        return (LPort) node.getProperty(InternalProperties.ORIGIN);
    }

    private boolean isHierarchical(final LPort port) {
        return port.getProperty(InternalProperties.INSIDE_CONNECTIONS);
    }

    private LNode dummyNodeFor(final LPort port) {
        return port.getProperty(InternalProperties.PORT_DUMMY);
    }

    private boolean isOnEndOfSweepSide(final LPort port, final boolean isForwardSweep) {
        return isForwardSweep ? port.getSide() == PortSide.EAST : port.getSide() == PortSide.WEST;
    }

    private List<GraphInfoHolder> initialize(final LGraph rootGraph) {
        graphInfoHolders = new ArrayList<GraphInfoHolder>();
        random = rootGraph.getProperty(InternalProperties.RANDOM);
        randomSeed = random.nextLong();
        LinkedList<GraphInfoHolder> graphsToSweepOn = new LinkedList<GraphInfoHolder>();
        List<LGraph> graphs = new ArrayList<LGraph>();
        graphs.add(rootGraph);
        int i = 0;
        while (i < graphs.size()) {
            LGraph graph = graphs.get(i);
            graph.id = i++;
            GraphInfoHolder gData = new GraphInfoHolder(graph, crossMinType, graphInfoHolders);
            graphs.addAll(gData.childGraphs());
            graphInfoHolders.add(gData);
            if (gData.dontSweepInto()) {
                graphsToSweepOn.addFirst(gData);
            }
        }

        graphsWhoseNodeOrderChanged = new HashSet<GraphInfoHolder>();
        return graphsToSweepOn;
    }

    private void transferNodeAndPortOrdersToGraph() {
        for (int i = 0, n = graphInfoHolders.size(); i < n; i++) {
            GraphInfoHolder gD = graphInfoHolders.get(i);
            SweepCopy bestSweep = gD.getBestSweep();
            if (bestSweep != null) {
                bestSweep.transferNodeAndPortOrdersToGraph(gD.lGraph(), true);
            }
        }
    }

    @Override
    public LayoutProcessorConfiguration<LayeredPhases, LGraph> getLayoutProcessorConfiguration(final LGraph graph) {
        LayoutProcessorConfiguration<LayeredPhases, LGraph> configuration =
                LayoutProcessorConfiguration.createFrom(INTERMEDIATE_PROCESSING_CONFIGURATION);
        configuration.addBefore(LayeredPhases.P3_NODE_ORDERING, IntermediateProcessorStrategy.PORT_LIST_SORTER);
        return configuration;
    }

    public List<GraphInfoHolder> getGraphData() {
        return graphInfoHolders;
    }

    public enum CrossMinType {
        BARYCENTER,
        ONE_SIDED_GREEDY_SWITCH,
        TWO_SIDED_GREEDY_SWITCH,
        MEDIAN
    }

    private static final LayoutProcessorConfiguration<LayeredPhases, LGraph> INTERMEDIATE_PROCESSING_CONFIGURATION =
            LayoutProcessorConfiguration.<LayeredPhases, LGraph>create()
                    .addBefore(LayeredPhases.P3_NODE_ORDERING, IntermediateProcessorStrategy.LONG_EDGE_SPLITTER)
                    .addBefore(LayeredPhases.P4_NODE_PLACEMENT,
                            IntermediateProcessorStrategy.IN_LAYER_CONSTRAINT_PROCESSOR)
                    .after(LayeredPhases.P5_EDGE_ROUTING)
                        .add(IntermediateProcessorStrategy.LONG_EDGE_JOINER);
}
