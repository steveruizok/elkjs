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
package org.eclipse.elk.alg.common;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.elk.core.math.KVector;

/**
 * O(E log E) Kruskal Union-Find + BFS-rooted Minimum Spanning Tree for SPOrE.
 *
 * Replaces O(E log E) HashMap<TEdge, Double> comparator lookups + O(V * E) linear scan
 * + unguarded SVGImage calls with indexed arrays, Union-Find, and O(V) rooted tree assembly.
 */
public final class NaiveMinST {

    private NaiveMinST() { }

    public static Tree<KVector> createSpanningTree(final Set<TEdge> tEdges, final KVector root,
            final ICostFunction costFunction) {
        return createSpanningTree(tEdges, root, costFunction, null);
    }

    public static Tree<KVector> createSpanningTree(final Set<TEdge> tEdges, final KVector root,
            final ICostFunction costFunction, final String debugOutputFile) {
        final int m = tEdges.size();
        if (m == 0) {
            return new Tree<KVector>(root);
        }

        final Map<KVector, Integer> vertexIds = new HashMap<KVector, Integer>(m);
        final List<KVector> vertices = new ArrayList<KVector>();
        vertexIds.put(root, Integer.valueOf(0));
        vertices.add(root);

        final int[] eu = new int[m];
        final int[] ev = new int[m];
        final double[] costs = new double[m];
        final Integer[] order = new Integer[m];

        int idx = 0;
        for (TEdge edge : tEdges) {
            Integer uid = vertexIds.get(edge.u);
            if (uid == null) {
                uid = Integer.valueOf(vertices.size());
                vertexIds.put(edge.u, uid);
                vertices.add(edge.u);
            }
            Integer vid = vertexIds.get(edge.v);
            if (vid == null) {
                vid = Integer.valueOf(vertices.size());
                vertexIds.put(edge.v, vid);
                vertices.add(edge.v);
            }
            eu[idx] = uid.intValue();
            ev[idx] = vid.intValue();
            costs[idx] = costFunction.cost(edge);
            order[idx] = Integer.valueOf(idx);
            idx++;
        }

        Arrays.sort(order, (a, b) -> Double.compare(costs[a.intValue()], costs[b.intValue()]));

        final int n = vertices.size();
        final int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }

        // Adjacency list of the MST (at most n - 1 undirected edges)
        final int[] mstU = new int[n];
        final int[] mstV = new int[n];
        final int[] deg = new int[n];
        int mstEdges = 0;

        for (int i = 0; i < m && mstEdges < n - 1; i++) {
            int e = order[i].intValue();
            int u = eu[e];
            int v = ev[e];
            int ru = find(parent, u);
            int rv = find(parent, v);
            if (ru != rv) {
                parent[rv] = ru;
                mstU[mstEdges] = u;
                mstV[mstEdges] = v;
                deg[u]++;
                deg[v]++;
                mstEdges++;
            }
        }

        // Build CSR adjacency for O(V) BFS rooting at vertex 0 (root)
        final int[] head = new int[n + 1];
        for (int i = 0; i < n; i++) {
            head[i + 1] = head[i] + deg[i];
        }
        final int[] adj = new int[head[n]];
        final int[] cur = new int[n];
        System.arraycopy(head, 0, cur, 0, n);
        for (int i = 0; i < mstEdges; i++) {
            int u = mstU[i], v = mstV[i];
            adj[cur[u]++] = v;
            adj[cur[v]++] = u;
        }

        @SuppressWarnings("unchecked")
        final Tree<KVector>[] treeNodes = new Tree[n];
        final Tree<KVector> rootTree = new Tree<KVector>(root);
        treeNodes[0] = rootTree;

        final int[] queue = new int[n];
        int qHead = 0, qTail = 0;
        queue[qTail++] = 0;

        while (qHead < qTail) {
            int u = queue[qHead++];
            Tree<KVector> uTree = treeNodes[u];
            for (int e = head[u], end = head[u + 1]; e < end; e++) {
                int v = adj[e];
                if (treeNodes[v] == null) {
                    Tree<KVector> vTree = new Tree<KVector>(vertices.get(v));
                    treeNodes[v] = vTree;
                    uTree.children.add(vTree);
                    queue[qTail++] = v;
                }
            }
        }

        return rootTree;
    }

    private static int find(final int[] parent, int x) {
        int root = x;
        while (parent[root] != root) {
            root = parent[root];
        }
        while (x != root) {
            int next = parent[x];
            parent[x] = root;
            x = next;
        }
        return root;
    }
}
