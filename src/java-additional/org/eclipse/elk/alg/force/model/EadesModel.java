/*******************************************************************************
 * Copyright (c) 2011, 2025 Kiel University and others.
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
package org.eclipse.elk.alg.force.model;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.eclipse.elk.alg.force.graph.FBendpoint;
import org.eclipse.elk.alg.force.graph.FEdge;
import org.eclipse.elk.alg.force.graph.FGraph;
import org.eclipse.elk.alg.force.graph.FLabel;
import org.eclipse.elk.alg.force.graph.FNode;
import org.eclipse.elk.alg.force.graph.FParticle;
import org.eclipse.elk.alg.force.options.ForceOptions;
import org.eclipse.elk.core.math.KVector;
import org.eclipse.elk.core.util.IElkProgressMonitor;

/**
 * High-performance SoA + Barnes-Hut Quadtree Eades spring-embedder force model.
 */
public final class EadesModel extends AbstractForceModel {

    private static final double ZERO_FACTOR = 100;

    private int maxIterations = ForceOptions.ITERATIONS.getDefault();
    private double springLength = ForceOptions.SPACING_NODE_NODE.getDefault();
    private double repulsionFactor = ForceOptions.REPULSION.getDefault();

    @Override
    protected void initialize(final FGraph graph) {
        super.initialize(graph);
        maxIterations = graph.getProperty(ForceOptions.ITERATIONS);
        springLength = Math.max(1e-3, graph.getProperty(ForceOptions.SPACING_NODE_NODE).doubleValue());
        repulsionFactor = graph.getProperty(ForceOptions.REPULSION).doubleValue();
    }

    @Override
    protected boolean moreIterations(final int count) {
        return count < maxIterations;
    }

    @Override
    protected boolean runFastLayout(final FGraph fgraph, final IElkProgressMonitor monitor) {
        final List<FNode> nodes = fgraph.getNodes();
        final List<FLabel> labels = fgraph.getLabels();
        final List<FBendpoint> bends = fgraph.getBendpoints();
        if (!labels.isEmpty() || !bends.isEmpty()) {
            return false;
        }
        final int n = nodes.size();
        if (n <= 1) {
            return true;
        }

        final double[] px = new double[n];
        final double[] py = new double[n];
        final double[] dx = new double[n];
        final double[] dy = new double[n];
        final double[] rad = new double[n];
        final double[] prio = new double[n];

        for (int i = 0; i < n; i++) {
            FNode v = nodes.get(i);
            v.id = i;
            KVector pos = v.getPosition();
            px[i] = pos.x;
            py[i] = pos.y;
            rad[i] = v.getRadius();
            prio[i] = v.getProperty(ForceOptions.PRIORITY);
        }

        final List<FEdge> edges = fgraph.getEdges();
        final int m = edges.size();
        final int[] eu = new int[m];
        final int[] ev = new int[m];
        final double[] ew = new double[m];
        int eCount = 0;
        for (int i = 0; i < m; i++) {
            FEdge e = edges.get(i);
            int u = e.getSource().id;
            int v = e.getTarget().id;
            if (u != v) {
                eu[eCount] = u;
                ev[eCount] = v;
                ew[eCount] = e.getProperty(ForceOptions.PRIORITY);
                eCount++;
            }
        }

        final double rep = this.repulsionFactor;
        final double sLen = this.springLength;
        final double bound = this.dispBound;
        final Random rng = getRandom();
        final boolean useBarnesHut = (n > BARNES_HUT_THRESHOLD);
        final BarnesHutTree tree = useBarnesHut ? new BarnesHutTree(n) : null;
        final int[] bhStack = useBarnesHut ? new int[256] : null;

        for (int iter = 0; iter < maxIterations && !monitor.isCanceled(); iter++) {
            Arrays.fill(dx, 0.0);
            Arrays.fill(dy, 0.0);

            if (!useBarnesHut) {
                for (int i = 0; i < n; i++) {
                    double xi = px[i], yi = py[i], ri = rad[i], pi = prio[i];
                    double dxi = dx[i], dyi = dy[i];
                    for (int j = i + 1; j < n; j++) {
                        double rx = px[j] - xi;
                        double ry = py[j] - yi;
                        if (rx == 0.0 && ry == 0.0) {
                            rx = (rng.nextDouble() - 0.5) * 0.1;
                            ry = (rng.nextDouble() - 0.5) * 0.1;
                            if (rx == 0.0) rx = 0.01;
                        }
                        double len = Math.sqrt(rx * rx + ry * ry);
                        double d = len - ri - rad[j];
                        double baseRep = (d > 0.0) ? (rep / (d * d)) : (rep * ZERO_FACTOR);
                        double scale = baseRep / len;
                        dx[j] += rx * (scale * pi);
                        dy[j] += ry * (scale * pi);
                        dxi -= rx * (scale * prio[j]);
                        dyi -= ry * (scale * prio[j]);
                    }
                    dx[i] = dxi;
                    dy[i] = dyi;
                }
            } else {
                tree.build(n, px, py, prio, rad);
                final int[] c0 = tree.child0, c1 = tree.child1, c2 = tree.child2, c3 = tree.child3;
                final int[] leaf = tree.leafParticle;
                final double[] comX = tree.comX, comY = tree.comY, mass = tree.mass;
                final double[] hs = tree.halfSize, effR = tree.effRadius;

                for (int i = 0; i < n; i++) {
                    final double xi = px[i], yi = py[i], ri = rad[i];
                    double accX = 0.0, accY = 0.0;
                    int sp = 0;
                    bhStack[sp++] = 0;

                    while (sp > 0) {
                        int cell = bhStack[--sp];
                        double mCell = mass[cell];
                        if (mCell <= 0.0) continue;

                        int lp = leaf[cell];
                        int ch0 = c0[cell], ch1 = c1[cell], ch2 = c2[cell], ch3 = c3[cell];
                        boolean isLeaf = (ch0 == -1 && ch1 == -1 && ch2 == -1 && ch3 == -1);
                        if (isLeaf && lp == i) continue;

                        double rx = xi - comX[cell];
                        double ry = yi - comY[cell];
                        double distSq = rx * rx + ry * ry;
                        double cellWidth = hs[cell] * 2.0;

                        if (isLeaf || (cellWidth * cellWidth < BARNES_HUT_THETA_SQ * distSq)) {
                            if (distSq == 0.0) {
                                rx = (rng.nextDouble() - 0.5) * 0.1;
                                ry = (rng.nextDouble() - 0.5) * 0.1;
                                if (rx == 0.0) rx = 0.01;
                                distSq = rx * rx + ry * ry;
                            }
                            double len = Math.sqrt(distSq);
                            double d = len - ri - effR[cell];
                            double baseRep = (d > 0.0) ? (rep / (d * d)) : (rep * ZERO_FACTOR);
                            double scale = (baseRep * mCell) / len;
                            accX += rx * scale;
                            accY += ry * scale;
                        } else {
                            if (sp + 4 >= bhStack.length) continue;
                            if (ch0 != -1) bhStack[sp++] = ch0;
                            if (ch1 != -1) bhStack[sp++] = ch1;
                            if (ch2 != -1) bhStack[sp++] = ch2;
                            if (ch3 != -1) bhStack[sp++] = ch3;
                        }
                    }
                    dx[i] = accX;
                    dy[i] = accY;
                }
            }

            // Subtract pair repulsion on connected edges (Eades uses either attraction OR repulsion, not both)
            // and apply Eades logarithmic spring force
            for (int e = 0; e < eCount; e++) {
                int u = eu[e];
                int v = ev[e];
                double rx = px[v] - px[u];
                double ry = py[v] - py[u];
                double distSq = rx * rx + ry * ry;
                if (distSq > 0.0) {
                    double len = Math.sqrt(distSq);
                    double d = len - rad[u] - rad[v];
                    double repRemove = (d > 0.0) ? (rep / (d * d)) : (rep * ZERO_FACTOR);
                    double attVal = attractive(Math.max(0.0, d), sLen) * ew[e];
                    double onV = (-repRemove * prio[u] - attVal) / len;
                    double onU = (-repRemove * prio[v] - attVal) / len;
                    dx[v] += rx * onV;
                    dy[v] += ry * onV;
                    dx[u] -= rx * onU;
                    dy[u] -= ry * onU;
                }
            }

            double maxMoveSq = 0.0;
            for (int i = 0; i < n; i++) {
                double mx = dx[i], my = dy[i];
                if (mx > bound) mx = bound;
                else if (mx < -bound) mx = -bound;
                if (my > bound) my = bound;
                else if (my < -bound) my = -bound;
                px[i] += mx;
                py[i] += my;
                double mSq = mx * mx + my * my;
                if (mSq > maxMoveSq) maxMoveSq = mSq;
            }
            if (maxMoveSq < 1e-6 && iter > 10) {
                break;
            }
        }

        for (int i = 0; i < n; i++) {
            KVector pos = nodes.get(i).getPosition();
            pos.x = px[i];
            pos.y = py[i];
        }
        return true;
    }

    @Override
    protected KVector calcDisplacement(final FParticle forcer, final FParticle forcee) {
        avoidSamePosition(getRandom(), forcer, forcee);

        KVector displacement = forcee.getPosition().clone().sub(forcer.getPosition());
        double length = displacement.length();
        double d = Math.max(0, length - forcer.getRadius() - forcee.getRadius());

        double force;
        int connection = getGraph().getConnection(forcer, forcee);
        if (connection > 0) {
            force = -attractive(d, springLength) * connection;
        } else {
            force = repulsive(d, repulsionFactor) * forcer.getProperty(ForceOptions.PRIORITY);
        }

        displacement.scale(force / length);
        return displacement;
    }

    private static double repulsive(final double d, final double r) {
        if (d > 0) {
            return r / (d * d);
        } else {
            return r * ZERO_FACTOR;
        }
    }

    public static double attractive(final double d, final double s) {
        if (d > 0) {
            return Math.log(d / s);
        } else {
            return -ZERO_FACTOR;
        }
    }
}
