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

import java.util.List;

import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.options.PortType;
import org.eclipse.elk.core.options.PortSide;

/**
 * Allocation-free NodeRelativePortDistributor (eliminates Guava Iterables.filter allocations).
 */
public final class NodeRelativePortDistributor extends AbstractBarycenterPortDistributor {

    public NodeRelativePortDistributor(final int numLayers) {
        super(numLayers);
    }

    @Override
    protected float calculatePortRanks(final LNode node, final float rankSum, final PortType type) {
        final float[] portRanks = getPortRanks();
        final List<LPort> ports = node.getPorts();
        final int n = ports.size();

        switch (type) {
            case INPUT: {
                int inputCount = 0;
                int northInputCount = 0;
                for (int i = 0; i < n; i++) {
                    LPort port = ports.get(i);
                    if (!port.getIncomingEdges().isEmpty()) {
                        inputCount++;
                        if (port.getSide() == PortSide.NORTH) {
                            northInputCount++;
                        }
                    }
                }
                if (inputCount > 0) {
                    float incr = 1.0f / (inputCount + 1);
                    float northPos = rankSum + northInputCount * incr;
                    float restPos = rankSum + 1.0f - incr;
                    for (int i = 0; i < n; i++) {
                        LPort port = ports.get(i);
                        if (!port.getIncomingEdges().isEmpty()) {
                            if (port.getSide() == PortSide.NORTH) {
                                portRanks[port.id] = northPos;
                                northPos -= incr;
                            } else {
                                portRanks[port.id] = restPos;
                                restPos -= incr;
                            }
                        }
                    }
                }
                break;
            }
            case OUTPUT: {
                int outputCount = 0;
                for (int i = 0; i < n; i++) {
                    if (!ports.get(i).getOutgoingEdges().isEmpty()) {
                        outputCount++;
                    }
                }
                if (outputCount > 0) {
                    float incr = 1.0f / (outputCount + 1);
                    float pos = rankSum + incr;
                    for (int i = 0; i < n; i++) {
                        LPort port = ports.get(i);
                        if (!port.getOutgoingEdges().isEmpty()) {
                            portRanks[port.id] = pos;
                            pos += incr;
                        }
                    }
                }
                break;
            }
            default:
                throw new IllegalArgumentException("Port type is undefined");
        }
        return 1.0f;
    }
}
