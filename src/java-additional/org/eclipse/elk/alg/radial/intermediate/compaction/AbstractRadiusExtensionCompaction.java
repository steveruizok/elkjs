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
package org.eclipse.elk.alg.radial.intermediate.compaction;

import java.util.List;

import org.eclipse.elk.graph.ElkNode;

/**
 * Fixed & accelerated radial radius-extension / compaction base class:
 * - Fixes broken corner-only overlap() check (which missed all equal-x, equal-y, and contained AABB overlaps!)
 * - Adds shiftLayerRadially(nodes, delta) for exponential + binary-search radius solving instead of 1px stepping
 */
public class AbstractRadiusExtensionCompaction {
    private int compactionStep = 1;
    private double spacing;
    private ElkNode root;

    public void contractLayer(final List<ElkNode> layerNodes, final boolean isContracting) {
        shiftLayerRadially(layerNodes, isContracting ? -compactionStep : compactionStep);
    }

    public void shiftLayerRadially(final List<ElkNode> layerNodes, final double delta) {
        if (delta == 0.0) {
            return;
        }
        final double rootX = root.getX() + root.getWidth() * 0.5;
        final double rootY = root.getY() + root.getHeight() * 0.5;

        for (int i = 0, n = layerNodes.size(); i < n; i++) {
            ElkNode node = layerNodes.get(i);
            double halfW = node.getWidth() * 0.5;
            double halfH = node.getHeight() * 0.5;
            double cx = node.getX() + halfW;
            double cy = node.getY() + halfH;
            double dx = cx - rootX;
            double dy = cy - rootY;
            double len = Math.sqrt(dx * dx + dy * dy);
            if (len > 1e-9) {
                double scale = delta / len;
                node.setX(cx + dx * scale - halfW);
                node.setY(cy + dy * scale - halfH);
            }
        }
    }

    public void moveNode(final ElkNode node, final double distance) {
        if (distance == 0.0) {
            return;
        }
        double rootX = root.getX() + root.getWidth() * 0.5;
        double rootY = root.getY() + root.getHeight() * 0.5;
        double nodeX = node.getX() + node.getWidth() * 0.5;
        double nodeY = node.getY() + node.getHeight() * 0.5;
        double dx = nodeX - rootX;
        double dy = nodeY - rootY;
        double len = Math.sqrt(dx * dx + dy * dy);
        if (len > 1e-9) {
            node.setX(node.getX() + (dx / len) * distance);
            node.setY(node.getY() + (dy / len) * distance);
        }
    }

    /**
     * Exact AABB overlap test including configured spacing (fixes upstream corner-only bug on equal X/Y or containment).
     */
    public boolean overlap(final ElkNode node1, final ElkNode node2) {
        final double halfS = spacing * 0.5;
        final double l1 = node1.getX() - halfS;
        final double r1 = l1 + node1.getWidth() + spacing;
        final double l2 = node2.getX() - halfS;
        final double r2 = l2 + node2.getWidth() + spacing;
        if (r1 <= l2 + 1e-6 || r2 <= l1 + 1e-6) {
            return false;
        }
        final double t1 = node1.getY() - halfS;
        final double b1 = t1 + node1.getHeight() + spacing;
        final double t2 = node2.getY() - halfS;
        final double b2 = t2 + node2.getHeight() + spacing;
        return b1 > t2 + 1e-6 && b2 > t1 + 1e-6;
    }

    public boolean overlapLayer(final List<ElkNode> nodes) {
        final int n = nodes.size();
        if (n < 2) {
            return false;
        }
        // Check window of up to 4 angular neighbors (handles wide aspect-ratio nodes whose boxes span >1 wedge)
        final int window = Math.min(n - 1, 4);
        for (int i = 0; i < n; i++) {
            ElkNode a = nodes.get(i);
            for (int w = 1; w <= window; w++) {
                int j = (i + w) % n;
                if (j != i && overlap(a, nodes.get(j))) {
                    return true;
                }
            }
        }
        return false;
    }

    public int getCompactionStep() {
        return compactionStep;
    }

    public void setCompactionStep(final int compactionStep) {
        this.compactionStep = compactionStep;
    }

    public double getSpacing() {
        return spacing;
    }

    public void setSpacing(final double spacing) {
        this.spacing = spacing;
    }

    public void setRoot(final ElkNode root) {
        this.root = root;
    }

    public ElkNode getRoot() {
        return root;
    }
}
