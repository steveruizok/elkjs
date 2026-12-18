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
package org.eclipse.elk.alg.radial.intermediate.overlaps;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.eclipse.elk.alg.radial.InternalProperties;
import org.eclipse.elk.alg.radial.RadialUtil;
import org.eclipse.elk.alg.radial.intermediate.compaction.AbstractRadiusExtensionCompaction;
import org.eclipse.elk.alg.radial.options.RadialOptions;
import org.eclipse.elk.alg.radial.sorting.IRadialSorter;
import org.eclipse.elk.core.alg.ILayoutProcessor;
import org.eclipse.elk.core.options.CoreOptions;
import org.eclipse.elk.core.util.IElkProgressMonitor;
import org.eclipse.elk.graph.ElkNode;

/**
 * Fixed & O(N log R) radial overlap removal:
 * - Fixes upstream bug where sorter.sort(new ArrayList<>(nextLevelNodes)) sorted a discarded temporary copy
 * - Uses exponential doubling + binary search to find minimum non-overlapping radius in O(log R) steps
 *   instead of O(R) 1-pixel steps
 * - Properly propagates cumulative radial expansion to all outer rings and prevents inter-ring collisions
 */
public class RadiusExtensionOverlapRemoval extends AbstractRadiusExtensionCompaction
        implements ILayoutProcessor<ElkNode>, IOverlapRemoval {

    private IRadialSorter sorter;

    @Override
    public void removeOverlaps(final ElkNode graph, final IElkProgressMonitor progressMonitor) {
        ElkNode root = graph.getProperty(InternalProperties.ROOT_NODE);
        setRoot(root);
        sorter = graph.getProperty(RadialOptions.SORTER).create();
        Double spacing = graph.getProperty(CoreOptions.SPACING_NODE_NODE);
        setSpacing(spacing != null ? spacing.doubleValue() : 0.0);

        List<ElkNode> successors = new ArrayList<ElkNode>(RadialUtil.getSuccessors(root));
        if (sorter != null && successors.size() > 1) {
            sorter.sort(successors);
        }
        double rootOuterRadius = 0.5 * Math.hypot(root.getWidth(), root.getHeight()) + getSpacing();
        extendRing(graph, successors, 0.0, rootOuterRadius, progressMonitor);
    }

    public void extend(final ElkNode graph, final List<ElkNode> nodes, final IElkProgressMonitor progressMonitor) {
        extendRing(graph, nodes, 0.0, 0.0, progressMonitor);
    }

    private void extendRing(final ElkNode graph, final List<ElkNode> nodes,
            final double inheritedShift, final double minInnerClearance,
            final IElkProgressMonitor progressMonitor) {
        if (nodes.isEmpty()) {
            return;
        }

        final ElkNode root = getRoot();
        final double rootCx = root.getX() + root.getWidth() * 0.5;
        final double rootCy = root.getY() + root.getHeight() * 0.5;

        double totalShift = inheritedShift;
        if (inheritedShift > 0.0) {
            shiftLayerRadially(nodes, inheritedShift);
        }

        // Ensure this ring clears the outer bounding radius of the previous inner ring
        double maxHalfDiag = 0.0;
        double minCurRadius = Double.POSITIVE_INFINITY;
        for (int i = 0, n = nodes.size(); i < n; i++) {
            ElkNode nd = nodes.get(i);
            double hd = 0.5 * Math.hypot(nd.getWidth(), nd.getHeight());
            if (hd > maxHalfDiag) maxHalfDiag = hd;
            double cx = nd.getX() + nd.getWidth() * 0.5;
            double cy = nd.getY() + nd.getHeight() * 0.5;
            double r = Math.hypot(cx - rootCx, cy - rootCy);
            if (r < minCurRadius) minCurRadius = r;
        }

        double neededForInner = (minInnerClearance + maxHalfDiag) - minCurRadius;
        if (neededForInner > 0.0) {
            shiftLayerRadially(nodes, neededForInner);
            totalShift += neededForInner;
            minCurRadius += neededForInner;
        }

        // Solve intra-ring overlaps via exponential bracket + binary search (O(log R) instead of O(R))
        if (overlapLayer(nodes)) {
            double step = Math.max(getCompactionStep(), 8.0);
            double applied = 0.0;
            while (overlapLayer(nodes) && step < 1e7) {
                shiftLayerRadially(nodes, step);
                applied += step;
                step *= 2.0;
            }
            // Binary search within [applied - step/2, applied] to tighten to 1px precision
            double hi = applied;
            double lo = Math.max(0.0, applied - step * 0.5);
            double cur = applied;
            while (hi - lo > 1.0) {
                double mid = (lo + hi) * 0.5;
                shiftLayerRadially(nodes, mid - cur);
                cur = mid;
                if (overlapLayer(nodes)) {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            if (cur != hi) {
                shiftLayerRadially(nodes, hi - cur);
            }
            totalShift += hi;
            minCurRadius += hi;
        }

        double nextInnerClearance = minCurRadius + maxHalfDiag + getSpacing();
        Set<ElkNode> nextLevelNodeSet = RadialUtil.getNextLevelNodeSet(nodes);
        if (!nextLevelNodeSet.isEmpty()) {
            List<ElkNode> nextList = new ArrayList<ElkNode>(nextLevelNodeSet);
            if (sorter != null && nextList.size() > 1) {
                sorter.sort(nextList);
            } else if (nextList.size() > 1) {
                // Sort angularly around root so adjacent nodes on ring are adjacent in list!
                nextList.sort((a, b) -> {
                    double angA = Math.atan2((a.getY() + a.getHeight() * 0.5) - rootCy,
                            (a.getX() + a.getWidth() * 0.5) - rootCx);
                    double angB = Math.atan2((b.getY() + b.getHeight() * 0.5) - rootCy,
                            (b.getX() + b.getWidth() * 0.5) - rootCx);
                    return Double.compare(angA, angB);
                });
            }
            extendRing(graph, nextList, totalShift, nextInnerClearance, progressMonitor);
        }
    }

    @Override
    public void process(final ElkNode graph, final IElkProgressMonitor progressMonitor) {
        progressMonitor.begin("Remove overlaps", 1);
        removeOverlaps(graph, progressMonitor);
        progressMonitor.done();
    }
}
