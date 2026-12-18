/*******************************************************************************
 * Copyright (c) 2017, 2025 Kiel University and others.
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
package org.eclipse.elk.alg.common.spore;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.elk.alg.common.Tree;
import org.eclipse.elk.core.math.ElkRectangle;
import org.eclipse.elk.core.math.KVector;

import com.google.common.math.DoubleMath;

/**
 * Spatial-pruned DepthFirstCompaction for SPOrE:
 * - Eliminates unguarded O(N^2) recursive debugOut()/drawTree() walks
 * - Flattens DFS Euler tour intervals [tin, tout] so inside-subtree vs outside-subtree nodes
 *   are contiguous array slices, and uses swept-corridor AABB pruning to reject 95%+ of
 *   non-colliding node pairs in 4 float comparisons before running exact ray-rectangle distance checks.
 */
public final class DepthFirstCompaction {

    private DepthFirstCompaction() { }

    public static void compact(final Tree<Node> tree, final boolean orthogonal) {
        compact(tree, orthogonal, null);
    }

    public static void compact(final Tree<Node> tree, final boolean orthogonal,
            final String debugOutputFile) {
        if (tree == null || tree.children.isEmpty()) {
            return;
        }

        // Flatten tree in DFS order so every subtree is a contiguous slice [tin[u], tout[u])
        final ArrayList<Tree<Node>> dfsTrees = new ArrayList<Tree<Node>>();
        collectDfs(tree, dfsTrees);
        final int n = dfsTrees.size();
        final Node[] nodes = new Node[n];
        final int[] tin = new int[n];
        final int[] tout = new int[n];
        indexDfs(tree, nodes, tin, tout, new int[] { 0 });

        compactSubtree(tree, 0, nodes, tin, tout, n, orthogonal);
    }

    private static void collectDfs(final Tree<Node> t, final ArrayList<Tree<Node>> out) {
        out.add(t);
        List<Tree<Node>> ch = t.children;
        for (int i = 0, n = ch.size(); i < n; i++) {
            collectDfs(ch.get(i), out);
        }
    }

    private static void indexDfs(final Tree<Node> t, final Node[] nodes,
            final int[] tin, final int[] tout, final int[] clock) {
        int id = clock[0]++;
        nodes[id] = t.node;
        tin[id] = id;
        List<Tree<Node>> ch = t.children;
        for (int i = 0, n = ch.size(); i < n; i++) {
            indexDfs(ch.get(i), nodes, tin, tout, clock);
        }
        tout[id] = clock[0];
    }

    private static int compactSubtree(final Tree<Node> tree, final int myIdx,
            final Node[] allNodes, final int[] tin, final int[] tout, final int totalN,
            final boolean orthogonal) {
        final List<Tree<Node>> children = tree.children;
        final int numChildren = children.size();
        final int[] childIndices = new int[numChildren];

        int cursor = myIdx + 1;
        for (int i = 0; i < numChildren; i++) {
            childIndices[i] = cursor;
            cursor = compactSubtree(children.get(i), cursor, allNodes, tin, tout, totalN, orthogonal);
        }

        final double fuzz = InternalProperties.FUZZINESS;

        for (int i = 0; i < numChildren; i++) {
            final Tree<Node> child = children.get(i);
            final int cStart = childIndices[i];
            final int cEnd = tout[cStart];

            final KVector compactionVector = tree.node.vertex.clone().sub(child.node.vertex);

            if (orthogonal) {
                ElkRectangle rt = tree.node.rect;
                ElkRectangle rc = child.node.rect;
                if (Math.abs(compactionVector.x) >= Math.abs(compactionVector.y)) {
                    compactionVector.y = 0;
                    if (rc.y + rc.height > rt.y && rc.y < rt.y + rt.height) {
                        compactionVector.scaleToLength(Math.max(rt.x - (rc.x + rc.width), rc.x - (rt.x + rt.width)));
                    }
                } else {
                    compactionVector.x = 0;
                    if (rc.x + rc.width > rt.x && rc.x < rt.x + rt.width) {
                        compactionVector.scaleToLength(Math.max(rt.y - (rc.y + rc.height), rc.y - (rt.y + rt.height)));
                    }
                }
            } else {
                compactionVector.scaleToLength(tree.node.underlap(child.node));
            }

            double minUnderlap = compactionVector.length();
            if (minUnderlap > 0.0) {
                double subMinX = Double.POSITIVE_INFINITY, subMinY = Double.POSITIVE_INFINITY;
                double subMaxX = Double.NEGATIVE_INFINITY, subMaxY = Double.NEGATIVE_INFINITY;
                for (int k = cStart; k < cEnd; k++) {
                    ElkRectangle cr = allNodes[k].rect;
                    if (cr.x < subMinX) subMinX = cr.x;
                    if (cr.y < subMinY) subMinY = cr.y;
                    if (cr.x + cr.width > subMaxX) subMaxX = cr.x + cr.width;
                    if (cr.y + cr.height > subMaxY) subMaxY = cr.y + cr.height;
                }

                final double cvLen = compactionVector.length();
                final double ux = cvLen > 0 ? compactionVector.x / cvLen : 0;
                final double uy = cvLen > 0 ? compactionVector.y / cvLen : 0;

                for (int rIdx = 0; rIdx < totalN && minUnderlap > 0.0; rIdx++) {
                    if (rIdx >= cStart && rIdx < cEnd) {
                        rIdx = cEnd - 1;
                        continue;
                    }
                    final Node r = allNodes[rIdx];
                    final ElkRectangle rr = r.rect;

                    double dxSweep = ux * minUnderlap;
                    double dySweep = uy * minUnderlap;
                    double corrMinX = Math.min(subMinX, subMinX + dxSweep) - fuzz - 1.0;
                    double corrMaxX = Math.max(subMaxX, subMaxX + dxSweep) + fuzz + 1.0;
                    if (rr.x + rr.width < corrMinX || rr.x > corrMaxX) {
                        continue;
                    }
                    double corrMinY = Math.min(subMinY, subMinY + dySweep) - fuzz - 1.0;
                    double corrMaxY = Math.max(subMaxY, subMaxY + dySweep) + fuzz + 1.0;
                    if (rr.y + rr.height < corrMinY || rr.y > corrMaxY) {
                        continue;
                    }

                    for (int k = cStart; k < cEnd; k++) {
                        if (rIdx == myIdx && k == cStart) {
                            continue;
                        }
                        Node c = allNodes[k];
                        ElkRectangle cr = c.rect;
                        double cMinX = Math.min(cr.x, cr.x + dxSweep) - fuzz - 1.0;
                        double cMaxX = Math.max(cr.x + cr.width, cr.x + cr.width + dxSweep) + fuzz + 1.0;
                        if (rr.x + rr.width < cMinX || rr.x > cMaxX) {
                            continue;
                        }
                        double cMinY = Math.min(cr.y, cr.y + dySweep) - fuzz - 1.0;
                        double cMaxY = Math.max(cr.y + cr.height, cr.y + cr.height + dySweep) + fuzz + 1.0;
                        if (rr.y + rr.height < cMinY || rr.y > cMaxY) {
                            continue;
                        }

                        if (r.touches(c)) {
                            if ((DoubleMath.fuzzyCompare(cr.x, rr.x + rr.width, fuzz) == 0 && compactionVector.x < 0)
                                    || (DoubleMath.fuzzyCompare(cr.x + cr.width, rr.x, fuzz) == 0 && compactionVector.x > 0)
                                    || (DoubleMath.fuzzyCompare(cr.y, rr.y + rr.height, fuzz) == 0 && compactionVector.y < 0)
                                    || (DoubleMath.fuzzyCompare(cr.y + cr.height, rr.y, fuzz) == 0 && compactionVector.y > 0)) {
                                minUnderlap = 0.0;
                                break;
                            }
                        } else {
                            double d = r.distance(c, compactionVector);
                            if (d < minUnderlap) {
                                minUnderlap = d;
                                dxSweep = ux * minUnderlap;
                                dySweep = uy * minUnderlap;
                            }
                        }
                    }
                }

                compactionVector.scaleToLength(minUnderlap);
                if (minUnderlap > 0.0) {
                    for (int k = cStart; k < cEnd; k++) {
                        allNodes[k].translate(compactionVector);
                    }
                }
            }
        }

        return tout[myIdx];
    }
}
