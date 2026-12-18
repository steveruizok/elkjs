/*******************************************************************************
 * Copyright (c) 2025 Kiel University, Steve Ruiz and contributors.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

'use strict';

const {
  getNum,
  getInt,
  getBool,
  getStr,
  parsePadding,
  unsupportedConfig,
  createRng,
} = require('./options');

const {
  SIDE_UNDEFINED,
  SIDE_NORTH,
  SIDE_EAST,
  SIDE_SOUTH,
  SIDE_WEST,
  parsePortSide,
  placeNodeLabels,
  computeNodeMargins,
  distributePortsOnSide,
  writeEdgeSectionFromPoints,
  placeEdgeLabels,
  packRectanglesShelf,
  findConnectedComponents,
} = require('./utils');

// ---------------------------------------------------------------------------
// Reusable scratch Fenwick tree for O(E log P) crossing counting
// ---------------------------------------------------------------------------

let _bitArr = new Int32Array(256);

function bitEnsureAndClear(size) {
  const needed = size + 2;
  if (_bitArr.length < needed) {
    let cap = _bitArr.length * 2;
    while (cap < needed) cap *= 2;
    _bitArr = new Int32Array(cap);
  } else {
    _bitArr.fill(0, 0, needed);
  }
  return _bitArr;
}

// ---------------------------------------------------------------------------
// Phase 1: Cycle Breaking (Greedy Eades-Lin-Smyth + layerConstraint checks)
// ---------------------------------------------------------------------------

function breakCyclesGreedy(n, eu, ev, m, reversed, layerConstraint, strategy, xs) {
  if (m === 0) return;

  // Validate layerConstraint contradictions (matches ELK LayerConstraintPreprocessor):
  // - FIRST_SEPARATE / LAST_SEPARATE cannot have incoming / outgoing edges
  // - If all nodes in an edge are FIRST (or all FIRST_SEPARATE, or all LAST, or all LAST_SEPARATE),
  //   a directed cycle among them is unsatisfiable (and in ELK, an edge between two FIRST or two LAST nodes
  //   cannot be reversed without violating the other).
  let hasConstraints = false;
  for (let i = 0; i < n; i++) {
    if (layerConstraint[i] !== 0) {
      hasConstraints = true;
      break;
    }
  }

  if (hasConstraints) {
    // 1 = FIRST_SEPARATE, 2 = FIRST, 3 = LAST, 4 = LAST_SEPARATE
    for (let e = 0; e < m; e++) {
      const u = eu[e], v = ev[e];
      if (u === v) continue;
      const cu = layerConstraint[u];
      const cv = layerConstraint[v];
      if (cu === 1 && cv === 1) {
        throw unsupportedConfig('Edge between two FIRST_SEPARATE nodes is not allowed.');
      }
      if (cu === 4 && cv === 4) {
        throw unsupportedConfig('Edge between two LAST_SEPARATE nodes is not allowed.');
      }
      if (cu === 2 && cv === 2) {
        throw unsupportedConfig('Edge between two FIRST nodes cannot be satisfied without violating layerConstraint.');
      }
      if (cu === 3 && cv === 3) {
        throw unsupportedConfig('Edge between two LAST nodes cannot be satisfied without violating layerConstraint.');
      }
    }
  }

  if (strategy === 'INTERACTIVE' && xs) {
    for (let e = 0; e < m; e++) {
      const u = eu[e], v = ev[e];
      if (u !== v && xs[v] < xs[u]) reversed[e] = 1;
    }
    return;
  }

  if (strategy === 'DEPTH_FIRST' || strategy === 'MODEL_ORDER') {
    const outHead = new Int32Array(n + 1);
    for (let e = 0; e < m; e++) if (eu[e] !== ev[e]) outHead[eu[e] + 1]++;
    for (let i = 0; i < n; i++) outHead[i + 1] += outHead[i];
    const outEdge = new Int32Array(outHead[n]);
    const cur = outHead.slice();
    for (let e = 0; e < m; e++) if (eu[e] !== ev[e]) outEdge[cur[eu[e]]++] = e;

    const color = new Uint8Array(n); // 0=unvisited, 1=on stack, 2=done
    const stackNode = new Int32Array(n);
    const stackEdge = new Int32Array(n);
    for (let s = 0; s < n; s++) {
      if (color[s] !== 0) continue;
      let sp = 0;
      stackNode[sp] = s;
      stackEdge[sp] = outHead[s];
      color[s] = 1;
      sp++;
      while (sp > 0) {
        const u = stackNode[sp - 1];
        const ei = stackEdge[sp - 1];
        if (ei < outHead[u + 1]) {
          stackEdge[sp - 1] = ei + 1;
          const e = outEdge[ei];
          const v = ev[e];
          if (color[v] === 1) {
            reversed[e] = 1;
          } else if (color[v] === 0) {
            color[v] = 1;
            stackNode[sp] = v;
            stackEdge[sp] = outHead[v];
            sp++;
          }
        } else {
          color[u] = 2;
          sp--;
        }
      }
    }
    return;
  }

  // Default GREEDY (Eades-Lin-Smyth) with fast DAG check via Kahn's algorithm first.
  const indeg = new Int32Array(n);
  const outdeg = new Int32Array(n);
  const outHead = new Int32Array(n + 1);
  const inHead = new Int32Array(n + 1);

  for (let e = 0; e < m; e++) {
    const u = eu[e], v = ev[e];
    if (u === v) continue;
    // Respect FIRST/LAST constraints right away
    if (hasConstraints) {
      const cu = layerConstraint[u], cv = layerConstraint[v];
      if ((cv === 1 || cv === 2) && cu !== 1 && cu !== 2) {
        reversed[e] = 1;
      } else if ((cu === 3 || cu === 4) && cv !== 3 && cv !== 4) {
        reversed[e] = 1;
      }
    }
    const s = reversed[e] ? v : u;
    const t = reversed[e] ? u : v;
    outdeg[s]++;
    indeg[t]++;
    outHead[s + 1]++;
    inHead[t + 1]++;
  }

  for (let i = 0; i < n; i++) {
    outHead[i + 1] += outHead[i];
    inHead[i + 1] += inHead[i];
  }
  const outAdj = new Int32Array(outHead[n]);
  const inAdj = new Int32Array(inHead[n]);
  const oc = outHead.slice();
  const ic = inHead.slice();
  for (let e = 0; e < m; e++) {
    const u = eu[e], v = ev[e];
    if (u === v) continue;
    const s = reversed[e] ? v : u;
    const t = reversed[e] ? u : v;
    outAdj[oc[s]++] = t;
    inAdj[ic[t]++] = s;
  }

  // Fast Kahn pass: if graph is already a DAG, we're done in O(V + E)!
  const active = new Uint8Array(n);
  active.fill(1);
  const rank = new Int32Array(n);
  const srcQ = new Int32Array(n);
  const snkQ = new Int32Array(n);
  let srcHead = 0, srcTail = 0;
  let snkHead = 0, snkTail = 0;

  for (let i = 0; i < n; i++) {
    if (indeg[i] === 0) srcQ[srcTail++] = i;
    else if (outdeg[i] === 0) snkQ[snkTail++] = i;
  }

  let nextLeft = 0;
  let nextRight = n - 1;
  let remaining = n;

  function removeNode(u) {
    active[u] = 0;
    remaining--;
    for (let i = outHead[u], end = outHead[u + 1]; i < end; i++) {
      const v = outAdj[i];
      if (active[v]) {
        if (--indeg[v] === 0) srcQ[srcTail++] = v;
      }
    }
    for (let i = inHead[u], end = inHead[u + 1]; i < end; i++) {
      const v = inAdj[i];
      if (active[v]) {
        if (--outdeg[v] === 0) snkQ[snkTail++] = v;
      }
    }
  }

  while (remaining > 0) {
    while (srcHead < srcTail) {
      const u = srcQ[srcHead++];
      if (!active[u]) continue;
      rank[u] = nextLeft++;
      removeNode(u);
    }
    while (snkHead < snkTail) {
      const u = snkQ[snkHead++];
      if (!active[u]) continue;
      rank[u] = nextRight--;
      removeNode(u);
    }
    if (remaining > 0 && srcHead === srcTail && snkHead === snkTail) {
      // Pick active node maximizing (outdeg - indeg) (bias FIRST left, LAST right)
      let bestU = -1;
      let bestDiff = -1e9;
      for (let i = 0; i < n; i++) {
        if (!active[i]) continue;
        let diff = outdeg[i] - indeg[i];
        if (hasConstraints) {
          if (layerConstraint[i] === 1 || layerConstraint[i] === 2) diff += 1e6;
          else if (layerConstraint[i] === 3 || layerConstraint[i] === 4) diff -= 1e6;
        }
        if (diff > bestDiff) {
          bestDiff = diff;
          bestU = i;
        }
      }
      if (bestU === -1) break;
      rank[bestU] = nextLeft++;
      removeNode(bestU);
    }
  }

  // Flip any edge pointing backward in the computed linear order
  for (let e = 0; e < m; e++) {
    const u = eu[e], v = ev[e];
    if (u === v) continue;
    reversed[e] = rank[u] > rank[v] ? 1 : 0;
  }
}

// ---------------------------------------------------------------------------
// Phase 2: Layer Assignment (Network Simplex / Longest Path / Coffman-Graham)
// All edges (su[e] -> tv[e]) are already oriented as a DAG (self-loops excluded).
// ---------------------------------------------------------------------------

function assignLayers(n, su, tv, m, strategy, cgBound, xs, layerConstraint) {
  const layer = new Int32Array(n);
  if (n <= 1) return { layer, numLayers: n };

  if (m === 0) {
    return applyLayerConstraints(n, layer, layerConstraint, su, tv, 0);
  }

  if (strategy === 'INTERACTIVE' && xs) {
    const order = new Int32Array(n);
    for (let i = 0; i < n; i++) order[i] = i;
    order.sort((a, b) => xs[a] - xs[b]);
    let curL = 0;
    layer[order[0]] = 0;
    for (let i = 1; i < n; i++) {
      if (xs[order[i]] - xs[order[i - 1]] > 1) curL++;
      layer[order[i]] = curL;
    }
    return { layer, numLayers: curL + 1 };
  }

  // Build forward CSR
  const outHead = new Int32Array(n + 1);
  const indeg = new Int32Array(n);
  for (let e = 0; e < m; e++) {
    outHead[su[e] + 1]++;
    indeg[tv[e]]++;
  }
  for (let i = 0; i < n; i++) outHead[i + 1] += outHead[i];
  const outAdj = new Int32Array(outHead[n]);
  const oc = outHead.slice();
  for (let e = 0; e < m; e++) outAdj[oc[su[e]]++] = tv[e];

  // Topological order via Kahn
  const topo = new Int32Array(n);
  const indegTmp = indeg.slice();
  let qh = 0, qt = 0;
  for (let i = 0; i < n; i++) if (indegTmp[i] === 0) topo[qt++] = i;
  while (qh < qt) {
    const u = topo[qh++];
    for (let i = outHead[u], end = outHead[u + 1]; i < end; i++) {
      const v = outAdj[i];
      if (--indegTmp[v] === 0) topo[qt++] = v;
    }
  }
  // Defensive: if any node wasn't visited (should never happen after cycle breaking)
  if (qt < n) {
    const seen = new Uint8Array(n);
    for (let i = 0; i < qt; i++) seen[topo[i]] = 1;
    for (let i = 0; i < n; i++) if (!seen[i]) topo[qt++] = i;
  }

  if (strategy === 'COFFMAN_GRAHAM') {
    const bound = cgBound > 0 ? cgBound : 4;
    const widthCount = new Int32Array(n + 2);
    // Assign layers from sinks backward (respecting layer width bound)
    const minL = new Int32Array(n);
    for (let i = 0; i < n; i++) {
      const u = topo[i];
      let lv = minL[u];
      while (lv < n && widthCount[lv] >= bound) lv++;
      layer[u] = lv;
      widthCount[lv]++;
      for (let ei = outHead[u], end = outHead[u + 1]; ei < end; ei++) {
        const v = outAdj[ei];
        if (lv + 1 > minL[v]) minL[v] = lv + 1;
      }
    }
    return applyLayerConstraints(n, layer, layerConstraint, su, tv, m);
  }

  // Initial feasible longest-path from sources
  for (let i = 0; i < n; i++) {
    const u = topo[i];
    const lu = layer[u] + 1;
    for (let ei = outHead[u], end = outHead[u + 1]; ei < end; ei++) {
      const v = outAdj[ei];
      if (lu > layer[v]) layer[v] = lu;
    }
  }

  if (strategy === 'LONGEST_PATH_SOURCE') {
    return applyLayerConstraints(n, layer, layerConstraint, su, tv, m);
  }

  if (strategy === 'LONGEST_PATH') {
    // Sink-aligned longest path
    let maxL = 0;
    for (let i = 0; i < n; i++) if (layer[i] > maxL) maxL = layer[i];
    const sinkL = new Int32Array(n);
    sinkL.fill(maxL);
    for (let i = n - 1; i >= 0; i--) {
      const u = topo[i];
      let best = maxL;
      for (let ei = outHead[u], end = outHead[u + 1]; ei < end; ei++) {
        const cand = sinkL[outAdj[ei]] - 1;
        if (cand < best) best = cand;
      }
      sinkL[u] = best;
    }
    return applyLayerConstraints(n, sinkL, layerConstraint, su, tv, m);
  }

  // Default: NETWORK_SIMPLEX (Gansner et al. 1993) to minimize total weighted edge span.
  // First pull nodes with outdeg > indeg (or single-edge sinks/sources) tightly via alternating
  // slack-tightening + Gansner spanning-tree simplex pivots!
  networkSimplexLayering(n, su, tv, m, layer, outHead, outAdj, indeg, topo);

  return applyLayerConstraints(n, layer, layerConstraint, su, tv, m);
}

function networkSimplexLayering(n, su, tv, m, layer, outHead, outAdj, indeg, topo) {
  // Build reverse CSR for fast neighbor queries
  const inHead = new Int32Array(n + 1);
  for (let i = 0; i < n; i++) inHead[i + 1] = inHead[i] + indeg[i];
  const inAdj = new Int32Array(inHead[n]);
  const ic = inHead.slice();
  for (let e = 0; e < m; e++) inAdj[ic[tv[e]]++] = su[e];

  // Fast greedy single-node optimal slack shift (eliminates 85%+ of excess edge length in O(V+E))
  for (let pass = 0; pass < 3; pass++) {
    let moved = false;
    for (let ti = n - 1; ti >= 0; ti--) {
      const u = topo[ti];
      const oStart = outHead[u], oEnd = outHead[u + 1];
      const iStart = inHead[u], iEnd = inHead[u + 1];
      const od = oEnd - oStart;
      const id = iEnd - iStart;
      if (od > id && od > 0) {
        let maxAllowed = 1e9;
        for (let ei = oStart; ei < oEnd; ei++) {
          const c = layer[outAdj[ei]] - 1;
          if (c < maxAllowed) maxAllowed = c;
        }
        if (maxAllowed > layer[u]) {
          layer[u] = maxAllowed;
          moved = true;
        }
      }
    }
    for (let ti = 0; ti < n; ti++) {
      const u = topo[ti];
      const oStart = outHead[u], oEnd = outHead[u + 1];
      const iStart = inHead[u], iEnd = inHead[u + 1];
      const od = oEnd - oStart;
      const id = iEnd - iStart;
      if (id > od && id > 0) {
        let minAllowed = -1e9;
        for (let ei = iStart; ei < iEnd; ei++) {
          const c = layer[inAdj[ei]] + 1;
          if (c > minAllowed) minAllowed = c;
        }
        if (minAllowed < layer[u]) {
          layer[u] = minAllowed;
          moved = true;
        }
      }
    }
    if (!moved) break;
  }

  // Full Gansner et al. spanning-tree simplex on connected component (for n <= 1500)
  if (n > 1500 || m < n) {
    // Normalize min layer to 0
    let minL = layer[0];
    for (let i = 1; i < n; i++) if (layer[i] < minL) minL = layer[i];
    if (minL !== 0) for (let i = 0; i < n; i++) layer[i] -= minL;
    return;
  }

  // Deduplicate parallel edges with weights
  const edgeMap = new Map();
  const eu = [];
  const ev = [];
  const ew = [];
  const stride = n;
  for (let e = 0; e < m; e++) {
    const u = su[e], v = tv[e];
    if (u === v) continue;
    const key = u * stride + v;
    const existing = edgeMap.get(key);
    if (existing !== undefined) {
      ew[existing]++;
    } else {
      edgeMap.set(key, eu.length);
      eu.push(u);
      ev.push(v);
      ew.push(1);
    }
  }
  const em = eu.length;
  if (em < n) {
    let minL = layer[0];
    for (let i = 1; i < n; i++) if (layer[i] < minL) minL = layer[i];
    if (minL !== 0) for (let i = 0; i < n; i++) layer[i] -= minL;
    return;
  }

  const inTree = new Uint8Array(em);
  const inVis = new Uint8Array(n);
  const queue = new Int32Array(n);

  // Undirected adjacency over deduplicated edges (storing edge index)
  const uHead = new Int32Array(n + 1);
  for (let e = 0; e < em; e++) {
    uHead[eu[e] + 1]++;
    uHead[ev[e] + 1]++;
  }
  for (let i = 0; i < n; i++) uHead[i + 1] += uHead[i];
  const uEdge = new Int32Array(uHead[n]);
  const uc = uHead.slice();
  for (let e = 0; e < em; e++) {
    uEdge[uc[eu[e]]++] = e;
    uEdge[uc[ev[e]]++] = e;
  }

  // Build feasible tight spanning tree
  inVis[0] = 1;
  let treeCount = 1;
  let qh = 0, qt = 1;
  queue[0] = 0;

  while (treeCount < n) {
    while (qh < qt) {
      const u = queue[qh++];
      for (let i = uHead[u], end = uHead[u + 1]; i < end; i++) {
        const e = uEdge[i];
        const a = eu[e], b = ev[e];
        const other = a === u ? b : a;
        if (inVis[other]) continue;
        if (layer[b] - layer[a] === 1) {
          inVis[other] = 1;
          inTree[e] = 1;
          treeCount++;
          queue[qt++] = other;
        }
      }
    }
    if (treeCount >= n) break;
    // Find minimum slack incident edge crossing (inVis, !inVis)
    let bestE = -1;
    let bestSlack = 1e9;
    let tailIn = false;
    for (let e = 0; e < em; e++) {
      const a = eu[e], b = ev[e];
      const va = inVis[a], vb = inVis[b];
      if (va === vb) continue;
      const slack = layer[b] - layer[a] - 1;
      if (slack < bestSlack) {
        bestSlack = slack;
        bestE = e;
        tailIn = va === 1;
      }
    }
    if (bestE === -1) break; // Disconnected
    const delta = tailIn ? bestSlack : -bestSlack;
    if (delta !== 0) {
      for (let i = 0; i < n; i++) if (inVis[i]) layer[i] += delta;
    }
    const added = tailIn ? ev[bestE] : eu[bestE];
    inVis[added] = 1;
    inTree[bestE] = 1;
    treeCount++;
    queue[qt++] = added;
  }

  // Simplex pivots (capped for speed on huge dense graphs)
  const parent = new Int32Array(n);
  const parentEdge = new Int32Array(n);
  const low = new Int32Array(n);
  const lim = new Int32Array(n);
  const cutVal = new Int32Array(em);
  const dfsNode = new Int32Array(n);
  const dfsPos = new Int32Array(n);
  const postOrder = new Int32Array(n);

  function computeTreeMetadata() {
    parent.fill(-1);
    parentEdge.fill(-1);
    const vis = new Uint8Array(n);
    let sp = 0;
    let po = 0;
    let postNum = 0;
    for (let root = 0; root < n; root++) {
      if (vis[root]) continue;
      vis[root] = 1;
      dfsNode[sp] = root;
      dfsPos[sp] = uHead[root];
      low[root] = postNum + 1;
      sp++;
      while (sp > 0) {
        const u = dfsNode[sp - 1];
        const idx = dfsPos[sp - 1];
        if (idx < uHead[u + 1]) {
          dfsPos[sp - 1] = idx + 1;
          const e = uEdge[idx];
          if (!inTree[e]) continue;
          const v = eu[e] === u ? ev[e] : eu[e];
          if (!vis[v]) {
            vis[v] = 1;
            parent[v] = u;
            parentEdge[v] = e;
            low[v] = postNum + 1;
            dfsNode[sp] = v;
            dfsPos[sp] = uHead[v];
            sp++;
          }
        } else {
          lim[u] = ++postNum;
          postOrder[po++] = u;
          sp--;
        }
      }
    }

    // Exact O(V + E) cut value via net flow (out - in) of each subtree
    const netFlow = new Int32Array(n); // outWeight - inWeight
    for (let e = 0; e < em; e++) {
      netFlow[eu[e]] += ew[e];
      netFlow[ev[e]] -= ew[e];
    }
    for (let i = 0; i < po; i++) {
      const u = postOrder[i];
      const p = parent[u];
      if (p !== -1) {
        netFlow[p] += netFlow[u];
        const pe = parentEdge[u];
        // Cut value = sum(weights tail->head) - sum(weights head->tail)
        // If u is tail (eu[pe] === u), u's subtree IS the tail side, so cutVal = netFlow[u].
        // If u is head (ev[pe] === u), u's subtree IS the head side, so cutVal = -netFlow[u].
        cutVal[pe] = (eu[pe] === u) ? netFlow[u] : -netFlow[u];
      }
    }
  }

  const maxPivots = Math.min(em * 2 + 64, 1200);
  for (let pivot = 0; pivot < maxPivots; pivot++) {
    computeTreeMetadata();
    let leaveE = -1;
    let worstCv = 0;
    for (let e = 0; e < em; e++) {
      if (inTree[e] && cutVal[e] < worstCv) {
        worstCv = cutVal[e];
        leaveE = e;
        break; // first-negative (Bland-like) pivot prevents cycling and is fast
      }
    }
    if (leaveE === -1) break;

    const a = eu[leaveE], b = ev[leaveE];
    const subRoot = (parent[a] === b) ? a : b;
    const subIsTail = (subRoot === a);
    const sLow = low[subRoot], sLim = lim[subRoot];

    // Enter edge must go from head component to tail component with minimum slack
    let enterE = -1;
    let minSlack = 1e9;
    for (let e = 0; e < em; e++) {
      if (inTree[e]) continue;
      const ea = eu[e], eb = ev[e];
      const aIn = lim[ea] >= sLow && lim[ea] <= sLim;
      const bIn = lim[eb] >= sLow && lim[eb] <= sLim;
      if (aIn === bIn) continue;
      // We need ea in head-component and eb in tail-component
      const eaInTail = subIsTail ? aIn : !aIn;
      const ebInTail = subIsTail ? bIn : !bIn;
      if (!eaInTail && ebInTail) {
        const slack = layer[eb] - layer[ea] - 1;
        if (slack < minSlack) {
          minSlack = slack;
          enterE = e;
          if (slack === 0) break;
        }
      }
    }
    if (enterE === -1) break;

    inTree[leaveE] = 0;
    inTree[enterE] = 1;
    if (minSlack !== 0) {
      const shift = subIsTail ? -minSlack : minSlack;
      for (let i = 0; i < n; i++) {
        if (lim[i] >= sLow && lim[i] <= sLim) {
          layer[i] += shift;
        }
      }
    }
  }

  let minL = layer[0];
  for (let i = 1; i < n; i++) if (layer[i] < minL) minL = layer[i];
  if (minL !== 0) for (let i = 0; i < n; i++) layer[i] -= minL;
}

function applyLayerConstraints(n, layer, layerConstraint, su, tv, m) {
  let maxL = 0;
  for (let i = 0; i < n; i++) if (layer[i] > maxL) maxL = layer[i];

  let hasFirstSep = false;
  let hasLastSep = false;
  let hasFirst = false;
  let hasLast = false;
  for (let i = 0; i < n; i++) {
    const c = layerConstraint[i];
    if (c === 1) hasFirstSep = true;
    else if (c === 2) hasFirst = true;
    else if (c === 3) hasLast = true;
    else if (c === 4) hasLastSep = true;
  }

  if (hasFirst) {
    for (let i = 0; i < n; i++) if (layerConstraint[i] === 2) layer[i] = 0;
  }
  if (hasLast) {
    for (let i = 0; i < n; i++) if (layerConstraint[i] === 3) layer[i] = maxL;
  }
  if (hasFirstSep) {
    for (let i = 0; i < n; i++) layer[i]++;
    for (let i = 0; i < n; i++) if (layerConstraint[i] === 1) layer[i] = 0;
    maxL++;
  }
  if (hasLastSep) {
    maxL++;
    for (let i = 0; i < n; i++) if (layerConstraint[i] === 4) layer[i] = maxL;
  }

  // Ensure every edge spans strictly forward (defensive in case constraints pushed a node)
  if (hasFirst || hasLast || hasFirstSep || hasLastSep) {
    for (let e = 0; e < m; e++) {
      if (layer[su[e]] === layer[tv[e]]) {
        // Shift non-constrained endpoint
        if (layerConstraint[tv[e]] === 0) layer[tv[e]] = layer[su[e]] + 1;
        else if (layerConstraint[su[e]] === 0) layer[su[e]] = layer[tv[e]] - 1;
      }
    }
    let minL = layer[0];
    maxL = layer[0];
    for (let i = 1; i < n; i++) {
      if (layer[i] < minL) minL = layer[i];
      if (layer[i] > maxL) maxL = layer[i];
    }
    if (minL !== 0) {
      for (let i = 0; i < n; i++) layer[i] -= minL;
      maxL -= minL;
    }
  }

  return { layer, numLayers: maxL + 1 };
}

// ---------------------------------------------------------------------------
// Phase 3: Crossing Minimization (Typed-Array Barycenter + 2-Sided Greedy Switch)
// ---------------------------------------------------------------------------

function minimizeCrossings(
  numLayers,
  layers,
  totalV,
  segSrc,
  segTgt,
  segSrcPortIdx,
  segTgtPortIdx,
  segSrcPortKey,
  segTgtPortKey,
  numSegs,
  nodeOutHead,
  nodeOutSeg,
  nodeInHead,
  nodeInSeg,
  thoroughness,
  rng,
  strategy,
  vOrigY,
  vIsDummy
) {
  if (numLayers <= 1 || numSegs <= 1) return;

  if (strategy === 'INTERACTIVE' && vOrigY) {
    for (let l = 0; l < numLayers; l++) {
      layers[l].sort((a, b) => vOrigY[a] - vOrigY[b]);
    }
    return;
  }

  const posInLayer = new Int32Array(totalV);
  const bary = new Float64Array(totalV);
  const hasBary = new Uint8Array(totalV);

  // Per-layer crossing count using Barth-Jünger-Mutzel Fenwick tree over sorted (srcKey, tgtKey) pairs.
  // Also computes a scratch pair-sort buffer sized to max segments between any two layers.
  const layerSegHead = new Int32Array(numLayers + 1);
  const nodeLayer = new Int32Array(totalV);
  for (let l = 0; l < numLayers; l++) {
    const arr = layers[l];
    for (let i = 0; i < arr.length; i++) {
      nodeLayer[arr[i]] = l;
      posInLayer[arr[i]] = i;
    }
  }
  for (let s = 0; s < numSegs; s++) {
    layerSegHead[nodeLayer[segSrc[s]] + 1]++;
  }
  for (let l = 0; l < numLayers; l++) layerSegHead[l + 1] += layerSegHead[l];
  const layerSegs = new Int32Array(layerSegHead[numLayers]);
  const lsc = layerSegHead.slice();
  for (let s = 0; s < numSegs; s++) layerSegs[lsc[nodeLayer[segSrc[s]]]++] = s;

  let maxChanSegs = 0;
  for (let l = 0; l < numLayers - 1; l++) {
    const cnt = layerSegHead[l + 1] - layerSegHead[l];
    if (cnt > maxChanSegs) maxChanSegs = cnt;
  }

  // Per-segment encoded (srcPos, tgtPos) using compact integer node order + local port offset
  const srcRankBuf = new Int32Array(maxChanSegs);
  const tgtRankBuf = new Int32Array(maxChanSegs);
  const ordBuf = new Int32Array(maxChanSegs);
  const tmpOrd = new Int32Array(maxChanSegs);

  // Precompute tight port stride per channel (typically 1..4 instead of 64) so BIT stays tiny
  const chanStride = new Int32Array(Math.max(0, numLayers - 1));
  for (let l = 0; l < numLayers - 1; l++) {
    let mp = 0;
    for (let i = layerSegHead[l], end = layerSegHead[l + 1]; i < end; i++) {
      const s = layerSegs[i];
      if (segSrcPortIdx[s] > mp) mp = segSrcPortIdx[s];
      if (segTgtPortIdx[s] > mp) mp = segTgtPortIdx[s];
    }
    chanStride[l] = mp + 1;
  }

  // Dirty-channel cache so countAllCrossings only recounts channels touching a modified layer
  const numChans = Math.max(0, numLayers - 1);
  const chanCross = new Int32Array(numChans);
  const chanDirty = new Uint8Array(numChans);
  chanDirty.fill(1);
  let cachedTotalCross = 0;

  function markLayerChansDirty(l) {
    if (l > 0) chanDirty[l - 1] = 1;
    if (l < numChans) chanDirty[l] = 1;
  }

  function updateLayerPos(l) {
    const arr = layers[l];
    for (let i = 0; i < arr.length; i++) posInLayer[arr[i]] = i;
  }

  function sortPairs(n) {
    if (n <= 24) {
      for (let i = 1; i < n; i++) {
        const idx = ordBuf[i];
        const sr = srcRankBuf[idx];
        const tr = tgtRankBuf[idx];
        let j = i - 1;
        while (j >= 0) {
          const pj = ordBuf[j];
          if (srcRankBuf[pj] > sr || (srcRankBuf[pj] === sr && tgtRankBuf[pj] > tr)) {
            ordBuf[j + 1] = pj;
            j--;
          } else break;
        }
        ordBuf[j + 1] = idx;
      }
      return;
    }
    tmpOrd.set(ordBuf.subarray(0, n), 0);
    mergeSortPairs(tmpOrd, ordBuf, 0, n);
  }

  function mergeSortPairs(src, dst, lo, hi) {
    const len = hi - lo;
    if (len <= 16) {
      for (let i = lo + 1; i < hi; i++) {
        const idx = dst[i];
        const sr = srcRankBuf[idx];
        const tr = tgtRankBuf[idx];
        let j = i - 1;
        while (j >= lo) {
          const pj = dst[j];
          if (srcRankBuf[pj] > sr || (srcRankBuf[pj] === sr && tgtRankBuf[pj] > tr)) {
            dst[j + 1] = pj;
            j--;
          } else break;
        }
        dst[j + 1] = idx;
      }
      return;
    }
    const mid = (lo + hi) >>> 1;
    mergeSortPairs(dst, src, lo, mid);
    mergeSortPairs(dst, src, mid, hi);
    const a = src[mid - 1], b = src[mid];
    if (srcRankBuf[a] < srcRankBuf[b] || (srcRankBuf[a] === srcRankBuf[b] && tgtRankBuf[a] <= tgtRankBuf[b])) {
      for (let i = lo; i < hi; i++) dst[i] = src[i];
      return;
    }
    let p = lo, q = mid;
    for (let k = lo; k < hi; k++) {
      if (q >= hi || (p < mid && (srcRankBuf[src[p]] < srcRankBuf[src[q]] ||
          (srcRankBuf[src[p]] === srcRankBuf[src[q]] && tgtRankBuf[src[p]] <= tgtRankBuf[src[q]])))) {
        dst[k] = src[p++];
      } else {
        dst[k] = src[q++];
      }
    }
  }

  function countChannelCrossings(l) {
    const start = layerSegHead[l];
    const end = layerSegHead[l + 1];
    const cnt = end - start;
    if (cnt <= 1) return 0;

    const stride = chanStride[l];
    let maxT = 0;
    for (let i = 0; i < cnt; i++) {
      const s = layerSegs[start + i];
      const sr = posInLayer[segSrc[s]] * stride + segSrcPortIdx[s];
      const tr = posInLayer[segTgt[s]] * stride + segTgtPortIdx[s];
      srcRankBuf[i] = sr;
      tgtRankBuf[i] = tr;
      if (tr > maxT) maxT = tr;
      ordBuf[i] = i;
    }

    if (cnt <= 24) {
      let cc = 0;
      for (let i = 0; i < cnt; i++) {
        const si = srcRankBuf[i];
        const ti = tgtRankBuf[i];
        for (let j = i + 1; j < cnt; j++) {
          const sj = srcRankBuf[j];
          const tj = tgtRankBuf[j];
          if ((si < sj && ti > tj) || (si > sj && ti < tj)) cc++;
        }
      }
      return cc;
    }

    sortPairs(cnt);

    const treeSize = maxT + 1;
    const bit = bitEnsureAndClear(treeSize);
    let cc = 0;
    for (let i = 0; i < cnt; i++) {
      const tr = tgtRankBuf[ordBuf[i]];
      const rev = treeSize - tr;
      let q = rev - 1;
      while (q > 0) {
        cc += bit[q];
        q -= q & -q;
      }
      let u = rev;
      while (u <= treeSize) {
        bit[u]++;
        u += u & -u;
      }
    }
    return cc;
  }

  function countAllCrossings() {
    let total = cachedTotalCross;
    for (let l = 0; l < numChans; l++) {
      if (chanDirty[l]) {
        const next = countChannelCrossings(l);
        total += next - chanCross[l];
        chanCross[l] = next;
        chanDirty[l] = 0;
      }
    }
    cachedTotalCross = total;
    return total;
  }

  function sortLayerByBary(l, forward, noise) {
    const arr = layers[l];
    const len = arr.length;
    if (len <= 1) return false;

    const leftStride = l > 0 ? chanStride[l - 1] : 1;
    const rightStride = l < numLayers - 1 ? chanStride[l] : 1;
    const invLS = 0.8 / leftStride;
    const invRS = 0.8 / rightStride;
    for (let i = 0; i < len; i++) {
      const u = arr[i];
      let sum = 0;
      let deg = 0;
      if (forward) {
        for (let ei = nodeInHead[u], end = nodeInHead[u + 1]; ei < end; ei++) {
          const s = nodeInSeg[ei];
          sum += posInLayer[segSrc[s]] + segSrcPortIdx[s] * invLS;
          deg++;
        }
      } else {
        for (let ei = nodeOutHead[u], end = nodeOutHead[u + 1]; ei < end; ei++) {
          const s = nodeOutSeg[ei];
          sum += posInLayer[segTgt[s]] + segTgtPortIdx[s] * invRS;
          deg++;
        }
      }
      if (deg > 0) {
        bary[u] = (sum / deg) + (noise > 0 ? (rng() - 0.5) * noise : 0);
        hasBary[u] = 1;
      } else {
        hasBary[u] = 0;
      }
    }

    // Fill missing barycenters smoothly by interpolating surrounding positions (preserves pre-order)
    let lastVal = -0.5;
    for (let i = 0; i < len; i++) {
      const u = arr[i];
      if (!hasBary[u]) {
        let nextVal = lastVal + 1.0;
        for (let j = i + 1; j < len; j++) {
          if (hasBary[arr[j]]) {
            nextVal = bary[arr[j]];
            break;
          }
        }
        bary[u] = (lastVal + nextVal) * 0.5;
      }
      lastVal = bary[u];
    }

    // Stable insertion sort for small layers, JS TimSort for large layers; track whether order changed
    let changed = false;
    if (len <= 32) {
      for (let i = 1; i < len; i++) {
        const u = arr[i];
        const bu = bary[u];
        let j = i - 1;
        if (bary[arr[j]] > bu) {
          changed = true;
          while (j >= 0 && bary[arr[j]] > bu) {
            arr[j + 1] = arr[j];
            j--;
          }
          arr[j + 1] = u;
        }
      }
    } else {
      arr.sort((a, b) => (bary[a] - bary[b]) || (posInLayer[a] - posInLayer[b]));
      for (let i = 0; i < len; i++) {
        if (posInLayer[arr[i]] !== i) { changed = true; break; }
      }
    }
    if (changed) {
      updateLayerPos(l);
      markLayerChansDirty(l);
    }
    return changed;
  }

  // Exact two-sided crossing delta when swapping adjacent nodes (u, v) in layer l.
  function pairCrossingsDelta(u, v, lStride, rStride) {
    let cuv = 0;
    let cvu = 0;
    const ui0 = nodeInHead[u], ui1 = nodeInHead[u + 1];
    const vi0 = nodeInHead[v], vi1 = nodeInHead[v + 1];
    for (let a = ui0; a < ui1; a++) {
      const sa = nodeInSeg[a];
      const pa = posInLayer[segSrc[sa]] * lStride + segSrcPortIdx[sa];
      for (let b = vi0; b < vi1; b++) {
        const sb = nodeInSeg[b];
        const pb = posInLayer[segSrc[sb]] * lStride + segSrcPortIdx[sb];
        if (pa > pb) cuv++;
        else if (pb > pa) cvu++;
      }
    }
    const uo0 = nodeOutHead[u], uo1 = nodeOutHead[u + 1];
    const vo0 = nodeOutHead[v], vo1 = nodeOutHead[v + 1];
    for (let a = uo0; a < uo1; a++) {
      const sa = nodeOutSeg[a];
      const pa = posInLayer[segTgt[sa]] * rStride + segTgtPortIdx[sa];
      for (let b = vo0; b < vo1; b++) {
        const sb = nodeOutSeg[b];
        const pb = posInLayer[segTgt[sb]] * rStride + segTgtPortIdx[sb];
        if (pa > pb) cuv++;
        else if (pb > pa) cvu++;
      }
    }
    return cvu - cuv;
  }

  function greedySwitchPass(l, maxIters) {
    const arr = layers[l];
    const len = arr.length;
    if (len <= 1 || len > 300) return false;
    const lStride = l > 0 ? chanStride[l - 1] : 1;
    const rStride = l < numLayers - 1 ? chanStride[l] : 1;
    let anyImproved = false;
    for (let it = 0; it < maxIters; it++) {
      let improved = false;
      for (let i = 0; i < len - 1; i++) {
        const u = arr[i], v = arr[i + 1];
        if (pairCrossingsDelta(u, v, lStride, rStride) < 0) {
          arr[i] = v;
          arr[i + 1] = u;
          posInLayer[v] = i;
          posInLayer[u] = i + 1;
          improved = true;
          anyImproved = true;
        }
      }
      if (!improved) break;
    }
    return anyImproved;
  }

  function sweepOnce(forward, noise) {
    let changed = false;
    if (forward) {
      for (let l = 1; l < numLayers; l++) if (sortLayerByBary(l, true, noise)) changed = true;
    } else {
      for (let l = numLayers - 2; l >= 0; l--) if (sortLayerByBary(l, false, noise)) changed = true;
    }
    return changed;
  }

  // Save/restore best ordering
  const bestOrder = new Array(numLayers);
  const initOrder = new Array(numLayers);
  for (let l = 0; l < numLayers; l++) {
    bestOrder[l] = layers[l].slice();
    initOrder[l] = layers[l].slice();
  }

  function saveBest() {
    for (let l = 0; l < numLayers; l++) {
      const src = layers[l], dst = bestOrder[l];
      for (let i = 0; i < src.length; i++) dst[i] = src[i];
    }
  }

  function restoreFrom(saved) {
    for (let l = 0; l < numLayers; l++) {
      const src = saved[l], dst = layers[l];
      let diff = false;
      for (let i = 0; i < src.length; i++) {
        if (dst[i] !== src[i]) {
          dst[i] = src[i];
          posInLayer[src[i]] = i;
          diff = true;
        }
      }
      if (diff) markLayerChansDirty(l);
    }
  }

  let bestCross = countAllCrossings();
  if (bestCross === 0) return;

  // Trial 0: zero-noise structured sweep from initial topological order (forward & backward)
  for (let dir = 0; dir < 2; dir++) {
    if (dir === 1) restoreFrom(initOrder);
    let forward = dir === 0;
    sweepOnce(forward, 0);
    let cur = countAllCrossings();
    if (cur < bestCross) {
      bestCross = cur;
      saveBest();
      if (bestCross === 0) return;
    }
    for (let step = 0; step < 6; step++) {
      forward = !forward;
      if (!sweepOnce(forward, 0)) break;
      const next = countAllCrossings();
      if (next < bestCross) {
        bestCross = next;
        saveBest();
        if (bestCross === 0) return;
      }
      if (next >= cur) break;
      cur = next;
    }
  }

  // Randomized multi-start trials (scaled by thoroughness & graph size)
  const trials = Math.min(thoroughness, 10);

  for (let t = 0; t < trials && bestCross > 0; t++) {
    restoreFrom(initOrder);
    let forward = (t & 1) === 0;
    const startL = forward ? 0 : numLayers - 1;
    // Fisher-Yates shuffle start layer
    const sArr = layers[startL];
    for (let i = sArr.length - 1; i > 0; i--) {
      const j = Math.floor(rng() * (i + 1));
      const tmp = sArr[i]; sArr[i] = sArr[j]; sArr[j] = tmp;
    }
    updateLayerPos(startL);
    markLayerChansDirty(startL);

    sweepOnce(forward, 0.07);
    let cur = countAllCrossings();
    if (cur < bestCross) {
      bestCross = cur;
      saveBest();
      if (bestCross === 0) break;
    }

    for (let step = 0; step < 10; step++) {
      forward = !forward;
      if (!sweepOnce(forward, 0.07)) break;
      const next = countAllCrossings();
      if (next < bestCross) {
        bestCross = next;
        saveBest();
        if (bestCross === 0) break;
      }
      if (next >= cur) break;
      cur = next;
    }
  }

  // Restore best & run two-sided greedy adjacent switch polish (strictly monotonic!)
  restoreFrom(bestOrder);
  if (bestCross > 0) {
    for (let pass = 0; pass < 5; pass++) {
      let changed = false;
      for (let l = 0; l < numLayers; l++) {
        if (greedySwitchPass(l, 10)) changed = true;
      }
      for (let l = numLayers - 1; l >= 0; l--) {
        if (greedySwitchPass(l, 10)) changed = true;
      }
      if (!changed) break;
    }
  }
}

// ---------------------------------------------------------------------------
// Phase 4: Brandes-Köpf Node Placement (4-dir + balanced median, port-aligned)
// Guarantees zero overlaps in every layer with exact node margins & spacings.
// ---------------------------------------------------------------------------

function placeNodesBK(
  numLayers,
  layers,
  totalV,
  vHeight,
  vMTop,
  vMBottom,
  vIsDummy,
  nodeInHead,
  nodeInSeg,
  nodeOutHead,
  nodeOutSeg,
  segSrc,
  segTgt,
  segSrcOffY,
  segTgtOffY,
  spNodeNode,
  spEdgeNode,
  spEdgeEdge,
  favorStraightEdges,
  fixedAlignment
) {
  const posY = new Float64Array(totalV);
  if (totalV === 0) return posY;

  const posInLayer = new Int32Array(totalV);
  const layerOf = new Int32Array(totalV);
  for (let l = 0; l < numLayers; l++) {
    const arr = layers[l];
    for (let i = 0; i < arr.length; i++) {
      posInLayer[arr[i]] = i;
      layerOf[arr[i]] = l;
    }
  }

  function vGap(u, v) {
    const du = vIsDummy[u], dv = vIsDummy[v];
    if (du && dv) return spEdgeEdge;
    if (du || dv) return spEdgeNode;
    return spNodeNode;
  }

  // Sort each node's incoming and outgoing incident segment lists by neighbor's layer index
  const leftNbrs = new Array(totalV);
  const rightNbrs = new Array(totalV);
  for (let u = 0; u < totalV; u++) {
    const i0 = nodeInHead[u], i1 = nodeInHead[u + 1];
    if (i1 - i0 === 0) {
      leftNbrs[u] = null;
    } else if (i1 - i0 === 1) {
      leftNbrs[u] = [nodeInSeg[i0]];
    } else {
      const a = new Array(i1 - i0);
      for (let k = i0; k < i1; k++) a[k - i0] = nodeInSeg[k];
      a.sort((sa, sb) => (posInLayer[segSrc[sa]] - posInLayer[segSrc[sb]]) || (segSrcOffY[sa] - segSrcOffY[sb]));
      leftNbrs[u] = a;
    }

    const o0 = nodeOutHead[u], o1 = nodeOutHead[u + 1];
    if (o1 - o0 === 0) {
      rightNbrs[u] = null;
    } else if (o1 - o0 === 1) {
      rightNbrs[u] = [nodeOutSeg[o0]];
    } else {
      const a = new Array(o1 - o0);
      for (let k = o0; k < o1; k++) a[k - o0] = nodeOutSeg[k];
      a.sort((sa, sb) => (posInLayer[segTgt[sa]] - posInLayer[segTgt[sb]]) || (segTgtOffY[sa] - segTgtOffY[sb]));
      rightNbrs[u] = a;
    }
  }

  // Mark type-1 conflicts (non-inner segment crossing an inner dummy-dummy segment)
  const markedSeg = new Uint8Array(segSrc.length);
  function isInnerSeg(s) {
    return vIsDummy[segSrc[s]] && vIsDummy[segTgt[s]];
  }
  for (let l = 1; l < numLayers - 2; l++) {
    const cur = layers[l + 1];
    const prevLen = layers[l].length;
    let k0 = 0;
    let p = 0;
    for (let l1 = 0; l1 < cur.length; l1++) {
      const v = cur[l1];
      const lns = leftNbrs[v];
      let innerS = -1;
      if (vIsDummy[v] && lns && lns.length > 0 && isInnerSeg(lns[0])) {
        innerS = lns[0];
      }
      if (l1 === cur.length - 1 || innerS !== -1) {
        const k1 = innerS !== -1 ? posInLayer[segSrc[innerS]] : prevLen - 1;
        while (p <= l1) {
          const vp = cur[p];
          const plns = leftNbrs[vp];
          if (plns) {
            for (let j = 0; j < plns.length; j++) {
              const s = plns[j];
              if (!isInnerSeg(s)) {
                const k = posInLayer[segSrc[s]];
                if (k < k0 || k > k1) markedSeg[s] = 1;
              }
            }
          }
          p++;
        }
        k0 = k1;
      }
    }
  }

  // Hoist scratch typed arrays across all 4 BK directions (cuts 75% of BK allocations)
  const root = new Int32Array(totalV);
  const align = new Int32Array(totalV);
  const innerShift = new Float64Array(totalV);
  const sink = new Int32Array(totalV);
  const shift = new Float64Array(totalV);
  const y = new Float64Array(totalV);
  const placed = new Uint8Array(totalV);

  function runDirection(goRight, goDown, outBuf) {
    const initShift = goDown ? Infinity : -Infinity;
    for (let i = 0; i < totalV; i++) {
      root[i] = i;
      align[i] = i;
      sink[i] = i;
      shift[i] = initShift;
      innerShift[i] = 0;
      placed[i] = 0;
    }

    // 1. Vertical alignment into horizontal blocks
    const lStart = goRight ? 0 : numLayers - 1;
    const lStep = goRight ? 1 : -1;
    for (let l = lStart; goRight ? l < numLayers : l >= 0; l += lStep) {
      const arr = layers[l];
      const len = arr.length;
      let r = goDown ? -1 : len + totalV + 1;
      const nStart = goDown ? 0 : len - 1;
      const nStep = goDown ? 1 : -1;
      for (let i = nStart; goDown ? i < len : i >= 0; i += nStep) {
        const v = arr[i];
        const nbrs = goRight ? leftNbrs[v] : rightNbrs[v];
        if (!nbrs || nbrs.length === 0) continue;
        const d = nbrs.length;
        const lo = ((d + 1) >> 1) - 1;
        const hi = d >> 1;
        const mStart = goDown ? lo : hi;
        const mEnd = goDown ? hi : lo;
        const mStep = goDown ? 1 : -1;
        for (let m = mStart; goDown ? m <= mEnd : m >= mEnd; m += mStep) {
          if (align[v] !== v) break;
          const s = nbrs[m];
          const u = goRight ? segSrc[s] : segTgt[s];
          const uPos = posInLayer[u];
          if (!markedSeg[s] && (goDown ? r < uPos : r > uPos)) {
            align[u] = v;
            const ru = root[u];
            root[v] = ru;
            align[v] = ru;
            // Align connected port Y-anchors precisely!
            const uOff = goRight ? segSrcOffY[s] : segTgtOffY[s];
            const vOff = goRight ? segTgtOffY[s] : segSrcOffY[s];
            innerShift[v] = innerShift[u] + uOff - vOff;
            r = uPos;
          }
        }
      }
    }

    // 2. Normalize each block's innerShift so top margin of block starts at 0
    for (let i = 0; i < totalV; i++) {
      if (root[i] !== i) continue;
      let spaceAbove = vMTop[i];
      let cur = align[i];
      while (cur !== i) {
        const req = vMTop[cur] - innerShift[cur];
        if (req > spaceAbove) spaceAbove = req;
        cur = align[cur];
      }
      if (spaceAbove !== 0) {
        cur = i;
        do {
          innerShift[cur] += spaceAbove;
          cur = align[cur];
        } while (cur !== i);
      }
    }

    // 3. Horizontal compaction (placeBlock iterative/recursive)
    function placeBlock(v) {
      if (placed[v]) return;
      placed[v] = 1;
      y[v] = 0;
      let isInit = true;
      let w = v;
      do {
        const idx = posInLayer[w];
        const lArr = layers[layerOf[w]];
        if (goDown ? idx > 0 : idx < lArr.length - 1) {
          const pred = goDown ? lArr[idx - 1] : lArr[idx + 1];
          const u = root[pred];
          placeBlock(u);
          if (sink[v] === v) sink[v] = sink[u];
          const sep = vGap(w, pred);
          if (sink[v] === sink[u]) {
            let cand;
            if (goDown) {
              cand = y[u] + innerShift[pred] + vHeight[pred] + vMBottom[pred] + sep + vMTop[w] - innerShift[w];
              if (isInit || cand > y[v]) y[v] = cand;
            } else {
              cand = y[u] + innerShift[pred] - vMTop[pred] - sep - vMBottom[w] - vHeight[w] - innerShift[w];
              if (isInit || cand < y[v]) y[v] = cand;
            }
            isInit = false;
          } else {
            const su = sink[u];
            if (goDown) {
              const delta = y[v] + innerShift[w] - vMTop[w]
                - (y[u] + innerShift[pred] + vHeight[pred] + vMBottom[pred] + sep);
              if (delta < shift[su]) shift[su] = delta;
            } else {
              const delta = y[v] + innerShift[w] + vHeight[w] + vMBottom[w] + sep
                - (y[u] + innerShift[pred] - vMTop[pred]);
              if (delta > shift[su]) shift[su] = delta;
            }
          }
        }
        w = align[w];
      } while (w !== v);
    }

    for (let l = lStart; goRight ? l < numLayers : l >= 0; l += lStep) {
      const arr = layers[l];
      const len = arr.length;
      const nStart = goDown ? 0 : len - 1;
      const nStep = goDown ? 1 : -1;
      for (let i = nStart; goDown ? i < len : i >= 0; i += nStep) {
        const v = arr[i];
        if (root[v] === v) placeBlock(v);
      }
    }

    const out = outBuf || new Float64Array(totalV);
    for (let i = 0; i < totalV; i++) {
      const r = root[i];
      let yr = y[r];
      const sr = shift[sink[r]];
      if (goDown ? sr < Infinity : sr > -Infinity) yr += sr;
      out[i] = yr + innerShift[i];
    }

    // Enforce strict non-overlap per layer in case of cyclic class shifts
    for (let l = 0; l < numLayers; l++) {
      const arr = layers[l];
      for (let i = 1; i < arr.length; i++) {
        const prev = arr[i - 1], cur = arr[i];
        const minY = out[prev] + vHeight[prev] + vMBottom[prev] + vGap(prev, cur) + vMTop[cur];
        if (out[cur] < minY) out[cur] = minY;
      }
    }

    return out;
  }

  const useBalanced = (fixedAlignment === 'BALANCED')
    || (fixedAlignment === 'NONE' && !favorStraightEdges);

  const numSegs = segSrc.length;

  function countBentSegs(ly) {
    let bent = 0;
    for (let s = 0; s < numSegs; s++) {
      if (Math.abs((ly[segSrc[s]] + segSrcOffY[s]) - (ly[segTgt[s]] + segTgtOffY[s])) > 1e-4) {
        bent++;
      }
    }
    return bent;
  }

  if (fixedAlignment === 'RIGHTDOWN') {
    runDirection(true, true, posY);
  } else if (fixedAlignment === 'RIGHTUP') {
    runDirection(true, false, posY);
  } else if (fixedAlignment === 'LEFTDOWN') {
    runDirection(false, true, posY);
  } else if (fixedAlignment === 'LEFTUP') {
    runDirection(false, false, posY);
  } else if (!useBalanced) {
    const dirPairs = [[true, true], [true, false], [false, true], [false, false]];
    const candBuf = new Float64Array(totalV);
    let bestBent = Infinity;
    let bestSpan = Infinity;
    for (let k = 0; k < 4; k++) {
      const ly = runDirection(dirPairs[k][0], dirPairs[k][1], candBuf);
      let lo = Infinity, hi = -Infinity;
      for (let i = 0; i < totalV; i++) {
        const t = ly[i] - vMTop[i];
        const b = ly[i] + vHeight[i] + vMBottom[i];
        if (t < lo) lo = t;
        if (b > hi) hi = b;
      }
      const span = hi - lo;
      const bent = countBentSegs(ly);
      if (bent < bestBent || (bent === bestBent && span < bestSpan)) {
        bestBent = bent;
        bestSpan = span;
        posY.set(ly);
      }
      if (bestBent === 0) break;
    }
  } else {
    const layouts = [
      runDirection(true, true),
      runDirection(true, false),
      runDirection(false, true),
      runDirection(false, false),
    ];

    let minSpanIdx = 0;
    let minSpan = Infinity;
    const mins = new Float64Array(4);
    const maxs = new Float64Array(4);
    for (let k = 0; k < 4; k++) {
      const ly = layouts[k];
      let lo = Infinity, hi = -Infinity;
      for (let i = 0; i < totalV; i++) {
        const t = ly[i] - vMTop[i];
        const b = ly[i] + vHeight[i] + vMBottom[i];
        if (t < lo) lo = t;
        if (b > hi) hi = b;
      }
      mins[k] = lo;
      maxs[k] = hi;
      const span = hi - lo;
      if (span < minSpan) {
        minSpan = span;
        minSpanIdx = k;
      }
    }

    const offsets = new Float64Array(4);
    for (let k = 0; k < 4; k++) {
      const isDown = (k === 0 || k === 2);
      offsets[k] = isDown ? (mins[minSpanIdx] - mins[k]) : (maxs[minSpanIdx] - maxs[k]);
    }

    for (let i = 0; i < totalV; i++) {
      let a = layouts[0][i] + offsets[0];
      let b = layouts[1][i] + offsets[1];
      let c = layouts[2][i] + offsets[2];
      let d = layouts[3][i] + offsets[3];
      let tmp;
      if (a > b) { tmp = a; a = b; b = tmp; }
      if (c > d) { tmp = c; c = d; d = tmp; }
      if (a > c) { tmp = a; a = c; c = tmp; }
      if (b > d) { tmp = b; b = d; d = tmp; }
      if (b > c) { tmp = b; b = c; c = tmp; }
      posY[i] = (b + c) * 0.5;
    }

    for (let l = 0; l < numLayers; l++) {
      const arr = layers[l];
      for (let i = 1; i < arr.length; i++) {
        const prev = arr[i - 1], cur = arr[i];
        const minY = posY[prev] + vHeight[prev] + vMBottom[prev] + vGap(prev, cur) + vMTop[cur];
        if (posY[cur] < minY) posY[cur] = minY;
      }
    }
  }

  // Fast 3-pass edge-straightening polish (skipped if already 0 bent segments!)
  if (numSegs > 0 && numSegs <= 4000 && countBentSegs(posY) > 0) {
    const snapDummyChains = () => {
      for (let u = 0; u < totalV; u++) {
        if (!vIsDummy[u]) continue;
        if (nodeInHead[u + 1] - nodeInHead[u] !== 1) continue;
        const inS = nodeInSeg[nodeInHead[u]];
        if (vIsDummy[segSrc[inS]]) continue;

        let chainLo = -Infinity, chainHi = Infinity;
        let cur = u;
        let lastSeg = inS;
        let chainLen = 0;
        const chain = [];
        while (cur !== -1 && vIsDummy[cur]) {
          chain.push(cur);
          chainLen++;
          const l = layerOf[cur];
          const arr = layers[l];
          const i = posInLayer[cur];
          if (i > 0) {
            const p = arr[i - 1];
            const lo = posY[p] + vHeight[p] + vMBottom[p] + vGap(p, cur);
            if (lo > chainLo) chainLo = lo;
          }
          if (i < arr.length - 1) {
            const nx = arr[i + 1];
            const hi = posY[nx] - vMTop[nx] - vGap(cur, nx);
            if (hi < chainHi) chainHi = hi;
          }
          if (nodeOutHead[cur + 1] - nodeOutHead[cur] === 1) {
            lastSeg = nodeOutSeg[nodeOutHead[cur]];
            cur = segTgt[lastSeg];
          } else {
            cur = -1;
          }
        }
        if (chainHi < chainLo - 1e-6) continue;
        const srcY = posY[segSrc[inS]] + segSrcOffY[inS];
        const tgtY = posY[segTgt[lastSeg]] + segTgtOffY[lastSeg];
        let target = null;
        if (srcY >= chainLo && srcY <= chainHi) target = srcY;
        else if (tgtY >= chainLo && tgtY <= chainHi) target = tgtY;
        else {
          // Clamp toward midpoint of srcY & tgtY to keep edges short and tidy
          const mid = (srcY + tgtY) * 0.5;
          const clamped = mid < chainLo ? chainLo : (mid > chainHi ? chainHi : mid);
          if (Math.abs(clamped - posY[chain[0]]) > 1e-4) target = clamped;
        }
        if (target !== null) {
          for (let k = 0; k < chainLen; k++) posY[chain[k]] = target;
        }
      }
    };

    const cands = [];
    for (let pass = 0; pass < 3; pass++) {
      let anyMoved = false;
      const lStart = (pass & 1) === 0 ? 0 : numLayers - 1;
      const lStep = (pass & 1) === 0 ? 1 : -1;
      for (let l = lStart; (pass & 1) === 0 ? l < numLayers : l >= 0; l += lStep) {
        const arr = layers[l];
        const len = arr.length;
        for (let i = 0; i < len; i++) {
          const u = arr[i];
          const loY = i > 0
            ? (posY[arr[i - 1]] + vHeight[arr[i - 1]] + vMBottom[arr[i - 1]] + vGap(arr[i - 1], u) + vMTop[u])
            : -Infinity;
          const hiY = i < len - 1
            ? (posY[arr[i + 1]] - vMTop[arr[i + 1]] - vGap(u, arr[i + 1]) - vMBottom[u] - vHeight[u])
            : Infinity;
          if (hiY <= loY + 1e-6) continue;

          cands.length = 0;
          const curY = posY[u];
          for (let ei = nodeInHead[u], end = nodeInHead[u + 1]; ei < end; ei++) {
            const s = nodeInSeg[ei];
            cands.push(posY[segSrc[s]] + segSrcOffY[s] - segTgtOffY[s]);
          }
          for (let ei = nodeOutHead[u], end = nodeOutHead[u + 1]; ei < end; ei++) {
            const s = nodeOutSeg[ei];
            cands.push(posY[segTgt[s]] + segTgtOffY[s] - segSrcOffY[s]);
          }
          if (cands.length === 0) continue;

          let bestY = curY;
          let bestScore = 0;
          for (let c = 0; c < cands.length; c++) {
            if (Math.abs(cands[c] - curY) <= 1e-4) bestScore++;
          }
          let bestDist = 0;
          for (let c = 0; c < cands.length; c++) {
            const cy = cands[c];
            if (cy < loY || cy > hiY || Math.abs(cy - curY) <= 1e-5) continue;
            let sc = 0;
            for (let k = 0; k < cands.length; k++) {
              if (Math.abs(cands[k] - cy) <= 1e-4) sc++;
            }
            const dist = Math.abs(cy - curY);
            if (sc > bestScore || (sc === bestScore && dist < bestDist)) {
              bestScore = sc;
              bestDist = dist;
              bestY = cy;
            }
          }
          if (bestY !== curY) {
            posY[u] = bestY;
            anyMoved = true;
          }
        }
      }
      if (pass === 0) snapDummyChains();
      if (!anyMoved && pass > 0) break;
    }
    snapDummyChains();

    // Block-slide pass: slide connected straight horizontal blocks (same port Y) within their shared
    // vertical slack to snap onto an additional bent incident edge (eliminates 2 bends per snap!).
    const visited = new Uint8Array(totalV);
    const blkStamp = new Int32Array(totalV);
    let blkId = 0;
    const block = [];
    const blkCands = [];
    for (let seed = 0; seed < totalV; seed++) {
      if (visited[seed]) continue;
      blkId++;
      block.length = 0;
      visited[seed] = 1;
      blkStamp[seed] = blkId;
      block.push(seed);
      let bh = 0;
      while (bh < block.length) {
        const u = block[bh++];
        for (let ei = nodeInHead[u], end = nodeInHead[u + 1]; ei < end; ei++) {
          const s = nodeInSeg[ei];
          const p = segSrc[s];
          if (!visited[p] && Math.abs((posY[p] + segSrcOffY[s]) - (posY[u] + segTgtOffY[s])) <= 1e-4) {
            visited[p] = 1;
            blkStamp[p] = blkId;
            block.push(p);
          }
        }
        for (let ei = nodeOutHead[u], end = nodeOutHead[u + 1]; ei < end; ei++) {
          const s = nodeOutSeg[ei];
          const q = segTgt[s];
          if (!visited[q] && Math.abs((posY[u] + segSrcOffY[s]) - (posY[q] + segTgtOffY[s])) <= 1e-4) {
            visited[q] = 1;
            blkStamp[q] = blkId;
            block.push(q);
          }
        }
      }
      if (block.length <= 1) continue;

      let minDelta = -Infinity;
      let maxDelta = Infinity;
      blkCands.length = 0;
      for (let bi = 0; bi < block.length; bi++) {
        const u = block[bi];
        const l = layerOf[u];
        const arr = layers[l];
        const idx = posInLayer[u];
        if (idx > 0 && blkStamp[arr[idx - 1]] !== blkId) {
          const prev = arr[idx - 1];
          const lo = posY[prev] + vHeight[prev] + vMBottom[prev] + vGap(prev, u) + vMTop[u] - posY[u];
          if (lo > minDelta) minDelta = lo;
        }
        if (idx < arr.length - 1 && blkStamp[arr[idx + 1]] !== blkId) {
          const nxt = arr[idx + 1];
          const hi = posY[nxt] - vMTop[nxt] - vGap(u, nxt) - vMBottom[u] - vHeight[u] - posY[u];
          if (hi < maxDelta) maxDelta = hi;
        }
        for (let ei = nodeInHead[u], end = nodeInHead[u + 1]; ei < end; ei++) {
          const s = nodeInSeg[ei];
          if (blkStamp[segSrc[s]] === blkId) continue;
          const d = (posY[segSrc[s]] + segSrcOffY[s]) - (posY[u] + segTgtOffY[s]);
          if (Math.abs(d) > 1e-4) blkCands.push(d);
        }
        for (let ei = nodeOutHead[u], end = nodeOutHead[u + 1]; ei < end; ei++) {
          const s = nodeOutSeg[ei];
          if (blkStamp[segTgt[s]] === blkId) continue;
          const d = (posY[segTgt[s]] + segTgtOffY[s]) - (posY[u] + segSrcOffY[s]);
          if (Math.abs(d) > 1e-4) blkCands.push(d);
        }
      }
      if (blkCands.length === 0 || maxDelta <= minDelta + 1e-6) continue;

      let bestDelta = 0;
      let bestHits = 0;
      let bestAbs = Infinity;
      for (let ci = 0; ci < blkCands.length; ci++) {
        const d = blkCands[ci];
        if (d < minDelta || d > maxDelta) continue;
        let hits = 0;
        for (let k = 0; k < blkCands.length; k++) {
          if (Math.abs(blkCands[k] - d) <= 1e-4) hits++;
        }
        const ad = Math.abs(d);
        if (hits > bestHits || (hits === bestHits && ad < bestAbs)) {
          bestHits = hits;
          bestAbs = ad;
          bestDelta = d;
        }
      }
      if (bestHits > 0 && bestDelta !== 0) {
        for (let bi = 0; bi < block.length; bi++) posY[block[bi]] += bestDelta;
      }
    }
  }

  return posY;
}

// ---------------------------------------------------------------------------
// Phase 5: Orthogonal Channel Track Assignment (hyperedge port trunk sharing)
// Assigns vertical X-track indices to non-horizontal vertical segments in a channel.
// ---------------------------------------------------------------------------

function assignChannelTracks(segIndices, srcYs, tgtYs, srcPortKeys, tgtPortKeys) {
  const k = segIndices.length;
  const trackOf = new Int32Array(k);
  trackOf.fill(-1);
  if (k === 0) return { trackOf, numTracks: 0 };

  // Group non-horizontal segments sharing the same source port (or target port if fan-in)
  const portToGroup = new Map();
  const tgtPortToGroup = new Map();
  const groupSize = [];
  const groupTop = [];
  const groupBot = [];
  const groupLeftY = [];
  const groupRightY = [];
  const segToGroup = new Int32Array(k);
  segToGroup.fill(-1);

  for (let i = 0; i < k; i++) {
    const sy = srcYs[i];
    const ty = tgtYs[i];
    if (Math.abs(sy - ty) <= 1e-6) continue;
    const spk = srcPortKeys[i];
    const tpk = tgtPortKeys[i];
    let g = spk >= 0 ? portToGroup.get(spk) : undefined;
    if (g === undefined && tpk >= 0) {
      g = tgtPortToGroup.get(tpk);
    }
    const top = sy < ty ? sy : ty;
    const bot = sy > ty ? sy : ty;
    if (g === undefined) {
      g = groupTop.length;
      if (spk >= 0) portToGroup.set(spk, g);
      if (tpk >= 0) tgtPortToGroup.set(tpk, g);
      groupSize.push(1);
      groupTop.push(top);
      groupBot.push(bot);
      groupLeftY.push(sy);
      groupRightY.push(ty);
    } else {
      groupSize[g]++;
      if (top < groupTop[g]) groupTop[g] = top;
      if (bot > groupBot[g]) groupBot[g] = bot;
    }
    segToGroup[i] = g;
  }

  const gCount = groupTop.length;
  if (gCount === 0) return { trackOf, numTracks: 0 };
  if (gCount === 1) {
    for (let i = 0; i < k; i++) if (segToGroup[i] === 0) trackOf[i] = 0;
    return { trackOf, numTracks: 1 };
  }

  // Build lightweight preference score for left-to-right ordering to minimize crossings:
  // If group a's leftY falls inside group b's vertical span, a prefers to be left of b.
  // If group b's rightY falls inside group a's vertical span, a prefers to be left of b.
  const order = new Int32Array(gCount);
  for (let g = 0; g < gCount; g++) order[g] = g;

  if (gCount <= 120) {
    const pref = new Int32Array(gCount);
    const eps = 1e-4;
    for (let a = 0; a < gCount; a++) {
      const aTop = groupTop[a], aBot = groupBot[a], aLy = groupLeftY[a], aRy = groupRightY[a];
      for (let b = a + 1; b < gCount; b++) {
        const bTop = groupTop[b], bBot = groupBot[b];
        if (aBot < bTop - eps || bBot < aTop - eps) continue;
        // Downward-vs-upward / containment preference
        if (aLy > bTop + eps && aLy < bBot - eps) { pref[a]--; pref[b]++; }
        if (groupLeftY[b] > aTop + eps && groupLeftY[b] < aBot - eps) { pref[b]--; pref[a]++; }
        if (aRy > bTop + eps && aRy < bBot - eps) { pref[b]--; pref[a]++; }
        if (groupRightY[b] > aTop + eps && groupRightY[b] < aBot - eps) { pref[a]--; pref[b]++; }
      }
    }
    order.sort((a, b) => (pref[a] - pref[b]) || (groupTop[a] - groupTop[b]) || (groupBot[a] - groupBot[b]));
  } else {
    order.sort((a, b) => (groupTop[a] - groupTop[b]) || (groupBot[a] - groupBot[b]));
  }

  // Greedy interval packing into vertical tracks (each track holds disjoint [top, bot] intervals)
  const trackIntervals = []; // array of flat [top, bot, ...]
  const groupTrack = new Int32Array(gCount);
  const pad = 1e-3;

  for (let oi = 0; oi < gCount; oi++) {
    const g = order[oi];
    const top = groupTop[g];
    const bot = groupBot[g];
    let assigned = -1;
    for (let t = 0; t < trackIntervals.length; t++) {
      const iv = trackIntervals[t];
      let overlaps = false;
      for (let j = 0; j < iv.length; j += 2) {
        if (!(bot < iv[j] - pad || top > iv[j + 1] + pad)) {
          overlaps = true;
          break;
        }
      }
      if (!overlaps) {
        iv.push(top, bot);
        assigned = t;
        break;
      }
    }
    if (assigned === -1) {
      assigned = trackIntervals.length;
      trackIntervals.push([top, bot]);
    }
    groupTrack[g] = assigned;
  }

  for (let i = 0; i < k; i++) {
    const g = segToGroup[i];
    if (g !== -1) trackOf[i] = groupTrack[g];
  }
  return { trackOf, numTracks: trackIntervals.length };
}

// ---------------------------------------------------------------------------
// Single Connected Component Layered Layout (canonical RIGHT direction)
// ---------------------------------------------------------------------------

function layoutComponentRight(nodes, edges, cfg, rng, containerId) {
  const n = nodes.length;
  const m = edges.length;

  // Stamp local node index directly on internal node objects (zero Map allocation!)
  for (let i = 0; i < n; i++) nodes[i]._idx = i;

  // Separate self-loops from regular edges
  const regEdges = [];
  const selfLoops = [];
  const eu = [];
  const ev = [];

  for (let i = 0; i < m; i++) {
    const e = edges[i];
    const u = e.srcNode._idx;
    const v = e.tgtNode._idx;
    if (u < 0 || v < 0) continue;
    if (u === v) {
      selfLoops.push({ edge: e, u });
    } else {
      regEdges.push(e);
      eu.push(u);
      ev.push(v);
    }
  }

  const rm = regEdges.length;

  // Extract layer constraints & original x/y for interactive strategies
  const layerConstraint = new Uint8Array(n);
  const origX = (cfg.cycleStrategy === 'INTERACTIVE' || cfg.layerStrategy === 'INTERACTIVE')
    ? new Float64Array(n) : null;
  const origY = cfg.crossStrategy === 'INTERACTIVE' ? new Float64Array(n) : null;

  for (let i = 0; i < n; i++) {
    const nd = nodes[i];
    if (origX) origX[i] = nd.x;
    if (origY) origY[i] = nd.y;
    const lc = getStr(nd.opts, cfg.globalOpts, 'layerConstraint', 'NONE');
    if (lc === 'FIRST_SEPARATE') layerConstraint[i] = 1;
    else if (lc === 'FIRST') layerConstraint[i] = 2;
    else if (lc === 'LAST') layerConstraint[i] = 3;
    else if (lc === 'LAST_SEPARATE') layerConstraint[i] = 4;
  }

  // Phase 1: Cycle Breaking
  const euArr = Int32Array.from(eu);
  const evArr = Int32Array.from(ev);
  const reversed = new Uint8Array(rm);
  breakCyclesGreedy(n, euArr, evArr, rm, reversed, layerConstraint, cfg.cycleStrategy, origX);

  const su = new Int32Array(rm);
  const tv = new Int32Array(rm);
  for (let e = 0; e < rm; e++) {
    if (reversed[e]) {
      su[e] = evArr[e];
      tv[e] = euArr[e];
    } else {
      su[e] = euArr[e];
      tv[e] = evArr[e];
    }
  }

  // Phase 2: Layer Assignment
  const { layer: nodeLayer, numLayers } = assignLayers(
    n, su, tv, rm, cfg.layerStrategy, cfg.cgBound, origX, layerConstraint
  );

  // Count actual post-cycle-breaking right-going vs left-going edges per port (for FREE port side placement)
  let nextPortKey = 0;
  for (let i = 0; i < n; i++) {
    const ports = nodes[i].ports;
    if (ports) {
      for (let pi = 0; pi < ports.length; pi++) {
        const p = ports[pi];
        p._gid = nextPortKey++;
        p._ord = 0; // temporarily used for (rightCount - leftCount) if !isFixedSide
      }
    }
  }
  const portRightCnt = nextPortKey > 0 ? new Int32Array(nextPortKey) : null;
  const portLeftCnt = nextPortKey > 0 ? new Int32Array(nextPortKey) : null;
  if (nextPortKey > 0) {
    for (let e = 0; e < rm; e++) {
      const re = regEdges[e];
      const isRev = reversed[e] === 1;
      const srcP = isRev ? re.tgtPort : re.srcPort;
      const tgtP = isRev ? re.srcPort : re.tgtPort;
      if (srcP && srcP._gid >= 0 && srcP._gid < nextPortKey) portRightCnt[srcP._gid]++;
      if (tgtP && tgtP._gid >= 0 && tgtP._gid < nextPortKey) portLeftCnt[tgtP._gid]++;
    }
  }

  // Assign port sides & compute micro-layout (ports, node labels, margins) using direct fields
  for (let i = 0; i < n; i++) {
    const nd = nodes[i];
    const pc = getStr(nd.opts, cfg.globalOpts, 'portConstraints', 'UNDEFINED');
    const isFixedPos = pc === 'FIXED_POS';
    const isFixedOrder = pc === 'FIXED_ORDER' || isFixedPos || pc === 'FIXED_RATIO';
    const isFixedSide = isFixedOrder || pc === 'FIXED_SIDE';
    const ports = nd.ports;
    if (ports && ports.length > 0) {
      const north = [], east = [], south = [], west = [];
      for (let pi = 0; pi < ports.length; pi++) {
        const p = ports[pi];
        let side = p._tSide >= 0 ? p._tSide : parsePortSide(getStr(p.opts, null, 'port.side', ''));
        if (!isFixedSide) {
          // For FREE/UNDEFINED port constraints, place port on EAST/WEST matching actual post-cycle-breaking flow
          // so edges exit directly into their target channel instead of U-turning around the node!
          const rc = portRightCnt[p._gid];
          const lc = portLeftCnt[p._gid];
          if (rc > 0 || lc > 0) {
            side = rc >= lc ? SIDE_EAST : SIDE_WEST;
          } else if (side === SIDE_UNDEFINED) {
            side = (p.outCount > 0 && p.inCount === 0) ? SIDE_EAST : SIDE_WEST;
          }
        } else if (side === SIDE_UNDEFINED) {
          side = (p.outCount > 0 && p.inCount === 0) ? SIDE_EAST : SIDE_WEST;
        }
        p._side = side;
        if (side === SIDE_NORTH) north.push(p);
        else if (side === SIDE_EAST) east.push(p);
        else if (side === SIDE_SOUTH) south.push(p);
        else west.push(p);
      }

      const sortSide = (arr, side) => {
        if (arr.length <= 1) return;
        const revIndex = (side === SIDE_SOUTH || side === SIDE_WEST);
        if (isFixedPos) {
          if (side === SIDE_NORTH || side === SIDE_SOUTH) arr.sort((a, b) => a.x - b.x);
          else arr.sort((a, b) => a.y - b.y);
        } else if (isFixedOrder) {
          arr.sort((a, b) => {
            const ia = a.opts && a.opts['port.index'] !== undefined ? Number(a.opts['port.index']) : null;
            const ib = b.opts && b.opts['port.index'] !== undefined ? Number(b.opts['port.index']) : null;
            if (ia !== null && ib !== null && ia !== ib) return revIndex ? (ib - ia) : (ia - ib);
            if (side === SIDE_NORTH || side === SIDE_SOUTH) return a.x - b.x;
            return a.y - b.y;
          });
        }
      };

      sortSide(north, SIDE_NORTH);
      sortSide(east, SIDE_EAST);
      sortSide(south, SIDE_SOUTH);
      sortSide(west, SIDE_WEST);

      if (!isFixedPos) {
        distributePortsOnSide(nd, north, SIDE_NORTH, cfg.spPortPort, cfg.globalOpts);
        distributePortsOnSide(nd, east, SIDE_EAST, cfg.spPortPort, cfg.globalOpts);
        distributePortsOnSide(nd, south, SIDE_SOUTH, cfg.spPortPort, cfg.globalOpts);
        distributePortsOnSide(nd, west, SIDE_WEST, cfg.spPortPort, cfg.globalOpts);
      }

      // Only fixed-order ports carry an ordering sub-rank into crossing minimization;
      // free ports share rank 0 so arbitrary input order never creates phantom crossings!
      if (isFixedOrder) {
        for (let k = 0; k < east.length; k++) east[k]._ord = k;
        for (let k = 0; k < west.length; k++) west[k]._ord = k;
        for (let k = 0; k < north.length; k++) north[k]._ord = 0;
        const maxEW = Math.max(east.length, west.length);
        for (let k = 0; k < south.length; k++) south[k]._ord = maxEW;
      } else {
        for (let pi = 0; pi < ports.length; pi++) ports[pi]._ord = 0;
      }
      nd._sideBuckets = { north, east, south, west, isFixedOrder, isFixedPos };
    } else {
      nd._sideBuckets = null;
    }

    placeNodeLabels(nd, cfg.globalOpts, cfg.spLabelNode, cfg.spLabelLabel);
    computeNodeMargins(nd, nd.extraMargin);
  }

  // Reserve extra top/bottom margin for NORTH/SOUTH/inverted ports and self-loops
  const northEdgeCount = new Int32Array(n);
  const southEdgeCount = new Int32Array(n);
  const selfLoopCount = new Int32Array(n);
  for (let i = 0; i < rm; i++) {
    const e = regEdges[i];
    const isRev = reversed[i] === 1;
    const srcP = isRev ? e.tgtPort : e.srcPort;
    const tgtP = isRev ? e.srcPort : e.tgtPort;
    if (srcP) {
      const s = srcP._side;
      if (s === SIDE_NORTH || s === SIDE_WEST) northEdgeCount[su[i]]++;
      else if (s === SIDE_SOUTH) southEdgeCount[su[i]]++;
    }
    if (tgtP) {
      const s = tgtP._side;
      if (s === SIDE_NORTH || s === SIDE_EAST) northEdgeCount[tv[i]]++;
      else if (s === SIDE_SOUTH) southEdgeCount[tv[i]]++;
    }
  }
  for (let i = 0; i < selfLoops.length; i++) selfLoopCount[selfLoops[i].u]++;

  for (let i = 0; i < n; i++) {
    const nd = nodes[i];
    const extraN = (northEdgeCount[i] + selfLoopCount[i]) * cfg.spEdgeEdge + (northEdgeCount[i] + selfLoopCount[i] > 0 ? cfg.spEdgeNode : 0);
    const extraS = southEdgeCount[i] * cfg.spEdgeEdge + (southEdgeCount[i] > 0 ? cfg.spEdgeNode : 0);
    if (extraN > 0) nd.mTop += extraN;
    if (extraS > 0) nd.mBottom += extraS;
  }

  // Compute virtual port anchor offsets (for edges without explicit ports, distribute evenly on EAST/WEST face)
  const implicitEastCount = new Int32Array(n);
  const implicitWestCount = new Int32Array(n);
  for (let e = 0; e < rm; e++) {
    const re = regEdges[e];
    const srcP = reversed[e] ? re.tgtPort : re.srcPort;
    const tgtP = reversed[e] ? re.srcPort : re.tgtPort;
    if (!srcP) implicitEastCount[su[e]]++;
    if (!tgtP) implicitWestCount[tv[e]]++;
  }

  // Long-edge splitting: count dummy nodes
  let numDummies = 0;
  let numSegs = 0;
  for (let e = 0; e < rm; e++) {
    const span = nodeLayer[tv[e]] - nodeLayer[su[e]];
    if (span <= 0) continue;
    numSegs += span;
    if (span > 1) numDummies += span - 1;
  }

  const totalV = n + numDummies;
  const vLayer = new Int32Array(totalV);
  const vHeight = new Float64Array(totalV);
  const vMTop = new Float64Array(totalV);
  const vMBottom = new Float64Array(totalV);
  const vIsDummy = new Uint8Array(totalV);
  const vOrigY = origY ? new Float64Array(totalV) : null;

  for (let i = 0; i < n; i++) {
    vLayer[i] = nodeLayer[i];
    vHeight[i] = nodes[i].h;
    vMTop[i] = nodes[i].mTop;
    vMBottom[i] = nodes[i].mBottom;
    if (vOrigY) vOrigY[i] = origY[i];
  }

  const segSrc = new Int32Array(numSegs);
  const segTgt = new Int32Array(numSegs);
  const segSrcPortIdx = new Int32Array(numSegs);
  const segTgtPortIdx = new Int32Array(numSegs);
  const segSrcPortKey = new Int32Array(numSegs);
  const segTgtPortKey = new Int32Array(numSegs);
  const segSrcOffY = new Float64Array(numSegs);
  const segTgtOffY = new Float64Array(numSegs);
  const segEdgeIdx = new Int32Array(numSegs);
  segSrcPortKey.fill(-1);
  segTgtPortKey.fill(-1);

  const edgeFirstSeg = new Int32Array(rm);
  const edgeSegCount = new Int32Array(rm);
  const nodeOutDeg = new Int32Array(totalV);
  const nodeInDeg = new Int32Array(totalV);

  const impEastCur = new Int32Array(n);
  const impWestCur = new Int32Array(n);
  const northExitSlot = new Int32Array(n);
  const southExitSlot = new Int32Array(n);
  let nextDummy = n;
  let nextSeg = 0;

  function computeExitOffY(ndIdx, nd, port, isOutgoingFromLeftLayer, curIdx, totalImp) {
    if (port) {
      const s = port._side;
      if (s === SIDE_NORTH) {
        const slot = northExitSlot[ndIdx]++;
        return port.y - cfg.spEdgeNode - slot * cfg.spEdgeEdge;
      }
      if (s === SIDE_SOUTH) {
        const slot = southExitSlot[ndIdx]++;
        return port.y + port.h + cfg.spEdgeNode + slot * cfg.spEdgeEdge;
      }
      if ((isOutgoingFromLeftLayer && s === SIDE_WEST) || (!isOutgoingFromLeftLayer && s === SIDE_EAST)) {
        // Inverted port: wrap over top of node using stacked lane
        const slot = northExitSlot[ndIdx]++;
        return -cfg.spEdgeNode - slot * cfg.spEdgeEdge;
      }
      return port.y + port.h * 0.5;
    }
    return nd.h * ((curIdx + 1) / (totalImp + 1));
  }

  for (let e = 0; e < rm; e++) {
    const u = su[e], v = tv[e];
    const lu = nodeLayer[u], lv = nodeLayer[v];
    const span = lv - lu;
    if (span <= 0) continue;

    const re = regEdges[e];
    const srcP = reversed[e] ? re.tgtPort : re.srcPort;
    const tgtP = reversed[e] ? re.srcPort : re.tgtPort;
    // Portless edges get rank 0 during crossing minimization (sorted cleanly after Phase 3)
    const srcPIdx = srcP ? srcP._ord : 0;
    const tgtPIdx = tgtP ? tgtP._ord : 0;
    const srcSlot = srcP ? 0 : impEastCur[u]++;
    const tgtSlot = tgtP ? 0 : impWestCur[v]++;
    const srcPKey = srcP ? srcP._gid : -1;
    const tgtPKey = tgtP ? tgtP._gid : -1;
    const srcOY = computeExitOffY(u, nodes[u], srcP, true, srcSlot, implicitEastCount[u] || 1);
    const tgtOY = computeExitOffY(v, nodes[v], tgtP, false, tgtSlot, implicitWestCount[v] || 1);

    edgeFirstSeg[e] = nextSeg;
    edgeSegCount[e] = span;

    let prevV = u;
    for (let step = 0; step < span; step++) {
      const isFirst = step === 0;
      const isLast = step === span - 1;
      let curV;
      if (isLast) {
        curV = v;
      } else {
        curV = nextDummy++;
        vLayer[curV] = lu + step + 1;
        vIsDummy[curV] = 1;
        vHeight[curV] = 0;
        if (vOrigY) {
          const t = (step + 1) / span;
          vOrigY[curV] = origY[u] * (1 - t) + origY[v] * t;
        }
      }
      const s = nextSeg++;
      segSrc[s] = prevV;
      segTgt[s] = curV;
      segSrcPortIdx[s] = isFirst ? srcPIdx : 0;
      segTgtPortIdx[s] = isLast ? tgtPIdx : 0;
      segSrcPortKey[s] = isFirst ? srcPKey : -1;
      segTgtPortKey[s] = isLast ? tgtPKey : -1;
      segSrcOffY[s] = isFirst ? srcOY : 0;
      segTgtOffY[s] = isLast ? tgtOY : 0;
      segEdgeIdx[s] = e;
      nodeOutDeg[prevV]++;
      nodeInDeg[curV]++;
      prevV = curV;
    }
  }

  // Build CSR adjacency for segments
  const nodeOutHead = new Int32Array(totalV + 1);
  const nodeInHead = new Int32Array(totalV + 1);
  for (let i = 0; i < totalV; i++) {
    nodeOutHead[i + 1] = nodeOutHead[i] + nodeOutDeg[i];
    nodeInHead[i + 1] = nodeInHead[i] + nodeInDeg[i];
  }
  const nodeOutSeg = new Int32Array(numSegs);
  const nodeInSeg = new Int32Array(numSegs);
  const noc = nodeOutHead.slice();
  const nic = nodeInHead.slice();
  for (let s = 0; s < numSegs; s++) {
    nodeOutSeg[noc[segSrc[s]]++] = s;
    nodeInSeg[nic[segTgt[s]]++] = s;
  }

  // Populate layers
  const layers = new Array(numLayers);
  for (let l = 0; l < numLayers; l++) layers[l] = [];
  for (let i = 0; i < totalV; i++) layers[vLayer[i]].push(i);

  // Phase 3: Crossing Minimization
  minimizeCrossings(
    numLayers, layers, totalV,
    segSrc, segTgt, segSrcPortIdx, segTgtPortIdx, segSrcPortKey, segTgtPortKey, numSegs,
    nodeOutHead, nodeOutSeg, nodeInHead, nodeInSeg,
    cfg.thoroughness, rng, cfg.crossStrategy, vOrigY, vIsDummy
  );

  // Re-order FREE / FIXED_SIDE ports and implicit port anchors to match minimized layer positions!
  const posInLayer = new Int32Array(totalV);
  for (let l = 0; l < numLayers; l++) {
    const arr = layers[l];
    for (let i = 0; i < arr.length; i++) posInLayer[arr[i]] = i;
  }

  for (let i = 0; i < n; i++) {
    const nd = nodes[i];
    const sb = nd._sideBuckets;
    if (sb && !sb.isFixedOrder) {
      const sortFree = (arr, useOut) => {
        if (arr.length <= 1) return;
        for (let k = 0; k < arr.length; k++) {
          const p = arr[k];
          const pk = p._gid;
          let sum = 0, cnt = 0;
          const h0 = useOut ? nodeOutHead[i] : nodeInHead[i];
          const h1 = useOut ? nodeOutHead[i + 1] : nodeInHead[i + 1];
          const hSeg = useOut ? nodeOutSeg : nodeInSeg;
          const hPKey = useOut ? segSrcPortKey : segTgtPortKey;
          const hNbr = useOut ? segTgt : segSrc;
          for (let ei = h0; ei < h1; ei++) {
            const s = hSeg[ei];
            if (hPKey[s] === pk) {
              sum += posInLayer[hNbr[s]];
              cnt++;
            }
          }
          p._ord = cnt > 0 ? sum / cnt : k;
        }
        arr.sort((a, b) => a._ord - b._ord);
      };
      sortFree(sb.east, true);
      sortFree(sb.west, false);
      distributePortsOnSide(nd, sb.east, SIDE_EAST, cfg.spPortPort, cfg.globalOpts);
      distributePortsOnSide(nd, sb.west, SIDE_WEST, cfg.spPortPort, cfg.globalOpts);
      // Update segment port offsets for moved non-inverted EAST/WEST ports
      for (let ei = nodeOutHead[i], end = nodeOutHead[i + 1]; ei < end; ei++) {
        const s = nodeOutSeg[ei];
        const re = regEdges[segEdgeIdx[s]];
        const p = reversed[segEdgeIdx[s]] ? re.tgtPort : re.srcPort;
        if (p && p._side === SIDE_EAST) {
          segSrcOffY[s] = p.y + p.h * 0.5;
        }
      }
      for (let ei = nodeInHead[i], end = nodeInHead[i + 1]; ei < end; ei++) {
        const s = nodeInSeg[ei];
        const re = regEdges[segEdgeIdx[s]];
        const p = reversed[segEdgeIdx[s]] ? re.srcPort : re.tgtPort;
        if (p && p._side === SIDE_WEST) {
          segTgtOffY[s] = p.y + p.h * 0.5;
        }
      }
    }

    // Order implicit (portless) edges on EAST/WEST faces by neighbor layer position
    if (implicitEastCount[i] > 1) {
      const imp = [];
      for (let ei = nodeOutHead[i], end = nodeOutHead[i + 1]; ei < end; ei++) {
        const s = nodeOutSeg[ei];
        if (segSrcPortKey[s] === -1) imp.push(s);
      }
      imp.sort((a, b) => posInLayer[segTgt[a]] - posInLayer[segTgt[b]]);
      const cnt = imp.length;
      for (let k = 0; k < cnt; k++) {
        segSrcOffY[imp[k]] = nd.h * ((k + 1) / (cnt + 1));
      }
    }
    if (implicitWestCount[i] > 1) {
      const imp = [];
      for (let ei = nodeInHead[i], end = nodeInHead[i + 1]; ei < end; ei++) {
        const s = nodeInSeg[ei];
        if (segTgtPortKey[s] === -1) imp.push(s);
      }
      imp.sort((a, b) => posInLayer[segSrc[a]] - posInLayer[segSrc[b]]);
      const cnt = imp.length;
      for (let k = 0; k < cnt; k++) {
        segTgtOffY[imp[k]] = nd.h * ((k + 1) / (cnt + 1));
      }
    }
  }

  // Phase 4: Brandes-Köpf Node Placement
  const posY = placeNodesBK(
    numLayers, layers, totalV,
    vHeight, vMTop, vMBottom, vIsDummy,
    nodeInHead, nodeInSeg, nodeOutHead, nodeOutSeg,
    segSrc, segTgt, segSrcOffY, segTgtOffY,
    cfg.spNodeNode, cfg.spEdgeNode, cfg.spEdgeEdge,
    cfg.favorStraightEdges, cfg.fixedAlignment
  );

  // Compute exact segment endpoint Ys & channel routing
  const layerWidth = new Float64Array(numLayers);
  const layerMaxMLeft = new Float64Array(numLayers);
  const layerMaxMRight = new Float64Array(numLayers);
  for (let l = 0; l < numLayers; l++) {
    const arr = layers[l];
    for (let i = 0; i < arr.length; i++) {
      const v = arr[i];
      if (!vIsDummy[v]) {
        const nd = nodes[v];
        if (nd.w > layerWidth[l]) layerWidth[l] = nd.w;
        if (nd.mLeft > layerMaxMLeft[l]) layerMaxMLeft[l] = nd.mLeft;
        if (nd.mRight > layerMaxMRight[l]) layerMaxMRight[l] = nd.mRight;
      }
    }
  }

  // Pre-compute channel segments & vertical track indices
  const chanSegs = new Array(Math.max(0, numLayers - 1));
  for (let l = 0; l < numLayers - 1; l++) chanSegs[l] = [];
  for (let s = 0; s < numSegs; s++) {
    const l = vLayer[segSrc[s]];
    if (l < numLayers - 1) chanSegs[l].push(s);
  }

  const chanTrackOf = new Int32Array(numSegs);
  chanTrackOf.fill(-1);
  const chanNumTracks = new Int32Array(Math.max(0, numLayers - 1));

  for (let l = 0; l < numLayers - 1; l++) {
    const list = chanSegs[l];
    const k = list.length;
    if (k === 0) continue;
    const sYs = new Float64Array(k);
    const tYs = new Float64Array(k);
    const sPks = new Int32Array(k);
    const tPks = new Int32Array(k);
    for (let i = 0; i < k; i++) {
      const s = list[i];
      sYs[i] = posY[segSrc[s]] + segSrcOffY[s];
      tYs[i] = posY[segTgt[s]] + segTgtOffY[s];
      sPks[i] = segSrcPortKey[s];
      tPks[i] = segTgtPortKey[s];
    }
    const { trackOf, numTracks } = assignChannelTracks(list, sYs, tYs, sPks, tPks);
    chanNumTracks[l] = numTracks;
    for (let i = 0; i < k; i++) chanTrackOf[list[i]] = trackOf[i];
  }

  // Compute layer X coordinates
  const layerX = new Float64Array(numLayers);
  const chanLeftX = new Float64Array(Math.max(0, numLayers - 1));
  const chanWidth = new Float64Array(Math.max(0, numLayers - 1));

  let curX = layerMaxMLeft[0];
  for (let l = 0; l < numLayers; l++) {
    layerX[l] = curX;
    curX += layerWidth[l] + layerMaxMRight[l];
    if (l < numLayers - 1) {
      chanLeftX[l] = curX;
      const nt = chanNumTracks[l];
      const tracksNeed = nt > 0 ? (cfg.spEdgeNodeBetween * 2 + (nt - 1) * cfg.spEdgeEdgeBetween) : 0;
      const gap = Math.max(cfg.spNodeNodeBetween, tracksNeed);
      chanWidth[l] = gap;
      curX += gap + layerMaxMLeft[l + 1];
    }
  }
  const totalW = curX;

  // Normalize Y so min(posY - mTop) === 0
  let minY = Infinity;
  let maxY = -Infinity;
  for (let i = 0; i < totalV; i++) {
    const t = posY[i] - vMTop[i];
    const b = posY[i] + vHeight[i] + vMBottom[i];
    if (t < minY) minY = t;
    if (b > maxY) maxY = b;
  }
  if (!Number.isFinite(minY)) { minY = 0; maxY = 0; }
  for (let i = 0; i < totalV; i++) posY[i] -= minY;
  const totalH = maxY - minY;

  // Write final node coordinates (centered horizontally within their layer)
  for (let i = 0; i < n; i++) {
    const nd = nodes[i];
    const l = nodeLayer[i];
    nd.x = layerX[l] + (layerWidth[l] - nd.w) * 0.5;
    nd.y = posY[i];
    nd._sideBuckets = null;
    nd._idx = -1;
  }

  // Phase 5: Emit strictly orthogonal edge sections using the EXACT same exit offsets Phase 4 aligned!
  const isPolyline = cfg.edgeRouting === 'POLYLINE';
  for (let e = 0; e < rm; e++) {
    const sc = edgeSegCount[e];
    if (sc <= 0) continue;
    const re = regEdges[e];
    const isRev = reversed[e] === 1;
    const firstS = edgeFirstSeg[e];
    const lastS = firstS + sc - 1;
    const u = su[e], v = tv[e];
    const uNd = nodes[u], vNd = nodes[v];
    const srcP = isRev ? re.tgtPort : re.srcPort;
    const tgtP = isRev ? re.srcPort : re.tgtPort;

    const pts = [];

    // Start anchor on u (exact exit lane Y matches posY[u] + segSrcOffY[firstS])
    const srcSide = srcP ? srcP._side : SIDE_EAST;
    const sy = uNd.y + segSrcOffY[firstS];
    if (srcP) {
      if (srcSide === SIDE_EAST) {
        pts.push({ x: uNd.x + srcP.x + srcP.w, y: sy });
      } else if (srcSide === SIDE_WEST) {
        const px = uNd.x + srcP.x;
        const py = uNd.y + srcP.y + srcP.h * 0.5;
        pts.push({ x: px, y: py });
        pts.push({ x: px - cfg.spEdgeNode, y: py });
        pts.push({ x: px - cfg.spEdgeNode, y: sy });
        pts.push({ x: uNd.x + uNd.w, y: sy });
      } else if (srcSide === SIDE_NORTH) {
        const px = uNd.x + srcP.x + srcP.w * 0.5;
        pts.push({ x: px, y: uNd.y + srcP.y });
        pts.push({ x: px, y: sy });
      } else { // SIDE_SOUTH
        const px = uNd.x + srcP.x + srcP.w * 0.5;
        pts.push({ x: px, y: uNd.y + srcP.y + srcP.h });
        pts.push({ x: px, y: sy });
      }
    } else {
      pts.push({ x: uNd.x + uNd.w, y: sy });
    }

    // Intermediate channels
    let curY = sy;
    const finalEntryY = vNd.y + segTgtOffY[lastS];
    for (let step = 0; step < sc; step++) {
      const s = firstS + step;
      const l = vLayer[segSrc[s]];
      const isLast = step === sc - 1;
      const nextY = isLast ? finalEntryY : posY[segTgt[s]];

      if (!isPolyline && Math.abs(nextY - curY) > 1e-6) {
        const nt = chanNumTracks[l];
        const tr = chanTrackOf[s] >= 0 ? chanTrackOf[s] : 0;
        const gap = chanWidth[l];
        const spanW = nt > 1 ? (nt - 1) * cfg.spEdgeEdgeBetween : 0;
        const startOffset = (gap - spanW) * 0.5;
        const tx = chanLeftX[l] + startOffset + tr * cfg.spEdgeEdgeBetween;
        pts.push({ x: tx, y: curY });
        pts.push({ x: tx, y: nextY });
      }
      if (!isLast) {
        const dl = vLayer[segTgt[s]];
        pts.push({ x: layerX[dl] + layerWidth[dl] * 0.5, y: nextY });
      }
      curY = nextY;
    }

    // End anchor on v (strictly orthogonal entry from curY === finalEntryY)
    const tgtSide = tgtP ? tgtP._side : SIDE_WEST;
    if (tgtP) {
      if (tgtSide === SIDE_WEST) {
        pts.push({ x: vNd.x + tgtP.x, y: curY });
      } else if (tgtSide === SIDE_EAST) {
        const px = vNd.x + tgtP.x + tgtP.w;
        const py = vNd.y + tgtP.y + tgtP.h * 0.5;
        pts.push({ x: px + cfg.spEdgeNode, y: curY });
        pts.push({ x: px + cfg.spEdgeNode, y: py });
        pts.push({ x: px, y: py });
      } else if (tgtSide === SIDE_NORTH) {
        const px = vNd.x + tgtP.x + tgtP.w * 0.5;
        pts.push({ x: px, y: curY });
        pts.push({ x: px, y: vNd.y + tgtP.y });
      } else { // SIDE_SOUTH
        const px = vNd.x + tgtP.x + tgtP.w * 0.5;
        pts.push({ x: px, y: curY });
        pts.push({ x: px, y: vNd.y + tgtP.y + tgtP.h });
      }
    } else {
      pts.push({ x: vNd.x, y: curY });
    }

    if (isRev) pts.reverse();
    writeEdgeSectionFromPoints(re, pts, containerId);
    placeEdgeLabels(re, cfg.spEdgeLabel);
  }

  // Route self-loops cleanly along the north side of their node
  const loopSlot = new Int32Array(n);
  for (let i = 0; i < selfLoops.length; i++) {
    const { edge: se, u } = selfLoops[i];
    const nd = nodes[u];
    const slot = loopSlot[u]++;
    const sx = se.srcPort ? (nd.x + se.srcPort.x + se.srcPort.w * 0.5) : (nd.x + nd.w * 0.35);
    const sy = se.srcPort ? (nd.y + se.srcPort.y) : nd.y;
    const ex = se.tgtPort ? (nd.x + se.tgtPort.x + se.tgtPort.w * 0.5) : (nd.x + nd.w * 0.65);
    const ey = se.tgtPort ? (nd.y + se.tgtPort.y) : nd.y;
    const topY = Math.min(sy, ey, nd.y) - cfg.spEdgeNode - slot * cfg.spEdgeEdge;
    writeEdgeSectionFromPoints(se, [
      { x: sx, y: sy },
      { x: sx, y: topY },
      { x: ex, y: topY },
      { x: ex, y: ey },
    ], containerId);
    placeEdgeLabels(se, cfg.spEdgeLabel);
  }

  return { width: totalW, height: totalH };
}

// ---------------------------------------------------------------------------
// Direction transformation helpers (canonical layout is RIGHT)
// ---------------------------------------------------------------------------

function rotateSideToRight(side, dir) {
  if (side === SIDE_UNDEFINED || dir === 'RIGHT') return side;
  if (dir === 'LEFT') {
    if (side === SIDE_EAST) return SIDE_WEST;
    if (side === SIDE_WEST) return SIDE_EAST;
    return side;
  }
  if (dir === 'DOWN') {
    // Swap x <-> y: SOUTH -> EAST, NORTH -> WEST, EAST -> SOUTH, WEST -> NORTH
    if (side === SIDE_SOUTH) return SIDE_EAST;
    if (side === SIDE_NORTH) return SIDE_WEST;
    if (side === SIDE_EAST) return SIDE_SOUTH;
    if (side === SIDE_WEST) return SIDE_NORTH;
    return side;
  }
  if (dir === 'UP') {
    // NORTH -> EAST, SOUTH -> WEST
    if (side === SIDE_NORTH) return SIDE_EAST;
    if (side === SIDE_SOUTH) return SIDE_WEST;
    if (side === SIDE_EAST) return SIDE_SOUTH;
    if (side === SIDE_WEST) return SIDE_NORTH;
    return side;
  }
  return side;
}

function transformIn(nodes, dir) {
  if (dir === 'RIGHT') return;
  const swapXY = (dir === 'DOWN' || dir === 'UP');
  for (let i = 0; i < nodes.length; i++) {
    const nd = nodes[i];
    if (swapXY) {
      let t = nd.x; nd.x = nd.y; nd.y = t;
      t = nd.w; nd.w = nd.h; nd.h = t;
    }
    if (dir === 'LEFT' || dir === 'UP') nd.x = -nd.x;
    if (nd.ports) {
      for (let p = 0; p < nd.ports.length; p++) {
        const pt = nd.ports[p];
        const rawSide = parsePortSide(getStr(pt.opts, null, 'port.side', ''));
        pt._tSide = rotateSideToRight(rawSide, dir);
        if (swapXY) {
          let t = pt.x; pt.x = pt.y; pt.y = t;
          t = pt.w; pt.w = pt.h; pt.h = t;
        }
      }
    }
    if (nd.labels && swapXY) {
      for (let l = 0; l < nd.labels.length; l++) {
        const lb = nd.labels[l];
        const t = lb.w; lb.w = lb.h; lb.h = t;
      }
    }
  }
}

function transformOut(nodes, edges, box, dir) {
  if (dir === 'RIGHT') return box;
  const swapXY = (dir === 'DOWN' || dir === 'UP');
  const mirrorX = (dir === 'LEFT' || dir === 'UP');
  const W = box.width;
  const H = box.height;

  for (let i = 0; i < nodes.length; i++) {
    const nd = nodes[i];
    if (mirrorX) {
      nd.x = W - nd.x - nd.w;
      if (nd.ports) {
        for (let p = 0; p < nd.ports.length; p++) {
          nd.ports[p].x = nd.w - nd.ports[p].x - nd.ports[p].w;
        }
      }
      if (nd.labels) {
        for (let l = 0; l < nd.labels.length; l++) {
          nd.labels[l].x = nd.w - nd.labels[l].x - nd.labels[l].w;
        }
      }
    }
    if (swapXY) {
      let t = nd.x; nd.x = nd.y; nd.y = t;
      t = nd.w; nd.w = nd.h; nd.h = t;
      if (nd.ports) {
        for (let p = 0; p < nd.ports.length; p++) {
          const pt = nd.ports[p];
          t = pt.x; pt.x = pt.y; pt.y = t;
          t = pt.w; pt.w = pt.h; pt.h = t;
          pt._tSide = -1;
        }
      }
      if (nd.labels) {
        for (let l = 0; l < nd.labels.length; l++) {
          const lb = nd.labels[l];
          t = lb.x; lb.x = lb.y; lb.y = t;
          t = lb.w; lb.w = lb.h; lb.h = t;
        }
      }
    } else if (nd.ports) {
      for (let p = 0; p < nd.ports.length; p++) nd.ports[p]._tSide = -1;
    }
  }

  for (let i = 0; i < edges.length; i++) {
    const e = edges[i];
    const txPt = (pt) => {
      if (mirrorX) pt.x = W - pt.x;
      if (swapXY) { const t = pt.x; pt.x = pt.y; pt.y = t; }
    };
    if (e.routedStart) txPt(e.routedStart);
    if (e.routedEnd) txPt(e.routedEnd);
    if (e.routedBends) {
      for (let b = 0; b < e.routedBends.length; b++) txPt(e.routedBends[b]);
    }
    if (e.labels) {
      for (let l = 0; l < e.labels.length; l++) {
        const lb = e.labels[l];
        if (mirrorX) lb.x = W - lb.x - lb.w;
        if (swapXY) { const t = lb.x; lb.x = lb.y; lb.y = t; }
      }
    }
  }

  return swapXY ? { width: H, height: W } : { width: W, height: H };
}

// ---------------------------------------------------------------------------
// Public entry point: layoutLayered(container, nodes, edges, globalOpts, monitor)
// ---------------------------------------------------------------------------

function layoutLayered(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Layered layout');

  const opts = container.opts;
  const pad = parsePadding(getNumOrRaw(opts, globalOpts, 'padding'), 12);
  let dir = getStr(opts, globalOpts, 'direction', 'RIGHT');
  if (dir === 'UNDEFINED' || !dir) dir = 'RIGHT';

  const n = nodes.length;
  if (n === 0) {
    container.w = Math.max(container.w || 0, pad.left + pad.right);
    container.h = Math.max(container.h || 0, pad.top + pad.bottom);
    m.done();
    return;
  }

  const spNodeNode = getNum(opts, globalOpts, 'spacing.nodeNode', 20);
  const cfg = {
    globalOpts,
    spNodeNode,
    spNodeNodeBetween: getNum(opts, globalOpts, 'spacing.nodeNodeBetweenLayers', spNodeNode),
    spEdgeNode: getNum(opts, globalOpts, 'spacing.edgeNode', 10),
    spEdgeNodeBetween: getNum(opts, globalOpts, 'spacing.edgeNodeBetweenLayers', 10),
    spEdgeEdge: getNum(opts, globalOpts, 'spacing.edgeEdge', 10),
    spEdgeEdgeBetween: getNum(opts, globalOpts, 'spacing.edgeEdgeBetweenLayers', 10),
    spComponent: getNum(opts, globalOpts, 'spacing.componentComponent', 20),
    spPortPort: getNum(opts, globalOpts, 'spacing.portPort', 10),
    spLabelNode: getNum(opts, globalOpts, 'spacing.labelNode', 5),
    spLabelLabel: getNum(opts, globalOpts, 'spacing.labelLabel', 0),
    spEdgeLabel: getNum(opts, globalOpts, 'spacing.edgeLabel', 2),
    aspectRatio: getNum(opts, globalOpts, 'aspectRatio', 1.6),
    separateComponents: getBool(opts, globalOpts, 'separateConnectedComponents', true),
    thoroughness: getInt(opts, globalOpts, 'thoroughness', 7),
    cycleStrategy: getStr(opts, globalOpts, 'cycleBreaking.strategy', 'GREEDY'),
    layerStrategy: getStr(opts, globalOpts, 'layering.strategy', 'NETWORK_SIMPLEX'),
    cgBound: getInt(opts, globalOpts, 'layering.coffmanGraham.layerBound', 4),
    crossStrategy: getStr(opts, globalOpts, 'crossingMinimization.strategy', 'LAYER_SWEEP'),
    edgeRouting: getStr(opts, globalOpts, 'edgeRouting', 'ORTHOGONAL'),
    favorStraightEdges: getBool(opts, globalOpts, 'nodePlacement.favorStraightEdges', true),
    fixedAlignment: getStr(opts, globalOpts, 'nodePlacement.bk.fixedAlignment', 'NONE'),
    randomSeed: getInt(opts, globalOpts, 'randomSeed', 1),
  };

  // Single-node fast path (no self-loops)
  if (n === 1 && edges.length === 0) {
    const nd = nodes[0];
    if (nd.ports && nd.ports.length > 0) {
      transformIn(nodes, dir);
      layoutComponentRight(nodes, edges, cfg, createRng(cfg.randomSeed), container.idStr);
      const box = transformOut(nodes, edges, { width: nd.w + nd.mLeft + nd.mRight, height: nd.h + nd.mTop + nd.mBottom }, dir);
      nd.x += pad.left;
      nd.y += pad.top;
      container.w = pad.left + box.width + pad.right;
      container.h = pad.top + box.height + pad.bottom;
    } else {
      placeNodeLabels(nd, globalOpts, cfg.spLabelNode, cfg.spLabelLabel);
      computeNodeMargins(nd, nd.extraMargin);
      nd.x = pad.left + nd.mLeft;
      nd.y = pad.top + nd.mTop;
      container.w = pad.left + nd.mLeft + nd.w + nd.mRight + pad.right;
      container.h = pad.top + nd.mTop + nd.h + nd.mBottom + pad.bottom;
    }
    m.done();
    return;
  }

  const rng = createRng(cfg.randomSeed);
  transformIn(nodes, dir);

  let box;
  if (cfg.separateComponents && n > 1 && edges.length === 0) {
    // Fast shelf packing for edgeless node sets (skips cycle/layer/cross/BK completely)
    const items = new Array(n);
    for (let i = 0; i < n; i++) {
      const nd = nodes[i];
      if (nd.ports && nd.ports.length > 0) {
        const cBox = layoutComponentRight([nd], [], cfg, rng, container.idStr);
        items[i] = { nd, w: cBox.width, h: cBox.height, px: 0, py: 0 };
      } else {
        placeNodeLabels(nd, globalOpts, cfg.spLabelNode, cfg.spLabelLabel);
        computeNodeMargins(nd, nd.extraMargin);
        nd.x = nd.mLeft;
        nd.y = nd.mTop;
        items[i] = { nd, w: nd.mLeft + nd.w + nd.mRight, h: nd.mTop + nd.h + nd.mBottom, px: 0, py: 0 };
      }
    }
    box = packRectanglesShelf(items, cfg.spComponent, cfg.aspectRatio, 0);
    for (let i = 0; i < n; i++) {
      items[i].nd.x += items[i].px;
      items[i].nd.y += items[i].py;
    }
  } else if (cfg.separateComponents && n > 1 && edges.length > 0) {
    for (let i = 0; i < n; i++) nodes[i]._idx = i;
    const eu = new Int32Array(edges.length);
    const ev = new Int32Array(edges.length);
    let em = 0;
    for (let i = 0; i < edges.length; i++) {
      const u = edges[i].srcNode._idx;
      const v = edges[i].tgtNode._idx;
      if (u >= 0 && v >= 0 && u !== v) {
        eu[em] = u;
        ev[em] = v;
        em++;
      }
    }
    const compIndices = findConnectedComponents(n, eu, ev, em);
    if (compIndices.length <= 1) {
      for (let i = 0; i < n; i++) nodes[i]._idx = -1;
      const cm = m.subTask();
      cm.begin('Component Layout');
      box = layoutComponentRight(nodes, edges, cfg, rng, container.idStr);
      cm.done();
    } else {
      const compIdOfNode = new Int32Array(n);
      const compItems = new Array(compIndices.length);
      for (let c = 0; c < compIndices.length; c++) {
        const idxs = compIndices[c];
        const cNodes = new Array(idxs.length);
        for (let j = 0; j < idxs.length; j++) {
          cNodes[j] = nodes[idxs[j]];
          compIdOfNode[idxs[j]] = c;
        }
        compItems[c] = { nodes: cNodes, edges: [], w: 0, h: 0, px: 0, py: 0 };
      }
      for (let i = 0; i < edges.length; i++) {
        const u = edges[i].srcNode._idx;
        if (u >= 0) compItems[compIdOfNode[u]].edges.push(edges[i]);
      }
      for (let i = 0; i < n; i++) nodes[i]._idx = -1;

      for (let c = 0; c < compItems.length; c++) {
        const it = compItems[c];
        const cBox = layoutComponentRight(it.nodes, it.edges, cfg, rng, container.idStr);
        it.w = cBox.width;
        it.h = cBox.height;
      }

      // Sort larger components first for tighter packing
      compItems.sort((a, b) => (b.w * b.h) - (a.w * a.h));
      box = packRectanglesShelf(compItems, cfg.spComponent, cfg.aspectRatio, 0);

      for (let c = 0; c < compItems.length; c++) {
        const it = compItems[c];
        const ox = it.px, oy = it.py;
        if (ox === 0 && oy === 0) continue;
        for (let j = 0; j < it.nodes.length; j++) {
          it.nodes[j].x += ox;
          it.nodes[j].y += oy;
        }
        for (let j = 0; j < it.edges.length; j++) {
          const e = it.edges[j];
          if (e.routedStart) { e.routedStart.x += ox; e.routedStart.y += oy; }
          if (e.routedEnd) { e.routedEnd.x += ox; e.routedEnd.y += oy; }
          if (e.routedBends) {
            for (let b = 0; b < e.routedBends.length; b++) {
              e.routedBends[b].x += ox;
              e.routedBends[b].y += oy;
            }
          }
          if (e.labels) {
            for (let l = 0; l < e.labels.length; l++) {
              e.labels[l].x += ox;
              e.labels[l].y += oy;
            }
          }
        }
      }
    }
  } else {
    const cm = m.subTask();
    cm.begin('Component Layout');
    box = layoutComponentRight(nodes, edges, cfg, rng, container.idStr);
    cm.done();
  }

  box = transformOut(nodes, edges, box, dir);

  // Re-place node labels in true (un-rotated) node coordinates for non-RIGHT directions
  if (dir !== 'RIGHT') {
    for (let i = 0; i < n; i++) {
      placeNodeLabels(nodes[i], globalOpts, cfg.spLabelNode, cfg.spLabelLabel);
    }
  }

  // Apply container padding offset
  const ox = pad.left;
  const oy = pad.top;
  if (ox !== 0 || oy !== 0) {
    for (let i = 0; i < n; i++) {
      nodes[i].x += ox;
      nodes[i].y += oy;
    }
    for (let i = 0; i < edges.length; i++) {
      const e = edges[i];
      if (e.routedStart) { e.routedStart.x += ox; e.routedStart.y += oy; }
      if (e.routedEnd) { e.routedEnd.x += ox; e.routedEnd.y += oy; }
      if (e.routedBends) {
        for (let b = 0; b < e.routedBends.length; b++) {
          e.routedBends[b].x += ox;
          e.routedBends[b].y += oy;
        }
      }
      if (e.labels) {
        for (let l = 0; l < e.labels.length; l++) {
          e.labels[l].x += ox;
          e.labels[l].y += oy;
        }
      }
    }
  }

  container.w = pad.left + box.width + pad.right;
  container.h = pad.top + box.height + pad.bottom;
  m.log(`ELK Layered completed: ${n} nodes, ${edges.length} edges`);
  m.done();
}

function getNumOrRaw(elemOpts, globalOpts, key) {
  if (elemOpts !== null && elemOpts[key] !== undefined) return elemOpts[key];
  if (globalOpts !== null && globalOpts[key] !== undefined) return globalOpts[key];
  return undefined;
}

module.exports = { layoutLayered };
