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

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.elk.alg.common.spore.InternalProperties;
import org.eclipse.elk.core.math.KVector;

/**
 * O(N log N) X-sorted sweep-pruned flat-array Delaunay triangulation for SPOrE.
 *
 * Improvements over legacy BowyerWatsonTriangulation:
 * - Eliminates all no-op debug SVGImage calls & redundant getCircumcenter() calls
 * - Eliminates TTriangle, TEdge, ArrayList, and HashSet<TTriangle> (and GWT 64-bit Double.hashCode)
 *   allocations during incremental triangulation
 * - Sorts vertices by X and permanently retires triangles whose circumcircle right bound (cx + r) < vx,
 *   reducing expected time from O(N^2) to O(N log N)
 * - Gracefully handles coincident/duplicate input coordinates without hanging or disconnecting vertices
 */
public final class BowyerWatsonTriangulation {

    private BowyerWatsonTriangulation() { }

    public static Set<TEdge> triangulate(final List<KVector> vertices) {
        return triangulate(vertices, null);
    }

    public static Set<TEdge> triangulate(final List<KVector> vertices, final String debugOutputFile) {
        final int nInput = vertices.size();
        final Set<TEdge> result = new HashSet<TEdge>(Math.max(16, nInput * 3));
        if (nInput < 2) {
            return result;
        }
        if (nInput == 2) {
            result.add(new TEdge(vertices.get(0), vertices.get(1)));
            return result;
        }

        // Copy & sort input vertex indices by (x, y) ascending
        final Integer[] order = new Integer[nInput];
        for (int i = 0; i < nInput; i++) {
            order[i] = Integer.valueOf(i);
        }
        Arrays.sort(order, (i1, i2) -> {
            KVector v1 = vertices.get(i1.intValue());
            KVector v2 = vertices.get(i2.intValue());
            int c = Double.compare(v1.x, v2.x);
            return c != 0 ? c : Double.compare(v1.y, v2.y);
        });

        // Deduplicate coincident vertices while linking duplicates to their representative
        final KVector[] uniqueVecs = new KVector[nInput + 3];
        final double[] vx = new double[nInput + 3];
        final double[] vy = new double[nInput + 3];
        int n = 0;

        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;

        for (int i = 0; i < nInput; i++) {
            KVector v = vertices.get(order[i].intValue());
            if (n > 0 && Math.abs(v.x - vx[n - 1]) < 1e-9 && Math.abs(v.y - vy[n - 1]) < 1e-9) {
                if (v != uniqueVecs[n - 1]) {
                    result.add(new TEdge(uniqueVecs[n - 1], v));
                }
                continue;
            }
            uniqueVecs[n] = v;
            vx[n] = v.x;
            vy[n] = v.y;
            if (v.x < minX) minX = v.x;
            if (v.y < minY) minY = v.y;
            if (v.x > maxX) maxX = v.x;
            if (v.y > maxY) maxY = v.y;
            n++;
        }

        if (n < 2) {
            return result;
        }
        if (n == 2) {
            result.add(new TEdge(uniqueVecs[0], uniqueVecs[1]));
            return result;
        }

        // Construct super-triangle vertices at indices n, n+1, n+2
        final double sizeX = maxX - minX;
        final double sizeY = maxY - minY;
        final double wiggle = Math.max(50.0, Math.max(sizeX, sizeY) * 2.0 + 50.0);
        final int s0 = n, s1 = n + 1, s2 = n + 2;
        vx[s0] = minX - wiggle;
        vy[s0] = minY - sizeX - wiggle;
        vx[s1] = minX - wiggle;
        vy[s1] = maxY + sizeX + wiggle;
        vx[s2] = maxX + sizeY * 0.5 + wiggle;
        vy[s2] = minY + sizeY * 0.5;

        // Flat triangle storage
        int triCap = Math.max(64, n * 4);
        int[] ta = new int[triCap];
        int[] tb = new int[triCap];
        int[] tc = new int[triCap];
        double[] tcx = new double[triCap];
        double[] tcy = new double[triCap];
        double[] trThreshSq = new double[triCap];
        double[] tMaxX = new double[triCap];

        int[] active = new int[triCap];
        int activeLen = 0;
        int[] completed = new int[triCap];
        int completedLen = 0;
        int triCount = 0;

        int[] badTris = new int[64];
        int[] polyU = new int[128];
        int[] polyV = new int[128];

        // Add super-triangle (index 0)
        ta[0] = s0; tb[0] = s1; tc[0] = s2;
        computeCircumcircle(0, vx, vy, ta, tb, tc, tcx, tcy, trThreshSq, tMaxX);
        triCount = 1;
        active[activeLen++] = 0;

        final double fuzz = InternalProperties.FUZZINESS;

        for (int p = 0; p < n; p++) {
            final double px = vx[p];
            final double py = vy[p];
            int badCount = 0;

            int aIdx = 0;
            while (aIdx < activeLen) {
                int t = active[aIdx];
                if (tMaxX[t] < px) {
                    // Triangle circumcircle lies completely to the left of px; retire permanently!
                    if (completedLen >= completed.length) {
                        completed = growInt(completed, completed.length * 2);
                    }
                    completed[completedLen++] = t;
                    active[aIdx] = active[--activeLen];
                    continue;
                }

                double dx = px - tcx[t];
                double dy = py - tcy[t];
                double distSq = dx * dx + dy * dy;
                if (distSq < trThreshSq[t]) {
                    if (badCount >= badTris.length) {
                        badTris = growInt(badTris, badTris.length * 2);
                    }
                    badTris[badCount++] = t;
                    active[aIdx] = active[--activeLen];
                    continue;
                }
                aIdx++;
            }

            // Extract boundary polygon of badTris (edges appearing exactly once among badTris)
            int maxEdges = badCount * 3;
            if (maxEdges > polyU.length) {
                int newCap = Math.max(maxEdges, polyU.length * 2);
                polyU = new int[newCap];
                polyV = new int[newCap];
            }
            int edgeCount = 0;
            for (int i = 0; i < badCount; i++) {
                int t = badTris[i];
                int v0 = ta[t], v1 = tb[t], v2 = tc[t];
                polyU[edgeCount] = v0; polyV[edgeCount] = v1; edgeCount++;
                polyU[edgeCount] = v1; polyV[edgeCount] = v2; edgeCount++;
                polyU[edgeCount] = v2; polyV[edgeCount] = v0; edgeCount++;
            }

            // Cancel shared interior edges (appear twice with opposite or same endpoints)
            for (int i = 0; i < edgeCount; i++) {
                int u1 = polyU[i];
                if (u1 == -1) continue;
                int v1 = polyV[i];
                for (int j = i + 1; j < edgeCount; j++) {
                    int u2 = polyU[j];
                    if (u2 == -1) continue;
                    int v2 = polyV[j];
                    if ((u1 == u2 && v1 == v2) || (u1 == v2 && v1 == u2)) {
                        polyU[i] = -1;
                        polyU[j] = -1;
                        break;
                    }
                }
            }

            // Create new triangles connecting p to each surviving boundary edge
            for (int i = 0; i < edgeCount; i++) {
                int u = polyU[i];
                if (u == -1) continue;
                int v = polyV[i];

                if (triCount >= triCap) {
                    int nextCap = triCap * 2;
                    ta = growInt(ta, nextCap);
                    tb = growInt(tb, nextCap);
                    tc = growInt(tc, nextCap);
                    tcx = growDbl(tcx, nextCap);
                    tcy = growDbl(tcy, nextCap);
                    trThreshSq = growDbl(trThreshSq, nextCap);
                    tMaxX = growDbl(tMaxX, nextCap);
                    triCap = nextCap;
                }
                int nt = triCount++;
                ta[nt] = p;
                tb[nt] = u;
                tc[nt] = v;
                if (computeCircumcircleWithFuzz(nt, vx, vy, ta, tb, tc, tcx, tcy, trThreshSq, tMaxX, fuzz)) {
                    if (activeLen >= active.length) {
                        active = growInt(active, active.length * 2);
                    }
                    active[activeLen++] = nt;
                }
            }
        }

        // Collect unique undirected edges not touching super-triangle vertices (>= n)
        for (int pass = 0; pass < 2; pass++) {
            int[] list = (pass == 0) ? completed : active;
            int len = (pass == 0) ? completedLen : activeLen;
            for (int i = 0; i < len; i++) {
                int t = list[i];
                int a = ta[t], b = tb[t], c = tc[t];
                if (a < n && b < n) {
                    result.add(new TEdge(uniqueVecs[a], uniqueVecs[b]));
                }
                if (b < n && c < n) {
                    result.add(new TEdge(uniqueVecs[b], uniqueVecs[c]));
                }
                if (c < n && a < n) {
                    result.add(new TEdge(uniqueVecs[c], uniqueVecs[a]));
                }
            }
        }

        // Fallback for collinear inputs where all triangles touched super-triangle corners
        if (result.size() < n - 1) {
            for (int i = 0; i < n - 1; i++) {
                result.add(new TEdge(uniqueVecs[i], uniqueVecs[i + 1]));
            }
        }

        return result;
    }

    private static void computeCircumcircle(final int t, final double[] vx, final double[] vy,
            final int[] ta, final int[] tb, final int[] tc,
            final double[] tcx, final double[] tcy, final double[] trThreshSq, final double[] tMaxX) {
        computeCircumcircleWithFuzz(t, vx, vy, ta, tb, tc, tcx, tcy, trThreshSq, tMaxX,
                InternalProperties.FUZZINESS);
    }

    private static boolean computeCircumcircleWithFuzz(final int t, final double[] vx, final double[] vy,
            final int[] ta, final int[] tb, final int[] tc,
            final double[] tcx, final double[] tcy, final double[] trThreshSq, final double[] tMaxX,
            final double fuzz) {
        final int a = ta[t], b = tb[t], c = tc[t];
        final double ax = vx[a], ay = vy[a];
        final double bx = vx[b], by = vy[b];
        final double cx = vx[c], cy = vy[c];

        final double abx = bx - ax, aby = by - ay;
        final double acx = cx - ax, acy = cy - ay;
        final double bcx = cx - bx, bcy = cy - by;
        final double g = 2.0 * (abx * bcy - aby * bcx);
        if (Math.abs(g) < 1e-12) {
            return false;
        }
        final double e = abx * (ax + bx) + aby * (ay + by);
        final double f = acx * (ax + cx) + acy * (ay + cy);
        final double px = (acy * e - aby * f) / g;
        final double py = (abx * f - acx * e) / g;
        final double dx = ax - px, dy = ay - py;
        final double r = Math.sqrt(dx * dx + dy * dy);
        final double rFuzz = Math.max(0.0, r - fuzz);

        tcx[t] = px;
        tcy[t] = py;
        trThreshSq[t] = rFuzz * rFuzz;
        tMaxX[t] = px + r;
        return true;
    }

    private static int[] growInt(final int[] src, final int newCap) {
        int[] dst = new int[newCap];
        System.arraycopy(src, 0, dst, 0, src.length);
        return dst;
    }

    private static double[] growDbl(final double[] src, final int newCap) {
        double[] dst = new double[newCap];
        System.arraycopy(src, 0, dst, 0, src.length);
        return dst;
    }
}
