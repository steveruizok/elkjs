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
package org.eclipse.elk.alg.layered.p3order.counting;

import java.util.List;

import org.eclipse.elk.alg.layered.graph.LEdge;
import org.eclipse.elk.alg.layered.graph.LNode;
import org.eclipse.elk.alg.layered.graph.LPort;
import org.eclipse.elk.alg.layered.graph.Layer;
import org.eclipse.elk.core.options.PortSide;

/**
 * Zero-allocation primitive-array hyperedge crossings counter (Spönemann et al., DIAGRAMS 2014).
 *
 * Replaces per-call HashMap<LPort, Hyperedge>, LinkedHashSet<Hyperedge>, ArrayList<LPort>,
 * Hyperedge[], and HyperedgeCorner[] object allocations with reusable flat int[] buffers,
 * epoch-stamped port lookup, O(alpha(N)) union-find bound aggregation, and in-place primitive sorting.
 */
public class HyperedgeCrossingsCounter {

    private final int[] portPos;

    // Epoch-stamped port -> hyperedge index table (sized to portPos.length)
    private final int[] portStamp;
    private final int[] portToHe;
    private int currentEpoch = 0;

    // Union-find & hyperedge bounding intervals
    private int[] heParent = new int[32];
    private int[] rawUl = new int[32];
    private int[] rawLl = new int[32];
    private int[] rawUr = new int[32];
    private int[] rawLr = new int[32];

    // Compacted & sorted hyperedge buffers
    private int[] heUl = new int[32];
    private int[] heLl = new int[32];
    private int[] heUr = new int[32];
    private int[] heLr = new int[32];
    private int[] heOrder = new int[32];
    private int[] heOrderTmp = new int[32];

    // Target coordinate compression & Fenwick/segment tree buffers
    private int[] compressBuf = new int[64];
    private int[] bitBuf = new int[64];

    // Corner buffers (capacity >= 2 * heCount)
    private int[] cPos = new int[64];
    private int[] cOpp = new int[64];
    private int[] cHe = new int[64];
    private int[] cType = new int[64]; // 0 = UPPER, 1 = LOWER
    private int[] cOrder = new int[64];
    private int[] cOrderTmp = new int[64];

    public HyperedgeCrossingsCounter(final int[] inLayerEdgeCount,
            final boolean[] hasNorthSouthPorts, final int[] portPos) {
        this.portPos = portPos;
        this.portStamp = new int[portPos.length];
        this.portToHe = new int[portPos.length];
    }

    private void ensureRawCapacity(final int needed) {
        if (needed > heParent.length) {
            int cap = Math.max(needed, heParent.length * 2);
            heParent = copyGrow(heParent, cap);
            rawUl = copyGrow(rawUl, cap);
            rawLl = copyGrow(rawLl, cap);
            rawUr = copyGrow(rawUr, cap);
            rawLr = copyGrow(rawLr, cap);
        }
    }

    private void ensureCompactedCapacity(final int heCount) {
        if (heCount > heUl.length) {
            int cap = Math.max(heCount, heUl.length * 2);
            heUl = new int[cap];
            heLl = new int[cap];
            heUr = new int[cap];
            heLr = new int[cap];
            heOrder = new int[cap];
            heOrderTmp = new int[cap];
        }
        int corners = heCount * 2;
        if (corners > cPos.length) {
            int cap = Math.max(corners, cPos.length * 2);
            cPos = new int[cap];
            cOpp = new int[cap];
            cHe = new int[cap];
            cType = new int[cap];
            cOrder = new int[cap];
            cOrderTmp = new int[cap];
        }
    }

    private static int[] copyGrow(final int[] src, final int newCap) {
        int[] dst = new int[newCap];
        System.arraycopy(src, 0, dst, 0, src.length);
        return dst;
    }

    private int findRoot(int x) {
        int p = heParent[x];
        if (p == x) {
            return x;
        }
        int root = x;
        while (heParent[root] != root) {
            root = heParent[root];
        }
        while (x != root) {
            int next = heParent[x];
            heParent[x] = root;
            x = next;
        }
        return root;
    }

    public int countCrossings(final LNode[] leftLayer, final LNode[] rightLayer) {
        if (leftLayer.length == 0 || rightLayer.length == 0) {
            return 0;
        }

        final int[] pPos = this.portPos;

        // 1. Assign index values to ports of leftLayer (N - E - S - W)
        int sourceCount = 0;
        for (int nIdx = 0, nLen = leftLayer.length; nIdx < nLen; nIdx++) {
            final LNode node = leftLayer[nIdx];
            final Layer nodeLayer = node.getLayer();
            final List<LPort> ports = node.getPorts();
            for (int pIdx = 0, pLen = ports.size(); pIdx < pLen; pIdx++) {
                final LPort port = ports.get(pIdx);
                final List<LEdge> outEdges = port.getOutgoingEdges();
                boolean hasBetween = false;
                for (int eIdx = 0, eLen = outEdges.size(); eIdx < eLen; eIdx++) {
                    if (nodeLayer != outEdges.get(eIdx).getTarget().getNode().getLayer()) {
                        hasBetween = true;
                        break;
                    }
                }
                if (hasBetween) {
                    pPos[port.id] = sourceCount++;
                }
            }
        }

        if (sourceCount == 0) {
            return 0;
        }

        // 2. Assign index values to ports of rightLayer
        int targetCount = 0;
        for (int nIdx = 0, nLen = rightLayer.length; nIdx < nLen; nIdx++) {
            final LNode node = rightLayer[nIdx];
            final Layer nodeLayer = node.getLayer();
            final List<LPort> ports = node.getPorts();
            final int pLen = ports.size();

            int northInputPorts = 0;
            for (int pIdx = 0; pIdx < pLen; pIdx++) {
                final LPort port = ports.get(pIdx);
                if (port.getSide() == PortSide.NORTH) {
                    final List<LEdge> inEdges = port.getIncomingEdges();
                    for (int eIdx = 0, eLen = inEdges.size(); eIdx < eLen; eIdx++) {
                        if (nodeLayer != inEdges.get(eIdx).getSource().getNode().getLayer()) {
                            northInputPorts++;
                            break;
                        }
                    }
                } else {
                    break;
                }
            }

            int otherInputPorts = 0;
            for (int pIdx = pLen - 1; pIdx >= 0; pIdx--) {
                final LPort port = ports.get(pIdx);
                final List<LEdge> inEdges = port.getIncomingEdges();
                boolean hasBetween = false;
                for (int eIdx = 0, eLen = inEdges.size(); eIdx < eLen; eIdx++) {
                    if (nodeLayer != inEdges.get(eIdx).getSource().getNode().getLayer()) {
                        hasBetween = true;
                        break;
                    }
                }
                if (hasBetween) {
                    if (port.getSide() == PortSide.NORTH) {
                        pPos[port.id] = targetCount++;
                    } else {
                        pPos[port.id] = targetCount + northInputPorts + otherInputPorts;
                        otherInputPorts++;
                    }
                }
            }
            targetCount += otherInputPorts;
        }

        // 3. Gather hyperedges via epoch-stamped union-find
        int epoch = ++currentEpoch;
        if (epoch <= 0) {
            for (int i = 0; i < portStamp.length; i++) {
                portStamp[i] = 0;
            }
            epoch = currentEpoch = 1;
        }

        final Layer rightLayerRef = rightLayer[0].getLayer();
        int rawCount = 0;

        for (int nIdx = 0, nLen = leftLayer.length; nIdx < nLen; nIdx++) {
            final LNode node = leftLayer[nIdx];
            final Layer nodeLayer = node.getLayer();
            final List<LPort> ports = node.getPorts();
            for (int pIdx = 0, pLen = ports.size(); pIdx < pLen; pIdx++) {
                final LPort sourcePort = ports.get(pIdx);
                final List<LEdge> outEdges = sourcePort.getOutgoingEdges();
                final int eLen = outEdges.size();
                if (eLen == 0) {
                    continue;
                }
                final int sId = sourcePort.id;
                final int sPos = pPos[sId];

                for (int eIdx = 0; eIdx < eLen; eIdx++) {
                    final LPort targetPort = outEdges.get(eIdx).getTarget();
                    final Layer targetLayer = targetPort.getNode().getLayer();
                    if (nodeLayer == targetLayer) {
                        continue;
                    }
                    final int tId = targetPort.id;
                    final boolean targetInRight = (targetLayer == rightLayerRef);
                    final int tPos = pPos[tId];

                    int sHe = (portStamp[sId] == epoch) ? findRoot(portToHe[sId]) : -1;
                    int tHe = (portStamp[tId] == epoch) ? findRoot(portToHe[tId]) : -1;

                    if (sHe == -1 && tHe == -1) {
                        ensureRawCapacity(rawCount + 1);
                        int h = rawCount++;
                        heParent[h] = h;
                        rawUl[h] = sPos;
                        rawLl[h] = sPos;
                        if (targetInRight) {
                            rawUr[h] = tPos;
                            rawLr[h] = tPos;
                        } else {
                            rawUr[h] = targetCount;
                            rawLr[h] = 0;
                        }
                        portStamp[sId] = epoch;
                        portToHe[sId] = h;
                        portStamp[tId] = epoch;
                        portToHe[tId] = h;
                    } else if (sHe == -1) {
                        if (sPos < rawUl[tHe]) rawUl[tHe] = sPos;
                        if (sPos > rawLl[tHe]) rawLl[tHe] = sPos;
                        portStamp[sId] = epoch;
                        portToHe[sId] = tHe;
                    } else if (tHe == -1) {
                        if (targetInRight) {
                            if (tPos < rawUr[sHe]) rawUr[sHe] = tPos;
                            if (tPos > rawLr[sHe]) rawLr[sHe] = tPos;
                        }
                        portStamp[tId] = epoch;
                        portToHe[tId] = sHe;
                    } else if (sHe != tHe) {
                        // Merge into smaller index to preserve deterministic encounter order
                        int keep = sHe < tHe ? sHe : tHe;
                        int drop = sHe < tHe ? tHe : sHe;
                        heParent[drop] = keep;
                        if (rawUl[drop] < rawUl[keep]) rawUl[keep] = rawUl[drop];
                        if (rawLl[drop] > rawLl[keep]) rawLl[keep] = rawLl[drop];
                        if (rawUr[drop] < rawUr[keep]) rawUr[keep] = rawUr[drop];
                        if (rawLr[drop] > rawLr[keep]) rawLr[keep] = rawLr[drop];
                    }
                }
            }
        }

        if (rawCount <= 1) {
            return 0;
        }

        // 4. Compact active hyperedge roots
        ensureCompactedCapacity(rawCount);
        int heCount = 0;
        for (int i = 0; i < rawCount; i++) {
            if (heParent[i] == i) {
                heUl[heCount] = rawUl[i];
                heLl[heCount] = rawLl[i];
                heUr[heCount] = rawUr[i];
                heLr[heCount] = rawLr[i];
                heOrder[heCount] = heCount;
                heCount++;
            }
        }

        if (heCount <= 1) {
            return 0;
        }

        // 5. Sort hyperedges by (upperLeft, upperRight, index)
        sortHyperedges(heCount);

        // 6. Count straight-line inversions of upperRight sequence using Fenwick tree
        final int maxUr = targetCount + 1;
        if (maxUr + 2 > bitBuf.length) {
            bitBuf = new int[Math.max(maxUr + 2, bitBuf.length * 2)];
        } else {
            for (int i = 0; i <= maxUr + 1; i++) {
                bitBuf[i] = 0;
            }
        }

        int crossings = 0;
        final int[] bit = bitBuf;
        for (int k = 0; k < heCount; k++) {
            final int ur = heUr[heOrder[k]];
            // Strict inversions: count previously inserted elements strictly greater than ur
            // Using Fenwick tree over reversed index: revIdx = (maxUr - ur) in [1 .. maxUr]
            final int revIdx = maxUr - ur;
            int qIdx = revIdx - 1;
            while (qIdx > 0) {
                crossings += bit[qIdx];
                qIdx -= qIdx & -qIdx;
            }
            int uIdx = revIdx;
            while (uIdx <= maxUr) {
                bit[uIdx]++;
                uIdx += uIdx & -uIdx;
            }
        }

        // 7. Count crossings from overlapping hyperedge intervals on the left side
        final int cornerCount = heCount * 2;
        for (int i = 0; i < heCount; i++) {
            int h = heOrder[i];
            int ul = heUl[h];
            int ll = heLl[h];
            int c0 = 2 * i;
            int c1 = c0 + 1;
            cPos[c0] = ul;
            cOpp[c0] = ll;
            cHe[c0] = i;
            cType[c0] = 0; // UPPER
            cOrder[c0] = c0;

            cPos[c1] = ll;
            cOpp[c1] = ul;
            cHe[c1] = i;
            cType[c1] = 1; // LOWER
            cOrder[c1] = c1;
        }
        sortCorners(cornerCount);

        int openHyperedges = 0;
        for (int i = 0; i < cornerCount; i++) {
            if (cType[cOrder[i]] == 0) {
                openHyperedges++;
            } else {
                openHyperedges--;
                crossings += openHyperedges;
            }
        }

        // 8. Count crossings from overlapping hyperedge intervals on the right side
        for (int i = 0; i < heCount; i++) {
            int h = heOrder[i];
            int ur = heUr[h];
            int lr = heLr[h];
            int c0 = 2 * i;
            int c1 = c0 + 1;
            cPos[c0] = ur;
            cOpp[c0] = lr;
            cHe[c0] = i;
            cType[c0] = 0; // UPPER
            cOrder[c0] = c0;

            cPos[c1] = lr;
            cOpp[c1] = ur;
            cHe[c1] = i;
            cType[c1] = 1; // LOWER
            cOrder[c1] = c1;
        }
        sortCorners(cornerCount);

        openHyperedges = 0;
        for (int i = 0; i < cornerCount; i++) {
            if (cType[cOrder[i]] == 0) {
                openHyperedges++;
            } else {
                openHyperedges--;
                crossings += openHyperedges;
            }
        }

        return crossings;
    }

    private int compareHe(final int a, final int b) {
        int d = heUl[a] - heUl[b];
        if (d != 0) return d;
        d = heUr[a] - heUr[b];
        if (d != 0) return d;
        return a - b;
    }

    private void sortHyperedges(final int n) {
        if (n <= 24) {
            final int[] ord = heOrder;
            for (int i = 1; i < n; i++) {
                int v = ord[i];
                int j = i - 1;
                while (j >= 0 && compareHe(ord[j], v) > 0) {
                    ord[j + 1] = ord[j];
                    j--;
                }
                ord[j + 1] = v;
            }
            return;
        }
        System.arraycopy(heOrder, 0, heOrderTmp, 0, n);
        mergeSortHe(heOrderTmp, heOrder, 0, n);
    }

    private void mergeSortHe(final int[] src, final int[] dst, final int lo, final int hi) {
        int len = hi - lo;
        if (len <= 16) {
            for (int i = lo + 1; i < hi; i++) {
                int v = dst[i];
                int j = i - 1;
                while (j >= lo && compareHe(dst[j], v) > 0) {
                    dst[j + 1] = dst[j];
                    j--;
                }
                dst[j + 1] = v;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        mergeSortHe(dst, src, lo, mid);
        mergeSortHe(dst, src, mid, hi);
        if (compareHe(src[mid - 1], src[mid]) <= 0) {
            System.arraycopy(src, lo, dst, lo, len);
            return;
        }
        int p = lo, q = mid;
        for (int k = lo; k < hi; k++) {
            if (q >= hi || (p < mid && compareHe(src[p], src[q]) <= 0)) {
                dst[k] = src[p++];
            } else {
                dst[k] = src[q++];
            }
        }
    }

    private int compareCorner(final int a, final int b) {
        int d = cPos[a] - cPos[b];
        if (d != 0) return d;
        d = cOpp[a] - cOpp[b];
        if (d != 0) return d;
        d = cHe[a] - cHe[b];
        if (d != 0) return d;
        return cType[a] - cType[b];
    }

    private void sortCorners(final int n) {
        if (n <= 24) {
            final int[] ord = cOrder;
            for (int i = 1; i < n; i++) {
                int v = ord[i];
                int j = i - 1;
                while (j >= 0 && compareCorner(ord[j], v) > 0) {
                    ord[j + 1] = ord[j];
                    j--;
                }
                ord[j + 1] = v;
            }
            return;
        }
        System.arraycopy(cOrder, 0, cOrderTmp, 0, n);
        mergeSortCorner(cOrderTmp, cOrder, 0, n);
    }

    private void mergeSortCorner(final int[] src, final int[] dst, final int lo, final int hi) {
        int len = hi - lo;
        if (len <= 16) {
            for (int i = lo + 1; i < hi; i++) {
                int v = dst[i];
                int j = i - 1;
                while (j >= lo && compareCorner(dst[j], v) > 0) {
                    dst[j + 1] = dst[j];
                    j--;
                }
                dst[j + 1] = v;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        mergeSortCorner(dst, src, lo, mid);
        mergeSortCorner(dst, src, mid, hi);
        if (compareCorner(src[mid - 1], src[mid]) <= 0) {
            System.arraycopy(src, lo, dst, lo, len);
            return;
        }
        int p = lo, q = mid;
        for (int k = lo; k < hi; k++) {
            if (q >= hi || (p < mid && compareCorner(src[p], src[q]) <= 0)) {
                dst[k] = src[p++];
            } else {
                dst[k] = src[q++];
            }
        }
    }
}
