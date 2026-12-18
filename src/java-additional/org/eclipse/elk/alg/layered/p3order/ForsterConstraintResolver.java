/*******************************************************************************
 * Copyright (c) 2016, 2025 Kiel University and others.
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
import java.util.ListIterator;

import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LNode.NodeType;
import org.eclipse.elk.alg.layered.options.InternalProperties;
import org.eclipse.elk.alg.layered.p3order.BarycenterHeuristic.BarycenterState;
import org.eclipse.elk.alg.layered.p3order.counting.IInitializable;
import org.eclipse.elk.core.util.Pair;

/**
 * High-performance ForsterConstraintResolver:
 * - Instant zero-allocation fast-exit on layers without active successor constraints or layout units
 * - Replaces Guava LinkedHashMultimap with direct indexed List<LNode>[][] array
 * - Replaces O(N^2) ArrayList.remove(0) queue and O(N^2) groups.indexOf() scans with O(1) cursor & index tracking
 */
public class ForsterConstraintResolver implements IInitializable {

    private boolean constraintsBetweenNonDummies = false;
    private final List<LNode>[][] layoutUnitsByNode;
    private final boolean[] layerHasLayoutUnits;
    private final BarycenterState[][] barycenterStates;
    private final ConstraintGroup[][] constraintGroups;
    private final ArrayList<ConstraintGroup> reusableGroups = new ArrayList<ConstraintGroup>();
    private final ArrayList<ConstraintGroup> reusableActive = new ArrayList<ConstraintGroup>();

    @SuppressWarnings("unchecked")
    public ForsterConstraintResolver(final LNode[][] currentNodeOrder) {
        if (currentNodeOrder.length > 0 && currentNodeOrder[0].length > 0) {
            constraintsBetweenNonDummies = currentNodeOrder[0][0].getGraph()
                    .getProperty(InternalProperties.IN_LAYER_SUCCESSOR_CONSTRAINTS_BETWEEN_NON_DUMMIES);
        }
        barycenterStates = new BarycenterState[currentNodeOrder.length][];
        constraintGroups = new ConstraintGroup[currentNodeOrder.length][];
        layoutUnitsByNode = new List[currentNodeOrder.length][];
        layerHasLayoutUnits = new boolean[currentNodeOrder.length];
    }

    @Override
    @SuppressWarnings("unchecked")
    public void initAtLayerLevel(final int l, final LNode[][] nodeOrder) {
        int len = nodeOrder[l].length;
        barycenterStates[l] = new BarycenterState[len];
        constraintGroups[l] = new ConstraintGroup[len];
        layoutUnitsByNode[l] = new List[len];
    }

    @Override
    public void initAtNodeLevel(final int l, final int n, final LNode[][] nodeOrder) {
        initAtNodeLevel(nodeOrder[l][n], true);
    }

    private void initAtNodeLevel(final LNode node, final boolean fullInit) {
        int layerIndex = node.getLayer().id;
        int nodeIndex = node.id;

        constraintGroups[layerIndex][nodeIndex] = new ConstraintGroup(node);

        if (fullInit) {
            barycenterStates[layerIndex][nodeIndex] = new BarycenterState(node);

            if (node.hasProperty(InternalProperties.IN_LAYER_LAYOUT_UNIT)) {
                LNode layoutUnit = node.getProperty(InternalProperties.IN_LAYER_LAYOUT_UNIT);
                if (layoutUnit != null) {
                    int unitLayer = layoutUnit.getLayer().id;
                    int unitId = layoutUnit.id;
                    List<LNode> unitMembers = layoutUnitsByNode[unitLayer][unitId];
                    if (unitMembers == null) {
                        unitMembers = new ArrayList<LNode>(4);
                        layoutUnitsByNode[unitLayer][unitId] = unitMembers;
                    }
                    unitMembers.add(node);
                    layerHasLayoutUnits[layerIndex] = true;
                }
            }
        }
    }

    public BarycenterState[][] getBarycenterStates() {
        return barycenterStates;
    }

    public void processConstraints(final List<LNode> nodes) {
        final int n = nodes.size();
        if (n <= 1) {
            return;
        }

        // Fast check: does ANY node in this layer have successor constraints or layout units?
        final int layerId = nodes.get(0).getLayer().id;
        boolean hasAnySuccessorProp = false;
        for (int i = 0; i < n; i++) {
            LNode node = nodes.get(i);
            if (node.hasProperty(InternalProperties.IN_LAYER_SUCCESSOR_CONSTRAINTS)
                    && !node.getProperty(InternalProperties.IN_LAYER_SUCCESSOR_CONSTRAINTS).isEmpty()) {
                hasAnySuccessorProp = true;
                break;
            }
        }

        if (!hasAnySuccessorProp && !layerHasLayoutUnits[layerId]) {
            return;
        }

        if (constraintsBetweenNonDummies && hasAnySuccessorProp) {
            processConstraintsStage(nodes, true);
            for (int i = 0; i < nodes.size(); i++) {
                initAtNodeLevel(nodes.get(i), false);
            }
        }

        processConstraintsStage(nodes, false);
    }

    private void processConstraintsStage(final List<LNode> nodes, final boolean onlyBetweenNormalNodes) {
        final int n = nodes.size();
        reusableGroups.clear();
        reusableGroups.ensureCapacity(n);
        for (int i = 0; i < n; i++) {
            LNode node = nodes.get(i);
            ConstraintGroup cg = constraintGroups[node.getLayer().id][node.id];
            cg.groupIndex = i;
            reusableGroups.add(cg);
        }

        if (!buildConstraintsGraph(reusableGroups, onlyBetweenNormalNodes)) {
            return;
        }

        Pair<ConstraintGroup, ConstraintGroup> violatedConstraint;
        while ((violatedConstraint = findViolatedConstraint(reusableGroups)) != null) {
            handleViolatedConstraint(violatedConstraint.getFirst(), violatedConstraint.getSecond(), reusableGroups);
        }

        nodes.clear();
        for (int i = 0, gLen = reusableGroups.size(); i < gLen; i++) {
            ConstraintGroup group = reusableGroups.get(i);
            Double bary = group.getBarycenter();
            LNode[] gNodes = group.getNodes();
            for (int j = 0; j < gNodes.length; j++) {
                LNode node = gNodes[j];
                nodes.add(node);
                stateOf(node).barycenter = bary;
            }
        }
    }

    private boolean buildConstraintsGraph(final List<ConstraintGroup> groups, final boolean onlyBetweenNormalNodes) {
        final int gSize = groups.size();
        for (int i = 0; i < gSize; i++) {
            ConstraintGroup group = groups.get(i);
            group.resetOutgoingConstraints();
            group.incomingConstraintsCount = 0;
        }

        boolean anyAdded = false;
        LNode lastNonDummyNode = null;
        for (int i = 0; i < gSize; i++) {
            ConstraintGroup group = groups.get(i);
            LNode node = group.getNode();

            if (onlyBetweenNormalNodes && node.getType() != NodeType.NORMAL) {
                continue;
            }

            if (node.hasProperty(InternalProperties.IN_LAYER_SUCCESSOR_CONSTRAINTS)) {
                List<LNode> succs = node.getProperty(InternalProperties.IN_LAYER_SUCCESSOR_CONSTRAINTS);
                for (int s = 0, sn = succs.size(); s < sn; s++) {
                    LNode successor = succs.get(s);
                    if (!onlyBetweenNormalNodes || successor.getType() == NodeType.NORMAL) {
                        ConstraintGroup sg = groupOf(successor);
                        group.getOutgoingConstraints().add(sg);
                        sg.incomingConstraintsCount++;
                        anyAdded = true;
                    }
                }
            }

            if (!onlyBetweenNormalNodes && node.getType() == NodeType.NORMAL) {
                if (lastNonDummyNode != null) {
                    List<LNode> lastUnit = layoutUnitsByNode[lastNonDummyNode.getLayer().id][lastNonDummyNode.id];
                    List<LNode> curUnit = layoutUnitsByNode[node.getLayer().id][node.id];
                    if (lastUnit != null && curUnit != null) {
                        for (int a = 0, an = lastUnit.size(); a < an; a++) {
                            ConstraintGroup lastUg = groupOf(lastUnit.get(a));
                            List<ConstraintGroup> outList = lastUg.getOutgoingConstraints();
                            for (int b = 0, bn = curUnit.size(); b < bn; b++) {
                                ConstraintGroup curUg = groupOf(curUnit.get(b));
                                outList.add(curUg);
                                curUg.incomingConstraintsCount++;
                                anyAdded = true;
                            }
                        }
                    }
                }
                lastNonDummyNode = node;
            }
        }
        return anyAdded;
    }

    private Pair<ConstraintGroup, ConstraintGroup> findViolatedConstraint(final List<ConstraintGroup> groups) {
        reusableActive.clear();
        final int gSize = groups.size();

        for (int i = 0; i < gSize; i++) {
            ConstraintGroup group = groups.get(i);
            group.groupIndex = i;
            group.resetIncomingConstraints();

            if (group.hasOutgoingConstraints() && group.incomingConstraintsCount == 0) {
                reusableActive.add(group);
            }
        }

        int head = 0;
        while (head < reusableActive.size()) {
            ConstraintGroup group = reusableActive.get(head++);

            if (group.hasIncomingConstraints()) {
                final List<ConstraintGroup> inc = group.getIncomingConstraints();
                final double gBary = group.getBarycenter().doubleValue();
                final float gBaryF = (float) gBary;
                // Maintain exact LIFO reverse inspection order (original inserted at index 0)
                for (int pIdx = inc.size() - 1; pIdx >= 0; pIdx--) {
                    ConstraintGroup predecessor = inc.get(pIdx);
                    double pBary = predecessor.getBarycenter().doubleValue();
                    if ((float) pBary == gBaryF) {
                        if (predecessor.groupIndex > group.groupIndex) {
                            return Pair.of(predecessor, group);
                        }
                    } else if (pBary > gBary) {
                        return Pair.of(predecessor, group);
                    }
                }
            }

            if (group.hasOutgoingConstraints()) {
                final List<ConstraintGroup> out = group.getOutgoingConstraints();
                for (int s = 0, sn = out.size(); s < sn; s++) {
                    ConstraintGroup successor = out.get(s);
                    List<ConstraintGroup> successorIncomingList = successor.getIncomingConstraints();
                    successorIncomingList.add(group);
                    if (successor.incomingConstraintsCount == successorIncomingList.size()) {
                        reusableActive.add(successor);
                    }
                }
            }
        }

        return null;
    }

    private void handleViolatedConstraint(final ConstraintGroup firstNodeGroup,
            final ConstraintGroup secondNodeGroup,
            final List<ConstraintGroup> nodeGroups) {

        ConstraintGroup newNodeGroup = new ConstraintGroup(firstNodeGroup, secondNodeGroup);
        final double newBary = newNodeGroup.getBarycenter().doubleValue();

        ListIterator<ConstraintGroup> nodeGroupIterator = nodeGroups.listIterator();
        boolean alreadyInserted = false;
        while (nodeGroupIterator.hasNext()) {
            ConstraintGroup nodeGroup = nodeGroupIterator.next();

            if (nodeGroup == firstNodeGroup || nodeGroup == secondNodeGroup) {
                nodeGroupIterator.remove();
            } else if (!alreadyInserted && nodeGroup.getBarycenter().doubleValue() > newBary) {
                nodeGroupIterator.previous();
                nodeGroupIterator.add(newNodeGroup);
                alreadyInserted = true;
            } else if (nodeGroup.hasOutgoingConstraints()) {
                List<ConstraintGroup> out = nodeGroup.getOutgoingConstraints();
                boolean firstRemoved = out.remove(firstNodeGroup);
                boolean secondRemoved = out.remove(secondNodeGroup);
                if (firstRemoved || secondRemoved) {
                    out.add(newNodeGroup);
                    newNodeGroup.incomingConstraintsCount++;
                }
            }
        }

        if (!alreadyInserted) {
            nodeGroups.add(newNodeGroup);
        }
    }

    private ConstraintGroup groupOf(final LNode node) {
        return constraintGroups[node.getLayer().id][node.id];
    }

    private BarycenterState stateOf(final LNode node) {
        return barycenterStates[node.getLayer().id][node.id];
    }

    public final class ConstraintGroup {

        private double summedWeight;
        private int degree;
        private final LNode[] nodes;
        private List<ConstraintGroup> outgoingConstraints;
        private List<ConstraintGroup> incomingConstraints;
        private int incomingConstraintsCount;
        int groupIndex;

        public ConstraintGroup(final LNode node) {
            nodes = new LNode[] { node };
        }

        public ConstraintGroup(final ConstraintGroup nodeGroup1, final ConstraintGroup nodeGroup2) {
            int length1 = nodeGroup1.nodes.length;
            int length2 = nodeGroup2.nodes.length;
            nodes = new LNode[length1 + length2];
            System.arraycopy(nodeGroup1.nodes, 0, nodes, 0, length1);
            System.arraycopy(nodeGroup2.nodes, 0, nodes, length1, length2);

            if (nodeGroup1.outgoingConstraints != null) {
                this.outgoingConstraints = new ArrayList<ConstraintGroup>(nodeGroup1.outgoingConstraints);
                this.outgoingConstraints.remove(nodeGroup2);
                if (nodeGroup2.outgoingConstraints != null) {
                    for (int i = 0, n = nodeGroup2.outgoingConstraints.size(); i < n; i++) {
                        ConstraintGroup candidate = nodeGroup2.outgoingConstraints.get(i);
                        if (candidate == nodeGroup1) {
                            continue;
                        } else if (outgoingConstraints.contains(candidate)) {
                            candidate.incomingConstraintsCount--;
                        } else {
                            outgoingConstraints.add(candidate);
                        }
                    }
                }
            } else if (nodeGroup2.outgoingConstraints != null) {
                this.outgoingConstraints = new ArrayList<ConstraintGroup>(nodeGroup2.outgoingConstraints);
                this.outgoingConstraints.remove(nodeGroup1);
            }

            summedWeight = nodeGroup1.summedWeight + nodeGroup2.summedWeight;
            degree = nodeGroup1.degree + nodeGroup2.degree;

            if (degree > 0) {
                setBarycenter(summedWeight / degree);
            } else if (nodeGroup1.getBarycenter() != null && nodeGroup2.getBarycenter() != null) {
                setBarycenter((nodeGroup1.getBarycenter() + nodeGroup2.getBarycenter()) / 2);
            } else if (nodeGroup1.getBarycenter() != null) {
                setBarycenter(nodeGroup1.getBarycenter());
            } else if (nodeGroup2.getBarycenter() != null) {
                setBarycenter(nodeGroup2.getBarycenter());
            }
        }

        public void setBarycenter(final Double barycenter) {
            for (int i = 0; i < nodes.length; i++) {
                stateOf(nodes[i]).barycenter = barycenter;
            }
        }

        public Double getBarycenter() {
            return stateOf(nodes[0]).barycenter;
        }

        public List<ConstraintGroup> getOutgoingConstraints() {
            if (outgoingConstraints == null) {
                outgoingConstraints = new ArrayList<ConstraintGroup>(4);
            }
            return outgoingConstraints;
        }

        public void resetOutgoingConstraints() {
            if (outgoingConstraints != null) {
                outgoingConstraints.clear();
            }
        }

        public boolean hasOutgoingConstraints() {
            return outgoingConstraints != null && !outgoingConstraints.isEmpty();
        }

        public List<ConstraintGroup> getIncomingConstraints() {
            if (incomingConstraints == null) {
                incomingConstraints = new ArrayList<ConstraintGroup>(4);
            }
            return incomingConstraints;
        }

        public void resetIncomingConstraints() {
            if (incomingConstraints != null) {
                incomingConstraints.clear();
            }
        }

        public boolean hasIncomingConstraints() {
            return incomingConstraints != null && !incomingConstraints.isEmpty();
        }

        public LNode[] getNodes() {
            return nodes;
        }

        public LNode getNode() {
            return nodes[0];
        }
    }
}
