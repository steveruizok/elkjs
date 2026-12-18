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
package org.eclipse.elk.alg.force.stress;

import java.util.Arrays;
import java.util.List;

import org.eclipse.elk.alg.force.graph.FEdge;
import org.eclipse.elk.alg.force.graph.FGraph;
import org.eclipse.elk.alg.force.graph.FNode;
import org.eclipse.elk.alg.force.options.StressOptions;
import org.eclipse.elk.core.math.KVector;

/**
 * High-performance flat-array Stress Majorization (Gansner, Koren, North 2005):
 * - Uses O(V + E) flat int[] BFS for uniform edge lengths (99.9% of graphs) and a primitive
 *   lazy binary-heap Dijkstra O((V + E) log V) for custom per-edge lengths (replacing O(V * E) PriorityQueue.remove)
 * - Uses contiguous 1D row-major double[] matrices (apspFlat, wFlat, wRowSum) and SoA coordinates (px, py, fixed)
 *   with zero KVector or property lookups inside the iterative majorization loop.
 */
public class StressMajorization {

    private FGraph graph;
    private int nodeCount;
    private double[] apspFlat;
    private double[] wFlat;
    private double[] wRowSum;
    private double[] px;
    private double[] py;
    private boolean[] fixed;

    private double desiredEdgeLength;
    private Dimension dim;
    private double epsilon;
    private int iterationLimit;

    public void initialize(final FGraph fgraph) {
        final List<FNode> nodes = fgraph.getNodes();
        final int n = nodes.size();
        this.graph = fgraph;
        this.nodeCount = n;
        if (n <= 1) {
            return;
        }

        this.dim = fgraph.getProperty(StressOptions.DIMENSION);
        this.iterationLimit = fgraph.getProperty(StressOptions.ITERATION_LIMIT);
        this.epsilon = fgraph.getProperty(StressOptions.EPSILON);
        this.desiredEdgeLength = fgraph.getProperty(StressOptions.DESIRED_EDGE_LENGTH);

        final List<FEdge> edges = fgraph.getEdges();
        final int m = edges.size();

        // Build flat CSR undirected adjacency list & check if all edge lengths are uniform
        final int[] deg = new int[n];
        boolean hasCustomLength = false;
        for (int i = 0; i < m; i++) {
            FEdge e = edges.get(i);
            int u = e.getSource().id;
            int v = e.getTarget().id;
            if (u != v) {
                deg[u]++;
                deg[v]++;
                if (!hasCustomLength && e.hasProperty(StressOptions.DESIRED_EDGE_LENGTH)) {
                    hasCustomLength = true;
                }
            }
        }

        final int[] head = new int[n + 1];
        for (int i = 0; i < n; i++) {
            head[i + 1] = head[i] + deg[i];
        }
        final int totalAdj = head[n];
        final int[] adjNode = new int[totalAdj];
        final double[] adjLen = hasCustomLength ? new double[totalAdj] : null;
        final int[] cursor = new int[n];
        System.arraycopy(head, 0, cursor, 0, n);

        for (int i = 0; i < m; i++) {
            FEdge e = edges.get(i);
            int u = e.getSource().id;
            int v = e.getTarget().id;
            if (u == v) {
                continue;
            }
            double el = (hasCustomLength && e.hasProperty(StressOptions.DESIRED_EDGE_LENGTH))
                    ? e.getProperty(StressOptions.DESIRED_EDGE_LENGTH)
                    : desiredEdgeLength;
            int cu = cursor[u]++;
            int cv = cursor[v]++;
            adjNode[cu] = v;
            adjNode[cv] = u;
            if (hasCustomLength) {
                adjLen[cu] = el;
                adjLen[cv] = el;
            }
        }

        // Compute All-Pairs Shortest Paths into contiguous 1D n*n array
        apspFlat = new double[n * n];
        if (!hasCustomLength) {
            computeAllPairsBfs(n, head, adjNode, desiredEdgeLength, apspFlat);
        } else {
            computeAllPairsDijkstra(n, head, adjNode, adjLen, apspFlat);
        }

        // Precompute weights w_ij = 1 / d_ij^2 and row weight sums
        wFlat = new double[n * n];
        wRowSum = new double[n];
        for (int i = 0; i < n; i++) {
            int rowOff = i * n;
            double rowSum = 0.0;
            for (int j = 0; j < n; j++) {
                if (i == j) {
                    continue;
                }
                double dij = apspFlat[rowOff + j];
                double wij = (dij > 0.0) ? (1.0 / (dij * dij)) : 0.0;
                wFlat[rowOff + j] = wij;
                rowSum += wij;
            }
            wRowSum[i] = rowSum;
        }

        // Extract initial positions and FIXED flags once
        px = new double[n];
        py = new double[n];
        fixed = new boolean[n];
        for (int i = 0; i < n; i++) {
            FNode node = nodes.get(i);
            int id = node.id;
            KVector pos = node.getPosition();
            px[id] = pos.x;
            py[id] = pos.y;
            fixed[id] = node.hasProperty(StressOptions.FIXED) && node.getProperty(StressOptions.FIXED);
        }
    }

    private static void computeAllPairsBfs(final int n, final int[] head, final int[] adjNode,
            final double edgeLen, final double[] apsp) {
        final int[] queue = new int[n];
        final int[] hops = new int[n];

        for (int s = 0; s < n; s++) {
            Arrays.fill(hops, -1);
            hops[s] = 0;
            int qHead = 0;
            int qTail = 0;
            queue[qTail++] = s;

            while (qHead < qTail) {
                int u = queue[qHead++];
                int nextHop = hops[u] + 1;
                for (int e = head[u], end = head[u + 1]; e < end; e++) {
                    int v = adjNode[e];
                    if (hops[v] == -1) {
                        hops[v] = nextHop;
                        queue[qTail++] = v;
                    }
                }
            }

            final int rowOff = s * n;
            for (int j = 0; j < n; j++) {
                int h = hops[j];
                apsp[rowOff + j] = (h >= 0) ? (h * edgeLen) : Integer.MAX_VALUE;
            }
        }
    }

    private static void computeAllPairsDijkstra(final int n, final int[] head, final int[] adjNode,
            final double[] adjLen, final double[] apsp) {
        // Primitive binary min-heap of (node, dist)
        int heapCap = Math.max(32, head[n] + n);
        int[] heapNodes = new int[heapCap];
        double[] heapDists = new double[heapCap];
        final double[] dist = new double[n];

        for (int s = 0; s < n; s++) {
            Arrays.fill(dist, Integer.MAX_VALUE);
            dist[s] = 0.0;
            int heapSize = 1;
            heapNodes[0] = s;
            heapDists[0] = 0.0;

            while (heapSize > 0) {
                int u = heapNodes[0];
                double du = heapDists[0];
                heapSize--;
                if (heapSize > 0) {
                    int lastN = heapNodes[heapSize];
                    double lastD = heapDists[heapSize];
                    int idx = 0;
                    int half = heapSize >>> 1;
                    while (idx < half) {
                        int child = (idx << 1) + 1;
                        int right = child + 1;
                        if (right < heapSize && heapDists[right] < heapDists[child]) {
                            child = right;
                        }
                        if (lastD <= heapDists[child]) {
                            break;
                        }
                        heapNodes[idx] = heapNodes[child];
                        heapDists[idx] = heapDists[child];
                        idx = child;
                    }
                    heapNodes[idx] = lastN;
                    heapDists[idx] = lastD;
                }

                if (du > dist[u]) {
                    continue;
                }

                for (int e = head[u], end = head[u + 1]; e < end; e++) {
                    int v = adjNode[e];
                    double nd = du + adjLen[e];
                    if (nd < dist[v]) {
                        dist[v] = nd;
                        if (heapSize >= heapNodes.length) {
                            int newCap = heapNodes.length * 2;
                            int[] nn = new int[newCap];
                            double[] ndArr = new double[newCap];
                            System.arraycopy(heapNodes, 0, nn, 0, heapSize);
                            System.arraycopy(heapDists, 0, ndArr, 0, heapSize);
                            heapNodes = nn;
                            heapDists = ndArr;
                        }
                        int idx = heapSize++;
                        while (idx > 0) {
                            int parent = (idx - 1) >>> 1;
                            if (heapDists[parent] <= nd) {
                                break;
                            }
                            heapNodes[idx] = heapNodes[parent];
                            heapDists[idx] = heapDists[parent];
                            idx = parent;
                        }
                        heapNodes[idx] = v;
                        heapDists[idx] = nd;
                    }
                }
            }

            System.arraycopy(dist, 0, apsp, s * n, n);
        }
    }

    public void execute() {
        final int n = this.nodeCount;
        if (n <= 1) {
            return;
        }

        final double[] x = this.px;
        final double[] y = this.py;
        final boolean[] isFixed = this.fixed;
        final double[] apsp = this.apspFlat;
        final double[] w = this.wFlat;
        final double[] wSum = this.wRowSum;
        final boolean moveX = (dim != Dimension.Y);
        final boolean moveY = (dim != Dimension.X);
        final double eps = this.epsilon;
        final int maxIter = this.iterationLimit;

        int count = 0;
        double prevStress = computeStressFast(n, x, y, apsp, w);
        double curStress;
        final double[] prevX = new double[n];
        final double[] prevY = new double[n];
        double omega = 1.45;

        do {
            System.arraycopy(x, 0, prevX, 0, n);
            System.arraycopy(y, 0, prevY, 0, n);

            for (int u = 0; u < n; u++) {
                if (isFixed[u]) {
                    continue;
                }
                final double ws = wSum[u];
                if (ws <= 0.0) {
                    continue;
                }
                final double ux = x[u];
                final double uy = y[u];
                final int rowOff = u * n;
                double xDisp = 0.0;
                double yDisp = 0.0;

                for (int v = 0; v < n; v++) {
                    if (u == v) {
                        continue;
                    }
                    final double vx = x[v];
                    final double vy = y[v];
                    final double dx = ux - vx;
                    final double dy = uy - vy;
                    final double distSq = dx * dx + dy * dy;
                    if (distSq > 0.0) {
                        final double wij = w[rowOff + v];
                        final double scale = apsp[rowOff + v] / Math.sqrt(distSq);
                        if (moveX) {
                            xDisp += wij * (vx + dx * scale);
                        }
                        if (moveY) {
                            yDisp += wij * (vy + dy * scale);
                        }
                    }
                }

                if (moveX) {
                    double targetX = xDisp / ws;
                    x[u] = ux + omega * (targetX - ux);
                }
                if (moveY) {
                    double targetY = yDisp / ws;
                    y[u] = uy + omega * (targetY - uy);
                }
            }

            curStress = computeStressFast(n, x, y, apsp, w);
            if (curStress > prevStress && omega > 1.0) {
                // Over-relaxation overshot near minimum; revert & switch to exact Gauss-Seidel (omega = 1.0)
                System.arraycopy(prevX, 0, x, 0, n);
                System.arraycopy(prevY, 0, y, 0, n);
                omega = 1.0;
                continue;
            }
            if (prevStress == 0.0 || ((prevStress - curStress) / prevStress) < eps || count >= maxIter) {
                break;
            }
            prevStress = curStress;
            count++;
        } while (true);

        // Write final positions back to FNodes
        final List<FNode> nodes = graph.getNodes();
        for (int i = 0; i < n; i++) {
            FNode node = nodes.get(i);
            int id = node.id;
            KVector pos = node.getPosition();
            pos.x = x[id];
            pos.y = y[id];
        }
    }

    private static double computeStressFast(final int n, final double[] x, final double[] y,
            final double[] apsp, final double[] w) {
        double stress = 0.0;
        for (int i = 0; i < n; i++) {
            final double xi = x[i];
            final double yi = y[i];
            final int rowOff = i * n;
            for (int j = i + 1; j < n; j++) {
                double dx = xi - x[j];
                double dy = yi - y[j];
                double diff = Math.sqrt(dx * dx + dy * dy) - apsp[rowOff + j];
                stress += w[rowOff + j] * diff * diff;
            }
        }
        return stress;
    }

    public enum Dimension {
        XY,
        X,
        Y
    }
}
