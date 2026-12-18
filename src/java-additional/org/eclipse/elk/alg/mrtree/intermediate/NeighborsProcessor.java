/*******************************************************************************
 * Copyright (c) 2013 - 2025 Kiel University and others.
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
package org.eclipse.elk.alg.mrtree.intermediate;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.elk.alg.mrtree.graph.TEdge;
import org.eclipse.elk.alg.mrtree.graph.TGraph;
import org.eclipse.elk.alg.mrtree.graph.TNode;
import org.eclipse.elk.alg.mrtree.options.InternalProperties;
import org.eclipse.elk.core.alg.ILayoutProcessor;
import org.eclipse.elk.core.util.IElkProgressMonitor;

/**
 * O(N) double-buffered BFS NeighborsProcessor (replaces O(N^2) chained Guava Iterables.concat tree).
 */
public class NeighborsProcessor implements ILayoutProcessor<TGraph> {

    @Override
    public void process(final TGraph tGraph, final IElkProgressMonitor progressMonitor) {
        progressMonitor.begin("Processor set neighbors", 1f);

        final List<TNode> nodes = tGraph.getNodes();
        final int n = nodes.size();
        TNode root = null;
        for (int i = 0; i < n; i++) {
            TNode tNode = nodes.get(i);
            if (tNode.getProperty(InternalProperties.ROOT)) {
                root = tNode;
                break;
            }
        }

        if (root != null) {
            ArrayList<TNode> currentLevel = new ArrayList<TNode>();
            ArrayList<TNode> nextLevel = new ArrayList<TNode>();

            List<TEdge> rootOut = root.getOutgoingEdges();
            for (int i = 0, rn = rootOut.size(); i < rn; i++) {
                currentLevel.add(rootOut.get(i).getTarget());
            }

            final float invNodes = 1.0f / Math.max(1, n);
            while (!currentLevel.isEmpty()) {
                IElkProgressMonitor sT = progressMonitor.subTask(currentLevel.size() * invNodes);
                sT.begin("Set neighbors in level", 1f);

                nextLevel.clear();
                TNode prev = null;
                TNode prevParent = null;

                for (int i = 0, cn = currentLevel.size(); i < cn; i++) {
                    TNode cur = currentLevel.get(i);
                    TNode curParent = cur.getParent();

                    List<TEdge> outEdges = cur.getOutgoingEdges();
                    for (int e = 0, en = outEdges.size(); e < en; e++) {
                        nextLevel.add(outEdges.get(e).getTarget());
                    }

                    if (prev != null) {
                        prev.setProperty(InternalProperties.RIGHTNEIGHBOR, cur);
                        cur.setProperty(InternalProperties.LEFTNEIGHBOR, prev);
                        if (curParent == prevParent) {
                            prev.setProperty(InternalProperties.RIGHTSIBLING, cur);
                            cur.setProperty(InternalProperties.LEFTSIBLING, prev);
                        }
                    }
                    prev = cur;
                    prevParent = curParent;
                }

                sT.done();

                ArrayList<TNode> tmp = currentLevel;
                currentLevel = nextLevel;
                nextLevel = tmp;
            }
        }

        progressMonitor.done();
    }
}
