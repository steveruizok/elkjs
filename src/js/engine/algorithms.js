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
  parseKVector,
  parseKVectorChain,
  unsupportedGraph,
  createRng,
} = require('./options');

const {
  placeNodeLabels,
  computeNodeMargins,
  writeEdgeSectionFromPoints,
  placeEdgeLabels,
  packRectanglesShelf,
  clipToRectBorder,
  findConnectedComponents,
  delaunayTriangulate,
} = require('./utils');

function getRaw(elemOpts, globalOpts, key) {
  if (elemOpts !== null && elemOpts[key] !== undefined) return elemOpts[key];
  if (globalOpts !== null && globalOpts[key] !== undefined) return globalOpts[key];
  return undefined;
}

function routeStraightEdges(edges, containerId, edgeLabelSpacing) {
  for (let i = 0; i < edges.length; i++) {
    const e = edges[i];
    const s = e.srcNode;
    const t = e.tgtNode;
    const scx = s.x + s.w * 0.5;
    const scy = s.y + s.h * 0.5;
    const tcx = t.x + t.w * 0.5;
    const tcy = t.y + t.h * 0.5;
    const sp = e.srcPort
      ? { x: s.x + e.srcPort.x + e.srcPort.w * 0.5, y: s.y + e.srcPort.y + e.srcPort.h * 0.5 }
      : clipToRectBorder(scx, scy, s.w, s.h, tcx, tcy);
    const tp = e.tgtPort
      ? { x: t.x + e.tgtPort.x + e.tgtPort.w * 0.5, y: t.y + e.tgtPort.y + e.tgtPort.h * 0.5 }
      : clipToRectBorder(tcx, tcy, t.w, t.h, scx, scy);
    writeEdgeSectionFromPoints(e, [sp, tp], containerId);
    placeEdgeLabels(e, edgeLabelSpacing);
  }
}

function shiftAndSizeContainer(container, nodes, edges, pad, defaultPad) {
  const n = nodes.length;
  if (n === 0) {
    container.w = Math.max(container.w || 0, pad.left + pad.right);
    container.h = Math.max(container.h || 0, pad.top + pad.bottom);
    return;
  }
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
  for (let i = 0; i < n; i++) {
    const nd = nodes[i];
    if (nd.x < minX) minX = nd.x;
    if (nd.y < minY) minY = nd.y;
    if (nd.x + nd.w > maxX) maxX = nd.x + nd.w;
    if (nd.y + nd.h > maxY) maxY = nd.y + nd.h;
  }
  const dx = pad.left - minX;
  const dy = pad.top - minY;
  if (dx !== 0 || dy !== 0) {
    for (let i = 0; i < n; i++) {
      nodes[i].x += dx;
      nodes[i].y += dy;
    }
    for (let i = 0; i < edges.length; i++) {
      const e = edges[i];
      if (e.routedStart) { e.routedStart.x += dx; e.routedStart.y += dy; }
      if (e.routedEnd) { e.routedEnd.x += dx; e.routedEnd.y += dy; }
      if (e.routedBends) {
        for (let b = 0; b < e.routedBends.length; b++) {
          e.routedBends[b].x += dx;
          e.routedBends[b].y += dy;
        }
      }
      if (e.labels) {
        for (let l = 0; l < e.labels.length; l++) {
          e.labels[l].x += dx;
          e.labels[l].y += dy;
        }
      }
    }
  }
  container.w = pad.left + (maxX - minX) + pad.right;
  container.h = pad.top + (maxY - minY) + pad.bottom;
}

// ---------------------------------------------------------------------------
// 1. Fixed Layout
// ---------------------------------------------------------------------------

function layoutFixed(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Fixed Layout');
  const pad = parsePadding(getRaw(container.opts, globalOpts, 'padding'), 15);
  const fixedSize = getBool(container.opts, globalOpts, 'nodeSize.fixedGraphSize', false);
  const spLabelNode = getNum(container.opts, globalOpts, 'spacing.labelNode', 5);
  const spLabelLabel = getNum(container.opts, globalOpts, 'spacing.labelLabel', 0);

  let maxX = 0;
  let maxY = 0;
  for (let i = 0; i < nodes.length; i++) {
    const nd = nodes[i];
    const posOpt = parseKVector(getRaw(nd.opts, null, 'position'));
    if (posOpt) {
      nd.x = posOpt.x;
      nd.y = posOpt.y;
    }
    placeNodeLabels(nd, globalOpts, spLabelNode, spLabelLabel);
    if (nd.x + nd.w > maxX) maxX = nd.x + nd.w;
    if (nd.y + nd.h > maxY) maxY = nd.y + nd.h;
  }

  for (let i = 0; i < edges.length; i++) {
    const e = edges[i];
    const bpOpt = parseKVectorChain(getRaw(e.opts, null, 'bendPoints'));
    if (bpOpt && bpOpt.length >= 2) {
      writeEdgeSectionFromPoints(e, bpOpt, container.idStr);
    } else if (bpOpt && bpOpt.length === 1) {
      writeEdgeSectionFromPoints(e, [bpOpt[0], bpOpt[0]], container.idStr);
    }
  }

  if (!fixedSize) {
    container.w = Math.max(maxX + pad.right, pad.left + pad.right);
    container.h = Math.max(maxY + pad.bottom, pad.top + pad.bottom);
  }
  m.done();
}

// ---------------------------------------------------------------------------
// 2. Box Layout
// ---------------------------------------------------------------------------

function layoutBox(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Box Layout');
  const pad = parsePadding(getRaw(container.opts, globalOpts, 'padding'), 15);
  const sp = getNum(container.opts, globalOpts, 'spacing.nodeNode', 15);
  const ar = getNum(container.opts, globalOpts, 'aspectRatio', 1.3);
  const spLabelNode = getNum(container.opts, globalOpts, 'spacing.labelNode', 5);
  const spLabelLabel = getNum(container.opts, globalOpts, 'spacing.labelLabel', 0);

  const items = nodes.map((nd) => {
    placeNodeLabels(nd, globalOpts, spLabelNode, spLabelLabel);
    return { nd, w: nd.w, h: nd.h, px: 0, py: 0 };
  });
  const box = packRectanglesShelf(items, sp, ar, 0);
  for (let i = 0; i < items.length; i++) {
    items[i].nd.x = pad.left + items[i].px;
    items[i].nd.y = pad.top + items[i].py;
  }
  routeStraightEdges(edges, container.idStr, 2);
  container.w = pad.left + box.width + pad.right;
  container.h = pad.top + box.height + pad.bottom;
  m.done();
}

// ---------------------------------------------------------------------------
// 3. Random Layout
// ---------------------------------------------------------------------------

function layoutRandom(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Random Layout');
  const pad = parsePadding(getRaw(container.opts, globalOpts, 'padding'), 15);
  const sp = getNum(container.opts, globalOpts, 'spacing.nodeNode', 15);
  const ar = getNum(container.opts, globalOpts, 'aspectRatio', 1.6);
  const seed = getInt(container.opts, globalOpts, 'randomSeed', 0);
  const rng = createRng(seed || 1337);

  const n = nodes.length;
  let totalArea = 0;
  for (let i = 0; i < n; i++) totalArea += (nodes[i].w + sp) * (nodes[i].h + sp);
  const area = Math.max(totalArea * 2.5, 100);
  const w = Math.sqrt(area * ar);
  const h = area / w;

  for (let i = 0; i < n; i++) {
    const nd = nodes[i];
    nd.x = pad.left + rng() * Math.max(0, w - nd.w);
    nd.y = pad.top + rng() * Math.max(0, h - nd.h);
  }
  routeStraightEdges(edges, container.idStr, 2);
  container.w = pad.left + w + pad.right;
  container.h = pad.top + h + pad.bottom;
  m.done();
}

// ---------------------------------------------------------------------------
// 4. MrTree Layout (O(N) Walker-Buchheim tidy tree algorithm)
// ---------------------------------------------------------------------------

function layoutMrTree(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Tree layout');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 12);
  const spNode = getNum(opts, globalOpts, 'spacing.nodeNode', 20);
  const spComp = getNum(opts, globalOpts, 'spacing.componentComponent', 20);
  const spEdgeNode = getNum(opts, globalOpts, 'spacing.edgeNode', 3);
  const ar = getNum(opts, globalOpts, 'aspectRatio', 1.6);
  let dir = getStr(opts, globalOpts, 'direction', 'DOWN');
  if (!dir || dir === 'UNDEFINED') dir = 'DOWN';
  const routingMode = getStr(opts, globalOpts, 'edgeRoutingMode', 'AVOID_OVERLAP');

  const n = nodes.length;
  if (n === 0) {
    container.w = pad.left + pad.right;
    container.h = pad.top + pad.bottom;
    m.done();
    return;
  }

  const horiz = (dir === 'RIGHT' || dir === 'LEFT');
  const nodeIdx = new Map();
  for (let i = 0; i < n; i++) nodeIdx.set(nodes[i], i);

  // Build adjacency & split into connected components
  const eu = new Int32Array(edges.length);
  const ev = new Int32Array(edges.length);
  const eMap = [];
  for (let i = 0; i < edges.length; i++) {
    const u = nodeIdx.get(edges[i].srcNode);
    const v = nodeIdx.get(edges[i].tgtNode);
    if (u !== undefined && v !== undefined && u !== v) {
      eu[eMap.length] = u;
      ev[eMap.length] = v;
      eMap.push(edges[i]);
    }
  }
  const em = eMap.length;
  const compIndices = findConnectedComponents(n, eu, ev, em);
  const compOf = new Int32Array(n);
  const compItems = compIndices.map((idxs, cid) => {
    for (let i = 0; i < idxs.length; i++) compOf[idxs[i]] = cid;
    return { idxs, edges: [], w: 0, h: 0, px: 0, py: 0 };
  });
  for (let i = 0; i < em; i++) compItems[compOf[eu[i]]].edges.push(eMap[i]);

  function layoutTreeComp(cNodes, cEdges) {
    const cn = cNodes.length;
    if (cn === 1) {
      cNodes[0].x = 0;
      cNodes[0].y = 0;
      return { width: cNodes[0].w, height: cNodes[0].h };
    }
    const localIdx = new Map();
    for (let i = 0; i < cn; i++) localIdx.set(cNodes[i], i);

    const outAdj = Array.from({ length: cn }, () => []);
    const indeg = new Int32Array(cn);
    for (let i = 0; i < cEdges.length; i++) {
      const u = localIdx.get(cEdges[i].srcNode);
      const v = localIdx.get(cEdges[i].tgtNode);
      if (u !== undefined && v !== undefined && u !== v) {
        outAdj[u].push(v);
        indeg[v]++;
      }
    }

    // Find roots (indeg === 0)
    const roots = [];
    for (let i = 0; i < cn; i++) if (indeg[i] === 0) roots.push(i);
    if (roots.length === 0) roots.push(0);

    // DFS/BFS treeify
    const visited = new Uint8Array(cn);
    const parent = new Int32Array(cn);
    parent.fill(-1);
    const children = Array.from({ length: cn }, () => []);
    const depth = new Int32Array(cn);
    const bfsQ = new Int32Array(cn);
    let qh = 0, qt = 0;
    for (let r = 0; r < roots.length; r++) {
      if (!visited[roots[r]]) {
        visited[roots[r]] = 1;
        bfsQ[qt++] = roots[r];
      }
    }
    while (qh < qt) {
      const u = bfsQ[qh++];
      const adj = outAdj[u];
      for (let i = 0; i < adj.length; i++) {
        const v = adj[i];
        if (!visited[v]) {
          visited[v] = 1;
          parent[v] = u;
          depth[v] = depth[u] + 1;
          children[u].push(v);
          bfsQ[qt++] = v;
        }
      }
    }
    for (let i = 0; i < cn; i++) {
      if (!visited[i]) {
        visited[i] = 1;
        roots.push(i);
        bfsQ[qt++] = i;
        while (qh < qt) {
          const u = bfsQ[qh++];
          const adj = outAdj[u];
          for (let j = 0; j < adj.length; j++) {
            const v = adj[j];
            if (!visited[v]) {
              visited[v] = 1;
              parent[v] = u;
              depth[v] = depth[u] + 1;
              children[u].push(v);
              bfsQ[qt++] = v;
            }
          }
        }
      }
    }

    // Add virtual super-root if multiple roots in this component
    let root = roots[0];
    let V = cn;
    const nodeW = new Float64Array(cn + 1);
    const nodeH = new Float64Array(cn + 1);
    for (let i = 0; i < cn; i++) {
      nodeW[i] = horiz ? cNodes[i].h : cNodes[i].w;
      nodeH[i] = horiz ? cNodes[i].w : cNodes[i].h;
    }
    const chList = children.slice();
    const parArr = new Int32Array(cn + 1);
    parArr.set(parent);
    parArr[cn] = -1;
    let usedSuper = false;
    if (roots.length > 1) {
      root = cn;
      V = cn + 1;
      chList.push(roots.slice());
      for (let r = 0; r < roots.length; r++) parArr[roots[r]] = root;
      for (let i = 0; i < cn; i++) depth[i]++;
      usedSuper = true;
    }

    // Iterative Walker-Buchheim O(N) tidy tree layout
    const prelim = new Float64Array(V);
    const mod = new Float64Array(V);
    const shift = new Float64Array(V);
    const change = new Float64Array(V);
    const thread = new Int32Array(V); thread.fill(-1);
    const ancestor = new Int32Array(V);
    const number = new Int32Array(V);
    const leftSib = new Int32Array(V); leftSib.fill(-1);
    for (let i = 0; i < V; i++) {
      ancestor[i] = i;
      const ch = chList[i];
      for (let j = 0; j < ch.length; j++) {
        number[ch[j]] = j;
        if (j > 0) leftSib[ch[j]] = ch[j - 1];
      }
    }

    function nextLeft(v) { const c = chList[v]; return c.length > 0 ? c[0] : thread[v]; }
    function nextRight(v) { const c = chList[v]; return c.length > 0 ? c[c.length - 1] : thread[v]; }
    function moveSubtree(wl, wr, s) {
      const subtrees = number[wr] - number[wl];
      if (subtrees <= 0) return;
      change[wr] -= s / subtrees;
      shift[wr] += s;
      change[wl] += s / subtrees;
      prelim[wr] += s;
      mod[wr] += s;
    }
    function executeShifts(v) {
      let sh = 0, chg = 0;
      const c = chList[v];
      for (let i = c.length - 1; i >= 0; i--) {
        const w = c[i];
        prelim[w] += sh;
        mod[w] += sh;
        chg += change[w];
        sh += shift[w] + chg;
      }
    }
    function getAncestor(vil, v, defAnc) {
      return parArr[ancestor[vil]] === parArr[v] ? ancestor[vil] : defAnc;
    }
    function apportion(v, defAnc) {
      const w = leftSib[v];
      if (w === -1) return defAnc;
      let vir = v, vor = v, vil = w, vol = chList[parArr[v]][0];
      let sir = mod[vir], sor = mod[vor], sil = mod[vil], sol = mod[vol];
      while (nextRight(vil) !== -1 && nextLeft(vir) !== -1) {
        vil = nextRight(vil);
        vir = nextLeft(vir);
        vol = nextLeft(vol);
        vor = nextRight(vor);
        ancestor[vor] = v;
        const dist = (prelim[vil] + sil) - (prelim[vir] + sir) + (nodeW[vil] + nodeW[vir]) * 0.5 + spNode;
        if (dist > 0) {
          moveSubtree(getAncestor(vil, v, defAnc), v, dist);
          sir += dist;
          sor += dist;
        }
        sil += mod[vil];
        sir += mod[vir];
        sol += mod[vol];
        sor += mod[vor];
      }
      if (nextRight(vil) !== -1 && nextRight(vor) === -1) {
        thread[vor] = nextRight(vil);
        mod[vor] += sil - sor;
      }
      if (nextLeft(vir) !== -1 && nextLeft(vol) === -1) {
        thread[vol] = nextLeft(vir);
        mod[vol] += sir - sol;
        defAnc = v;
      }
      return defAnc;
    }

    // Iterative post-order
    const post = [];
    const st = [root];
    const stVis = new Uint8Array(V);
    while (st.length > 0) {
      const u = st[st.length - 1];
      if (!stVis[u]) {
        stVis[u] = 1;
        const ch = chList[u];
        for (let i = ch.length - 1; i >= 0; i--) st.push(ch[i]);
      } else {
        st.pop();
        post.push(u);
      }
    }

    for (let i = 0; i < post.length; i++) {
      const v = post[i];
      const ch = chList[v];
      if (ch.length === 0) {
        const w = leftSib[v];
        prelim[v] = w !== -1 ? (prelim[w] + (nodeW[w] + nodeW[v]) * 0.5 + spNode) : 0;
      } else {
        let defAnc = ch[0];
        for (let j = 0; j < ch.length; j++) defAnc = apportion(ch[j], defAnc);
        executeShifts(v);
        const mid = (prelim[ch[0]] + prelim[ch[ch.length - 1]]) * 0.5;
        const w = leftSib[v];
        if (w !== -1) {
          prelim[v] = prelim[w] + (nodeW[w] + nodeW[v]) * 0.5 + spNode;
          mod[v] = prelim[v] - mid;
        } else {
          prelim[v] = mid;
        }
      }
    }

    // Pre-order: compute final primary X (breadth) and max level thickness
    const finalX = new Float64Array(V);
    let maxD = 0;
    for (let i = 0; i < cn; i++) if (depth[i] > maxD) maxD = depth[i];
    const levelH = new Float64Array(maxD + 2);
    const modSum = new Float64Array(V);
    const preSt = [root];
    while (preSt.length > 0) {
      const u = preSt.pop();
      const ms = parArr[u] !== -1 ? (modSum[parArr[u]] + mod[parArr[u]]) : 0;
      modSum[u] = ms;
      finalX[u] = prelim[u] + ms;
      if (u < cn) {
        const d = depth[u];
        if (nodeH[u] > levelH[d]) levelH[d] = nodeH[u];
      }
      const ch = chList[u];
      for (let i = ch.length - 1; i >= 0; i--) preSt.push(ch[i]);
    }

    const levelY = new Float64Array(maxD + 2);
    const startD = usedSuper ? 1 : 0;
    let curY = 0;
    for (let d = startD; d <= maxD; d++) {
      levelY[d] = curY;
      curY += levelH[d] + spNode;
    }

    let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
    for (let i = 0; i < cn; i++) {
      const d = depth[i];
      const bx = finalX[i] - nodeW[i] * 0.5;
      const by = levelY[d] + (levelH[d] - nodeH[i]) * 0.5;
      let nx, ny;
      if (dir === 'DOWN') { nx = bx; ny = by; }
      else if (dir === 'UP') { nx = bx; ny = (curY - spNode) - by - nodeH[i]; }
      else if (dir === 'RIGHT') { nx = by; ny = bx; }
      else { nx = (curY - spNode) - by - nodeH[i]; ny = bx; }
      cNodes[i].x = nx;
      cNodes[i].y = ny;
      if (nx < minX) minX = nx;
      if (ny < minY) minY = ny;
      if (nx + cNodes[i].w > maxX) maxX = nx + cNodes[i].w;
      if (ny + cNodes[i].h > maxY) maxY = ny + cNodes[i].h;
    }

    for (let i = 0; i < cn; i++) {
      cNodes[i].x -= minX;
      cNodes[i].y -= minY;
    }

    // Route tree edges cleanly (orthogonal stub between levels or straight middle-to-middle)
    if (routingMode === 'MIDDLE_TO_MIDDLE') {
      routeStraightEdges(cEdges, container.idStr, 2);
    } else {
      for (let i = 0; i < cEdges.length; i++) {
        const e = cEdges[i];
        const s = e.srcNode, t = e.tgtNode;
        if (dir === 'DOWN' || dir === 'UP') {
          const down = t.y >= s.y;
          const sx = s.x + s.w * 0.5;
          const sy = down ? s.y + s.h : s.y;
          const tx = t.x + t.w * 0.5;
          const ty = down ? t.y : t.y + t.h;
          const midY = down ? sy + spEdgeNode : sy - spEdgeNode;
          const endY = down ? ty - spEdgeNode : ty + spEdgeNode;
          if (Math.abs(sx - tx) < 1e-6) {
            writeEdgeSectionFromPoints(e, [{ x: sx, y: sy }, { x: tx, y: ty }], container.idStr);
          } else {
            writeEdgeSectionFromPoints(e, [
              { x: sx, y: sy },
              { x: sx, y: midY },
              { x: tx, y: endY },
              { x: tx, y: ty },
            ], container.idStr);
          }
        } else {
          const right = t.x >= s.x;
          const sx = right ? s.x + s.w : s.x;
          const sy = s.y + s.h * 0.5;
          const tx = right ? t.x : t.x + t.w;
          const ty = t.y + t.h * 0.5;
          const midX = right ? sx + spEdgeNode : sx - spEdgeNode;
          const endX = right ? tx - spEdgeNode : tx + spEdgeNode;
          if (Math.abs(sy - ty) < 1e-6) {
            writeEdgeSectionFromPoints(e, [{ x: sx, y: sy }, { x: tx, y: ty }], container.idStr);
          } else {
            writeEdgeSectionFromPoints(e, [
              { x: sx, y: sy },
              { x: midX, y: sy },
              { x: endX, y: ty },
              { x: tx, y: ty },
            ], container.idStr);
          }
        }
        placeEdgeLabels(e, 2);
      }
    }

    return { width: maxX - minX, height: maxY - minY };
  }

  for (let c = 0; c < compItems.length; c++) {
    const it = compItems[c];
    it.nodes = Array.from(it.idxs, (idx) => nodes[idx]);
    const box = layoutTreeComp(it.nodes, it.edges);
    it.w = box.width;
    it.h = box.height;
  }

  const totalBox = packRectanglesShelf(compItems, spComp, ar, 0);
  for (let c = 0; c < compItems.length; c++) {
    const it = compItems[c];
    const ox = pad.left + it.px;
    const oy = pad.top + it.py;
    for (let i = 0; i < it.nodes.length; i++) {
      it.nodes[i].x += ox;
      it.nodes[i].y += oy;
    }
    for (let i = 0; i < it.edges.length; i++) {
      const e = it.edges[i];
      if (e.routedStart) { e.routedStart.x += ox; e.routedStart.y += oy; }
      if (e.routedEnd) { e.routedEnd.x += ox; e.routedEnd.y += oy; }
      if (e.routedBends) {
        for (let b = 0; b < e.routedBends.length; b++) {
          e.routedBends[b].x += ox;
          e.routedBends[b].y += oy;
        }
      }
    }
  }
  container.w = pad.left + totalBox.width + pad.right;
  container.h = pad.top + totalBox.height + pad.bottom;
  m.done();
}

// ---------------------------------------------------------------------------
// 5. Radial Layout (Eades radial + exact AABB O(log R) overlap-free rings)
// ---------------------------------------------------------------------------

function layoutRadial(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Radial layout');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 12);
  const sp = getNum(opts, globalOpts, 'spacing.nodeNode', 15);
  const userRadius = getNum(opts, globalOpts, 'radius', 0);

  const n = nodes.length;
  if (n === 0) {
    container.w = pad.left + pad.right;
    container.h = pad.top + pad.bottom;
    m.done();
    return;
  }
  if (n === 1) {
    nodes[0].x = pad.left;
    nodes[0].y = pad.top;
    container.w = pad.left + nodes[0].w + pad.right;
    container.h = pad.top + nodes[0].h + pad.bottom;
    m.done();
    return;
  }

  const nodeIdx = new Map();
  let largestDiag = 0;
  for (let i = 0; i < n; i++) {
    nodeIdx.set(nodes[i], i);
    const d = Math.hypot(nodes[i].w, nodes[i].h);
    if (d > largestDiag) largestDiag = d;
  }

  const adj = Array.from({ length: n }, () => []);
  const indeg = new Int32Array(n);
  for (let i = 0; i < edges.length; i++) {
    const u = nodeIdx.get(edges[i].srcNode);
    const v = nodeIdx.get(edges[i].tgtNode);
    if (u !== undefined && v !== undefined && u !== v) {
      adj[u].push(v);
      indeg[v]++;
    }
  }

  let root = 0;
  for (let i = 0; i < n; i++) if (indeg[i] === 0) { root = i; break; }

  // BFS spanning tree
  const visited = new Uint8Array(n);
  const children = Array.from({ length: n }, () => []);
  const levels = [];
  const q = [root];
  const depth = new Int32Array(n);
  visited[root] = 1;
  let qh = 0;
  while (qh < q.length) {
    const u = q[qh++];
    const d = depth[u];
    if (!levels[d]) levels[d] = [];
    levels[d].push(u);
    for (let i = 0; i < adj[u].length; i++) {
      const v = adj[u][i];
      if (!visited[v]) {
        visited[v] = 1;
        depth[v] = d + 1;
        children[u].push(v);
        q.push(v);
      }
    }
  }
  // Attach any unreachable nodes as root children
  for (let i = 0; i < n; i++) {
    if (!visited[i]) {
      visited[i] = 1;
      depth[i] = 1;
      children[root].push(i);
      if (!levels[1]) levels[1] = [];
      levels[1].push(i);
    }
  }

  // Leaf counts bottom-up
  const leaves = new Int32Array(n);
  for (let i = q.length - 1; i >= 0; i--) {
    const u = q[i];
    const ch = children[u];
    if (ch.length === 0) leaves[u] = 1;
    else {
      let s = 0;
      for (let j = 0; j < ch.length; j++) s += leaves[ch[j]];
      leaves[u] = s;
    }
  }
  for (let i = 0; i < n; i++) if (leaves[i] === 0) leaves[i] = 1;

  // Assign wedge angles
  const angle = new Float64Array(n);
  const spanStart = new Float64Array(n);
  const spanEnd = new Float64Array(n);
  spanStart[root] = 0;
  spanEnd[root] = Math.PI * 2;
  for (let i = 0; i < q.length; i++) {
    const u = q[i];
    const ch = children[u];
    if (ch.length === 0) continue;
    let totalL = 0;
    for (let j = 0; j < ch.length; j++) totalL += leaves[ch[j]];
    let cur = spanStart[u];
    const totalA = spanEnd[u] - spanStart[u];
    for (let j = 0; j < ch.length; j++) {
      const c = ch[j];
      const w = totalA * (leaves[c] / totalL);
      spanStart[c] = cur;
      spanEnd[c] = cur + w;
      angle[c] = cur + w * 0.5;
      cur += w;
    }
  }

  const baseStep = userRadius > 0 ? userRadius : Math.max(largestDiag + sp, 60);
  const cx = new Float64Array(n);
  const cy = new Float64Array(n);

  function boxesOverlap(a, b) {
    const na = nodes[a], nb = nodes[b];
    const ax0 = cx[a] - na.w * 0.5 - sp * 0.5;
    const ax1 = cx[a] + na.w * 0.5 + sp * 0.5;
    const bx0 = cx[b] - nb.w * 0.5 - sp * 0.5;
    const bx1 = cx[b] + nb.w * 0.5 + sp * 0.5;
    if (ax1 <= bx0 + 1e-6 || bx1 <= ax0 + 1e-6) return false;
    const ay0 = cy[a] - na.h * 0.5 - sp * 0.5;
    const ay1 = cy[a] + na.h * 0.5 + sp * 0.5;
    const by0 = cy[b] - nb.h * 0.5 - sp * 0.5;
    const by1 = cy[b] + nb.h * 0.5 + sp * 0.5;
    return ay1 > by0 + 1e-6 && by1 > ay0 + 1e-6;
  }

  function placeRing(ring, r) {
    for (let i = 0; i < ring.length; i++) {
      const u = ring[i];
      cx[u] = Math.cos(angle[u]) * r;
      cy[u] = Math.sin(angle[u]) * r;
    }
  }

  function ringOverlaps(ring) {
    const k = ring.length;
    if (k < 2) return false;
    const win = Math.min(k - 1, 6);
    for (let i = 0; i < k; i++) {
      const a = ring[i];
      for (let w = 1; w <= win; w++) {
        const b = ring[(i + w) % k];
        if (a !== b && boxesOverlap(a, b)) return true;
      }
    }
    return false;
  }

  cx[root] = 0;
  cy[root] = 0;
  let prevOuter = Math.hypot(nodes[root].w, nodes[root].h) * 0.5 + sp;

  for (let d = 1; d < levels.length; d++) {
    const ring = levels[d];
    if (!ring || ring.length === 0) continue;
    ring.sort((a, b) => angle[a] - angle[b]);
    let maxHalf = 0;
    for (let i = 0; i < ring.length; i++) {
      const hd = Math.hypot(nodes[ring[i]].w, nodes[ring[i]].h) * 0.5;
      if (hd > maxHalf) maxHalf = hd;
    }
    let r = Math.max(d * baseStep, prevOuter + maxHalf);
    placeRing(ring, r);
    if (ringOverlaps(ring)) {
      let step = Math.max(8, baseStep * 0.5);
      while (ringOverlaps(ring) && r < 1e7) {
        r += step;
        step *= 2;
        placeRing(ring, r);
      }
      let hi = r;
      let lo = Math.max(prevOuter + maxHalf, r - step * 0.5);
      while (hi - lo > 0.5) {
        const mid = (lo + hi) * 0.5;
        placeRing(ring, mid);
        if (ringOverlaps(ring)) lo = mid;
        else hi = mid;
      }
      r = hi;
      placeRing(ring, r);
    }
    prevOuter = r + maxHalf + sp;
  }

  for (let i = 0; i < n; i++) {
    nodes[i].x = cx[i] - nodes[i].w * 0.5;
    nodes[i].y = cy[i] - nodes[i].h * 0.5;
  }
  routeStraightEdges(edges, container.idStr, 2);
  shiftAndSizeContainer(container, nodes, edges, pad, 12);
  m.done();
}

// ---------------------------------------------------------------------------
// Shared BFS warm-start for Force & Stress
// ---------------------------------------------------------------------------

function initBfsPositions(n, eu, ev, m, sizes, spacing, rng, px, py) {
  if (n === 1) { px[0] = 0; py[0] = 0; return; }
  const deg = new Int32Array(n);
  const indeg = new Int32Array(n);
  for (let i = 0; i < m; i++) {
    deg[eu[i]]++; deg[ev[i]]++;
    indeg[ev[i]]++;
  }
  const head = new Int32Array(n + 1);
  for (let i = 0; i < n; i++) head[i + 1] = head[i] + deg[i];
  const adj = new Int32Array(head[n]);
  const cur = head.slice();
  for (let i = 0; i < m; i++) {
    adj[cur[eu[i]]++] = ev[i];
    adj[cur[ev[i]]++] = eu[i];
  }

  const level = new Int32Array(n);
  level.fill(-1);
  const q = new Int32Array(n);
  let qh = 0, qt = 0;
  for (let i = 0; i < n; i++) {
    if (indeg[i] === 0) { level[i] = 0; q[qt++] = i; }
  }
  if (qt === 0) { level[0] = 0; q[qt++] = 0; }

  let maxL = 0;
  for (let s = 0; s < n; s++) {
    if (qh === qt && level[s] === -1) { level[s] = 0; q[qt++] = s; }
    while (qh < qt) {
      const u = q[qh++];
      const nl = level[u] + 1;
      for (let i = head[u], end = head[u + 1]; i < end; i++) {
        const v = adj[i];
        if (level[v] === -1) {
          level[v] = nl;
          if (nl > maxL) maxL = nl;
          q[qt++] = v;
        }
      }
    }
  }

  const levels = Array.from({ length: maxL + 1 }, () => []);
  const parentSum = new Float64Array(n);
  const orderInLv = new Int32Array(n);
  for (let i = 0; i < qt; i++) {
    const u = q[i];
    levels[level[u]].push(u);
  }
  // 2-pass lightweight barycenter ordering within BFS levels to untangle initial crossings
  for (let lv = 0; lv <= maxL; lv++) {
    const arr = levels[lv];
    if (lv > 0 && arr.length > 1) {
      for (let i = 0; i < arr.length; i++) {
        const u = arr[i];
        let s = 0, c = 0;
        for (let ei = head[u], end = head[u + 1]; ei < end; ei++) {
          const v = adj[ei];
          if (level[v] === lv - 1) { s += orderInLv[v]; c++; }
        }
        parentSum[u] = c > 0 ? s / c : i;
      }
      arr.sort((a, b) => parentSum[a] - parentSum[b]);
    }
    for (let i = 0; i < arr.length; i++) orderInLv[arr[i]] = i;
  }

  let avg = 0;
  for (let i = 0; i < n; i++) avg += sizes[i];
  const step = avg / n + Math.max(20, spacing);

  for (let i = 0; i < n; i++) {
    const lv = level[i];
    const cnt = levels[lv].length;
    px[i] = lv * step * 1.4 + (rng() - 0.5) * 2;
    py[i] = (orderInLv[i] - (cnt - 1) * 0.5) * step * 1.2 + (rng() - 0.5) * 2;
  }
}

// ---------------------------------------------------------------------------
// 6. Force Layout (SoA + Barnes-Hut Quadtree for Fruchterman-Reingold & Eades)
// ---------------------------------------------------------------------------

function createBarnesHut(cap) {
  let c = Math.max(64, cap);
  const state = {
    cap: c,
    count: 0,
    c0: new Int32Array(c), c1: new Int32Array(c), c2: new Int32Array(c), c3: new Int32Array(c),
    leaf: new Int32Array(c),
    cx: new Float64Array(c), cy: new Float64Array(c), hs: new Float64Array(c),
    comX: new Float64Array(c), comY: new Float64Array(c), mass: new Float64Array(c), effR: new Float64Array(c),
  };
  function grow(minC) {
    let nc = state.cap * 2;
    while (nc < minC) nc *= 2;
    const gi = (a) => { const b = new Int32Array(nc); b.set(a); return b; };
    const gf = (a) => { const b = new Float64Array(nc); b.set(a); return b; };
    state.c0 = gi(state.c0); state.c1 = gi(state.c1); state.c2 = gi(state.c2); state.c3 = gi(state.c3);
    state.leaf = gi(state.leaf);
    state.cx = gf(state.cx); state.cy = gf(state.cy); state.hs = gf(state.hs);
    state.comX = gf(state.comX); state.comY = gf(state.comY); state.mass = gf(state.mass); state.effR = gf(state.effR);
    state.cap = nc;
  }
  function alloc(x, y, h) {
    if (state.count >= state.cap) grow(state.cap * 2);
    const i = state.count++;
    state.c0[i] = state.c1[i] = state.c2[i] = state.c3[i] = state.leaf[i] = -1;
    state.cx[i] = x; state.cy[i] = y; state.hs[i] = h;
    state.comX[i] = state.comY[i] = state.mass[i] = state.effR[i] = 0;
    return i;
  }
  function child(cell, x, y) {
    const ccx = state.cx[cell], ccy = state.cy[cell], qh = state.hs[cell] * 0.5;
    const east = x >= ccx, south = y >= ccy;
    if (!east && !south) { if (state.c0[cell] === -1) state.c0[cell] = alloc(ccx - qh, ccy - qh, qh); return state.c0[cell]; }
    if (east && !south) { if (state.c1[cell] === -1) state.c1[cell] = alloc(ccx + qh, ccy - qh, qh); return state.c1[cell]; }
    if (!east) { if (state.c2[cell] === -1) state.c2[cell] = alloc(ccx - qh, ccy + qh, qh); return state.c2[cell]; }
    if (state.c3[cell] === -1) state.c3[cell] = alloc(ccx + qh, ccy + qh, qh);
    return state.c3[cell];
  }
  state.build = function (n, px, py, prio, rad) {
    let minX = px[0], maxX = px[0], minY = py[0], maxY = py[0];
    for (let i = 1; i < n; i++) {
      const x = px[i], y = py[i];
      if (x < minX) minX = x; if (x > maxX) maxX = x;
      if (y < minY) minY = y; if (y > maxY) maxY = y;
    }
    state.count = 0;
    alloc((minX + maxX) * 0.5, (minY + maxY) * 0.5, Math.max(Math.max(maxX - minX, maxY - minY) * 0.52, 1));
    for (let i = 0; i < n; i++) {
      let cell = 0, depth = 0;
      const x = px[i], y = py[i], m = prio[i], r = rad[i];
      while (true) {
        state.comX[cell] += x * m;
        state.comY[cell] += y * m;
        state.mass[cell] += m;
        state.effR[cell] += r * m;
        const internal = state.c0[cell] !== -1 || state.c1[cell] !== -1 || state.c2[cell] !== -1 || state.c3[cell] !== -1;
        if (!internal) {
          const ex = state.leaf[cell];
          if (ex === -1) { state.leaf[cell] = i; break; }
          if (depth >= 24) break;
          state.leaf[cell] = -1;
          const em = state.mass[cell] - m;
          if (em > 0) {
            const exx = state.comX[cell] - x * m;
            const eyy = state.comY[cell] - y * m;
            const err = state.effR[cell] - r * m;
            const eq = child(cell, exx / em, eyy / em);
            state.comX[eq] += exx; state.comY[eq] += eyy;
            state.mass[eq] += em; state.effR[eq] += err;
            state.leaf[eq] = ex;
          }
        }
        cell = child(cell, x, y);
        depth++;
      }
    }
    for (let i = 0; i < state.count; i++) {
      const m = state.mass[i];
      if (m > 0) { state.comX[i] /= m; state.comY[i] /= m; state.effR[i] /= m; }
    }
  };
  return state;
}

function layoutForce(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('ELK Force');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 12);
  const sp = getNum(opts, globalOpts, 'spacing.nodeNode', 80);
  const spComp = getNum(opts, globalOpts, 'spacing.componentComponent', 20);
  const ar = getNum(opts, globalOpts, 'aspectRatio', 1.6);
  const model = getStr(opts, globalOpts, 'model', 'EADES');
  const maxIters = getInt(opts, globalOpts, 'iterations', 300);
  const initTemp = getNum(opts, globalOpts, 'temperature', 0.001);
  const repFactor = getNum(opts, globalOpts, 'repulsion', 5.0);
  const interactive = getBool(opts, globalOpts, 'interactive', false);
  const seed = getInt(opts, globalOpts, 'randomSeed', 1);
  const rng = createRng(seed);

  const n = nodes.length;
  if (n === 0) {
    container.w = pad.left + pad.right;
    container.h = pad.top + pad.bottom;
    m.done();
    return;
  }

  const nodeIdx = new Map();
  for (let i = 0; i < n; i++) nodeIdx.set(nodes[i], i);
  const eu = new Int32Array(edges.length);
  const ev = new Int32Array(edges.length);
  const eList = [];
  for (let i = 0; i < edges.length; i++) {
    const u = nodeIdx.get(edges[i].srcNode);
    const v = nodeIdx.get(edges[i].tgtNode);
    if (u !== undefined && v !== undefined && u !== v) {
      eu[eList.length] = u;
      ev[eList.length] = v;
      eList.push(edges[i]);
    }
  }
  const em = eList.length;
  const comps = findConnectedComponents(n, eu, ev, em);
  const compOf = new Int32Array(n);
  const items = comps.map((idxs, cid) => {
    for (let i = 0; i < idxs.length; i++) compOf[idxs[i]] = cid;
    return { nodes: Array.from(idxs, (k) => nodes[k]), edges: [], w: 0, h: 0, px: 0, py: 0 };
  });
  for (let i = 0; i < em; i++) items[compOf[eu[i]]].edges.push(eList[i]);

  const isFR = model === 'FRUCHTERMAN_REINGOLD';

  for (let ci = 0; ci < items.length; ci++) {
    const cNodes = items[ci].nodes;
    const cEdges = items[ci].edges;
    const cn = cNodes.length;
    if (cn === 1) {
      cNodes[0].x = 0; cNodes[0].y = 0;
      items[ci].w = cNodes[0].w; items[ci].h = cNodes[0].h;
      continue;
    }

    const cm = m.subTask();
    cm.begin('Component Layout');

    const lIdx = new Map();
    const px = new Float64Array(cn);
    const py = new Float64Array(cn);
    const dx = new Float64Array(cn);
    const dy = new Float64Array(cn);
    const rad = new Float64Array(cn);
    const prio = new Float64Array(cn);
    const sizes = new Float64Array(cn);
    let totW = 0, totH = 0;
    for (let i = 0; i < cn; i++) {
      const nd = cNodes[i];
      lIdx.set(nd, i);
      px[i] = nd.x + nd.w * 0.5;
      py[i] = nd.y + nd.h * 0.5;
      rad[i] = Math.hypot(nd.w, nd.h) * 0.5;
      sizes[i] = Math.max(nd.w, nd.h);
      prio[i] = Math.max(0.01, getNum(nd.opts, null, 'priority', 1));
      totW += nd.w; totH += nd.h;
    }

    const ceu = new Int32Array(cEdges.length);
    const cev = new Int32Array(cEdges.length);
    const cew = new Float64Array(cEdges.length);
    for (let i = 0; i < cEdges.length; i++) {
      ceu[i] = lIdx.get(cEdges[i].srcNode);
      cev[i] = lIdx.get(cEdges[i].tgtNode);
      cew[i] = Math.max(0.01, getNum(cEdges[i].opts, null, 'priority', 1));
    }

    if (!interactive) {
      initBfsPositions(cn, ceu, cev, cEdges.length, sizes, sp, rng, px, py);
    }

    const bound = Math.max(cn * 16 + cEdges.length, 256);
    const useBH = cn > 400;
    const bh = useBH ? createBarnesHut(cn * 4) : null;
    const bhStack = useBH ? new Int32Array(256) : null;
    const kVal = Math.max(1e-3, Math.sqrt((totW * totH) / (2 * cn)) * sp * 0.01);
    const kSq = kVal * kVal;
    const invK = 1 / kVal;
    const sLen = Math.max(1e-3, sp);
    let temp = initTemp;
    const tempStep = maxIters > 0 ? temp / maxIters : temp;

    for (let iter = 0; iter < maxIters; iter++) {
      if (isFR && temp <= 0) break;
      const curT = temp;
      temp -= tempStep;
      dx.fill(0);
      dy.fill(0);

      if (!useBH) {
        const kSqT = kSq * curT;
        const kSqT100 = kSqT * 100;
        const rep100 = repFactor * 100;
        if (isFR) {
          for (let i = 0; i < cn; i++) {
            const xi = px[i], yi = py[i], ri = rad[i], pi = prio[i];
            let dxi = dx[i], dyi = dy[i];
            for (let j = i + 1; j < cn; j++) {
              let rx = px[j] - xi;
              let ry = py[j] - yi;
              const dSq = rx * rx + ry * ry;
              const len = dSq > 0 ? Math.sqrt(dSq) : 0.0141421356;
              if (dSq === 0) { rx = 0.01; ry = 0.01; }
              const d = len - ri - rad[j];
              const base = (d > 0 ? (kSqT / d) : kSqT100) / len;
              const fpi = base * pi;
              const fpj = base * prio[j];
              dx[j] += rx * fpi;
              dy[j] += ry * fpi;
              dxi -= rx * fpj;
              dyi -= ry * fpj;
            }
            dx[i] = dxi;
            dy[i] = dyi;
          }
        } else {
          for (let i = 0; i < cn; i++) {
            const xi = px[i], yi = py[i], ri = rad[i], pi = prio[i];
            let dxi = dx[i], dyi = dy[i];
            for (let j = i + 1; j < cn; j++) {
              let rx = px[j] - xi;
              let ry = py[j] - yi;
              const dSq = rx * rx + ry * ry;
              const len = dSq > 0 ? Math.sqrt(dSq) : 0.0141421356;
              if (dSq === 0) { rx = 0.01; ry = 0.01; }
              const d = len - ri - rad[j];
              const base = (d > 0 ? (repFactor / (d * d)) : rep100) / len;
              const fpi = base * pi;
              const fpj = base * prio[j];
              dx[j] += rx * fpi;
              dy[j] += ry * fpi;
              dxi -= rx * fpj;
              dyi -= ry * fpj;
            }
            dx[i] = dxi;
            dy[i] = dyi;
          }
        }
      } else {
        bh.build(cn, px, py, prio, rad);
        const { c0, c1, c2, c3, leaf, comX, comY, mass, hs, effR } = bh;
        for (let i = 0; i < cn; i++) {
          const xi = px[i], yi = py[i], ri = rad[i];
          let ax = 0, ay = 0, spTop = 0;
          bhStack[spTop++] = 0;
          while (spTop > 0) {
            const cell = bhStack[--spTop];
            const mc = mass[cell];
            if (mc <= 0) continue;
            const ch0 = c0[cell], ch1 = c1[cell], ch2 = c2[cell], ch3 = c3[cell];
            const isLeaf = ch0 === -1 && ch1 === -1 && ch2 === -1 && ch3 === -1;
            if (isLeaf && leaf[cell] === i) continue;
            let rx = xi - comX[cell], ry = yi - comY[cell];
            let dSq = rx * rx + ry * ry;
            const cw = hs[cell] * 2;
            if (isLeaf || cw * cw < 0.5625 * dSq) {
              if (dSq === 0) { rx = 0.01; ry = 0.01; dSq = 0.0002; }
              const len = Math.sqrt(dSq);
              const d = len - ri - effR[cell];
              const base = isFR
                ? (d > 0 ? (kSq / d) : (kSq * 100)) * curT * mc / len
                : (d > 0 ? (repFactor / (d * d)) : (repFactor * 100)) * mc / len;
              ax += rx * base;
              ay += ry * base;
            } else if (spTop + 4 < 256) {
              if (ch0 !== -1) bhStack[spTop++] = ch0;
              if (ch1 !== -1) bhStack[spTop++] = ch1;
              if (ch2 !== -1) bhStack[spTop++] = ch2;
              if (ch3 !== -1) bhStack[spTop++] = ch3;
            }
          }
          dx[i] = ax;
          dy[i] = ay;
        }
      }

      // Sparse edge attractions
      for (let e = 0; e < cEdges.length; e++) {
        const u = ceu[e], v = cev[e];
        const rx = px[v] - px[u], ry = py[v] - py[u];
        const dSq = rx * rx + ry * ry;
        if (dSq <= 0) continue;
        const len = Math.sqrt(dSq);
        const d = len - rad[u] - rad[v];
        if (isFR) {
          if (d > 0) {
            const att = (d * d * invK) * cew[e] * curT / len;
            dx[u] += rx * att; dy[u] += ry * att;
            dx[v] -= rx * att; dy[v] -= ry * att;
          }
        } else {
          const repRem = d > 0 ? (repFactor / (d * d)) : (repFactor * 100);
          const att = (d > 0 ? Math.log(d / sLen) : -100) * cew[e];
          const onV = (-repRem * prio[u] - att) / len;
          const onU = (-repRem * prio[v] - att) / len;
          dx[v] += rx * onV; dy[v] += ry * onV;
          dx[u] -= rx * onU; dy[u] -= ry * onU;
        }
      }

      let maxMoveSq = 0;
      for (let i = 0; i < cn; i++) {
        let mx = dx[i], my = dy[i];
        if (mx > bound) mx = bound; else if (mx < -bound) mx = -bound;
        if (my > bound) my = bound; else if (my < -bound) my = -bound;
        px[i] += mx;
        py[i] += my;
        const ms = mx * mx + my * my;
        if (ms > maxMoveSq) maxMoveSq = ms;
      }
      if (maxMoveSq < 1e-2 && iter > 20) break;
    }

    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    for (let i = 0; i < cn; i++) {
      const nd = cNodes[i];
      const nx = px[i] - nd.w * 0.5;
      const ny = py[i] - nd.h * 0.5;
      nd.x = nx; nd.y = ny;
      if (nx < minX) minX = nx; if (ny < minY) minY = ny;
      if (nx + nd.w > maxX) maxX = nx + nd.w; if (ny + nd.h > maxY) maxY = ny + nd.h;
    }
    for (let i = 0; i < cn; i++) { cNodes[i].x -= minX; cNodes[i].y -= minY; }
    items[ci].w = maxX - minX;
    items[ci].h = maxY - minY;
    cm.done();
  }

  const totalBox = packRectanglesShelf(items, spComp, ar, 0);
  for (let ci = 0; ci < items.length; ci++) {
    const ox = pad.left + items[ci].px;
    const oy = pad.top + items[ci].py;
    const cNodes = items[ci].nodes;
    for (let i = 0; i < cNodes.length; i++) { cNodes[i].x += ox; cNodes[i].y += oy; }
  }
  routeStraightEdges(edges, container.idStr, 2);
  container.w = pad.left + totalBox.width + pad.right;
  container.h = pad.top + totalBox.height + pad.bottom;
  m.done();
}

// ---------------------------------------------------------------------------
// 7. Stress Majorization (CSR BFS/Dijkstra + BFS warm start + SOR majorization)
// ---------------------------------------------------------------------------

function layoutStress(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('ELK Stress');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 12);
  const desiredLen = getNum(opts, globalOpts, 'desiredEdgeLength', 100);
  const eps = getNum(opts, globalOpts, 'epsilon', 1e-4);
  const iterLimit = getInt(opts, globalOpts, 'iterationLimit', 1e6);
  const dim = getStr(opts, globalOpts, 'dimension', 'XY');
  const spComp = getNum(opts, globalOpts, 'spacing.componentComponent', 20);
  const ar = getNum(opts, globalOpts, 'aspectRatio', 1.6);
  const interactive = getBool(opts, globalOpts, 'interactive', false);
  const rng = createRng(1);

  const n = nodes.length;
  if (n === 0) {
    container.w = pad.left + pad.right;
    container.h = pad.top + pad.bottom;
    m.done();
    return;
  }

  const nodeIdx = new Map();
  for (let i = 0; i < n; i++) nodeIdx.set(nodes[i], i);
  const eu = new Int32Array(edges.length);
  const ev = new Int32Array(edges.length);
  const eList = [];
  for (let i = 0; i < edges.length; i++) {
    const u = nodeIdx.get(edges[i].srcNode);
    const v = nodeIdx.get(edges[i].tgtNode);
    if (u !== undefined && v !== undefined && u !== v) {
      eu[eList.length] = u;
      ev[eList.length] = v;
      eList.push(edges[i]);
    }
  }
  const comps = findConnectedComponents(n, eu, ev, eList.length);
  const compOf = new Int32Array(n);
  const items = comps.map((idxs, cid) => {
    for (let i = 0; i < idxs.length; i++) compOf[idxs[i]] = cid;
    return { nodes: Array.from(idxs, (k) => nodes[k]), edges: [], w: 0, h: 0, px: 0, py: 0 };
  });
  for (let i = 0; i < eList.length; i++) items[compOf[eu[i]]].edges.push(eList[i]);

  const moveX = dim !== 'Y';
  const moveY = dim !== 'X';

  for (let ci = 0; ci < items.length; ci++) {
    const cNodes = items[ci].nodes;
    const cEdges = items[ci].edges;
    const cn = cNodes.length;
    if (cn === 1) {
      cNodes[0].x = 0; cNodes[0].y = 0;
      items[ci].w = cNodes[0].w; items[ci].h = cNodes[0].h;
      continue;
    }

    const sm = m.subTask();
    sm.begin('Stress Majorization');

    const lIdx = new Map();
    const px = new Float64Array(cn);
    const py = new Float64Array(cn);
    const fixed = new Uint8Array(cn);
    const sizes = new Float64Array(cn);
    for (let i = 0; i < cn; i++) {
      const nd = cNodes[i];
      lIdx.set(nd, i);
      px[i] = nd.x + nd.w * 0.5;
      py[i] = nd.y + nd.h * 0.5;
      fixed[i] = getBool(nd.opts, null, 'fixed', false) ? 1 : 0;
      sizes[i] = Math.max(nd.w, nd.h);
    }

    const ceu = new Int32Array(cEdges.length);
    const cev = new Int32Array(cEdges.length);
    const deg = new Int32Array(cn);
    let hasCustom = false;
    for (let i = 0; i < cEdges.length; i++) {
      const u = lIdx.get(cEdges[i].srcNode);
      const v = lIdx.get(cEdges[i].tgtNode);
      ceu[i] = u; cev[i] = v;
      deg[u]++; deg[v]++;
      if (!hasCustom && cEdges[i].opts && cEdges[i].opts['desiredEdgeLength'] !== undefined) hasCustom = true;
    }

    const head = new Int32Array(cn + 1);
    for (let i = 0; i < cn; i++) head[i + 1] = head[i] + deg[i];
    const adj = new Int32Array(head[cn]);
    const adjLen = hasCustom ? new Float64Array(head[cn]) : null;
    const cur = head.slice();
    for (let i = 0; i < cEdges.length; i++) {
      const u = ceu[i], v = cev[i];
      const cu = cur[u]++, cv = cur[v]++;
      adj[cu] = v; adj[cv] = u;
      if (hasCustom) {
        const el = getNum(cEdges[i].opts, null, 'desiredEdgeLength', desiredLen);
        adjLen[cu] = el; adjLen[cv] = el;
      }
    }

    // APSP into flat cn*cn Float64Array
    const apsp = new Float64Array(cn * cn);
    if (!hasCustom) {
      const q = new Int32Array(cn);
      const hops = new Int32Array(cn);
      for (let s = 0; s < cn; s++) {
        hops.fill(-1);
        hops[s] = 0;
        let qh = 0, qt = 1;
        q[0] = s;
        while (qh < qt) {
          const u = q[qh++];
          const nh = hops[u] + 1;
          for (let i = head[u], end = head[u + 1]; i < end; i++) {
            const v = adj[i];
            if (hops[v] === -1) { hops[v] = nh; q[qt++] = v; }
          }
        }
        const row = s * cn;
        for (let j = 0; j < cn; j++) apsp[row + j] = hops[j] >= 0 ? hops[j] * desiredLen : desiredLen * cn;
      }
    } else {
      const dist = new Float64Array(cn);
      let hNodes = new Int32Array(Math.max(32, head[cn] + cn));
      let hDists = new Float64Array(hNodes.length);
      for (let s = 0; s < cn; s++) {
        dist.fill(1e12);
        dist[s] = 0;
        let hs = 1;
        hNodes[0] = s; hDists[0] = 0;
        while (hs > 0) {
          const u = hNodes[0], du = hDists[0];
          hs--;
          if (hs > 0) {
            const ln = hNodes[hs], ld = hDists[hs];
            let idx = 0;
            const half = hs >>> 1;
            while (idx < half) {
              let ch = (idx << 1) + 1;
              if (ch + 1 < hs && hDists[ch + 1] < hDists[ch]) ch++;
              if (ld <= hDists[ch]) break;
              hNodes[idx] = hNodes[ch]; hDists[idx] = hDists[ch];
              idx = ch;
            }
            hNodes[idx] = ln; hDists[idx] = ld;
          }
          if (du > dist[u]) continue;
          for (let i = head[u], end = head[u + 1]; i < end; i++) {
            const v = adj[i], nd = du + adjLen[i];
            if (nd < dist[v]) {
              dist[v] = nd;
              if (hs >= hNodes.length) {
                const nn = new Int32Array(hs * 2); nn.set(hNodes); hNodes = nn;
                const nda = new Float64Array(hs * 2); nda.set(hDists); hDists = nda;
              }
              let idx = hs++;
              while (idx > 0) {
                const p = (idx - 1) >>> 1;
                if (hDists[p] <= nd) break;
                hNodes[idx] = hNodes[p]; hDists[idx] = hDists[p];
                idx = p;
              }
              hNodes[idx] = v; hDists[idx] = nd;
            }
          }
        }
        apsp.set(dist, s * cn);
      }
    }

    const wFlat = new Float64Array(cn * cn);
    const wSum = new Float64Array(cn);
    for (let i = 0; i < cn; i++) {
      const row = i * cn;
      let rs = 0;
      for (let j = 0; j < cn; j++) {
        if (i === j) continue;
        const d = apsp[row + j];
        const w = d > 0 ? 1 / (d * d) : 0;
        wFlat[row + j] = w;
        rs += w;
      }
      wSum[i] = rs;
    }

    // Fast BFS warm start (skips ELK's slow Force pre-layout!)
    if (!interactive) {
      initBfsPositions(cn, ceu, cev, cEdges.length, sizes, desiredLen, rng, px, py);
    }

    function computeStress() {
      let s = 0;
      for (let i = 0; i < cn; i++) {
        const xi = px[i], yi = py[i], row = i * cn;
        for (let j = i + 1; j < cn; j++) {
          const dx = xi - px[j], dy = yi - py[j];
          const diff = Math.sqrt(dx * dx + dy * dy) - apsp[row + j];
          s += wFlat[row + j] * diff * diff;
        }
      }
      return s;
    }

    const prevX = new Float64Array(cn);
    const prevY = new Float64Array(cn);
    let prevStress = computeStress();
    let omega = 1.45;
    const cap = Math.min(iterLimit, 300);

    for (let iter = 0; iter < cap; iter++) {
      prevX.set(px);
      prevY.set(py);
      for (let u = 0; u < cn; u++) {
        if (fixed[u]) continue;
        const ws = wSum[u];
        if (ws <= 0) continue;
        const ux = px[u], uy = py[u], row = u * cn;
        let xd = 0, yd = 0;
        for (let v = 0; v < cn; v++) {
          if (u === v) continue;
          const vx = px[v], vy = py[v];
          const dx = ux - vx, dy = uy - vy;
          const dSq = dx * dx + dy * dy;
          if (dSq > 0) {
            const w = wFlat[row + v];
            const sc = apsp[row + v] / Math.sqrt(dSq);
            if (moveX) xd += w * (vx + dx * sc);
            if (moveY) yd += w * (vy + dy * sc);
          }
        }
        if (moveX) px[u] = ux + omega * (xd / ws - ux);
        if (moveY) py[u] = uy + omega * (yd / ws - uy);
      }
      const curStress = computeStress();
      if (curStress > prevStress && omega > 1.0) {
        px.set(prevX);
        py.set(prevY);
        omega = 1.0;
        continue;
      }
      if (prevStress === 0 || (prevStress - curStress) / prevStress < eps) break;
      prevStress = curStress;
    }

    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    for (let i = 0; i < cn; i++) {
      const nd = cNodes[i];
      nd.x = px[i] - nd.w * 0.5;
      nd.y = py[i] - nd.h * 0.5;
      if (nd.x < minX) minX = nd.x; if (nd.y < minY) minY = nd.y;
      if (nd.x + nd.w > maxX) maxX = nd.x + nd.w; if (nd.y + nd.h > maxY) maxY = nd.y + nd.h;
    }
    for (let i = 0; i < cn; i++) { cNodes[i].x -= minX; cNodes[i].y -= minY; }
    items[ci].w = maxX - minX;
    items[ci].h = maxY - minY;
    sm.log(`Stress majorization converged in ${cn} nodes`);
    sm.done();
  }

  const totalBox = packRectanglesShelf(items, spComp, ar, 0);
  for (let ci = 0; ci < items.length; ci++) {
    const ox = pad.left + items[ci].px;
    const oy = pad.top + items[ci].py;
    for (let i = 0; i < items[ci].nodes.length; i++) {
      items[ci].nodes[i].x += ox;
      items[ci].nodes[i].y += oy;
    }
  }
  routeStraightEdges(edges, container.idStr, 2);
  container.w = pad.left + totalBox.width + pad.right;
  container.h = pad.top + totalBox.height + pad.bottom;
  m.done();
}

// ---------------------------------------------------------------------------
// 8. Rectangle Packing (tight shelf/row compaction)
// ---------------------------------------------------------------------------

function layoutRectPacking(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Rectangle Packing');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 15);
  const sp = getNum(opts, globalOpts, 'spacing.nodeNode', 15);
  const ar = getNum(opts, globalOpts, 'aspectRatio', 1.3);
  const targetW = getNum(opts, globalOpts, 'widthApproximation.targetWidth', -1);

  const items = nodes.map((nd) => ({ nd, w: nd.w, h: nd.h, px: 0, py: 0 }));
  items.sort((a, b) => (b.h - a.h) || (b.w - a.w));
  const box = packRectanglesShelf(items, sp, ar, targetW);
  for (let i = 0; i < items.length; i++) {
    items[i].nd.x = pad.left + items[i].px;
    items[i].nd.y = pad.top + items[i].py;
  }
  // ELK rectpacking does not route edges (matches upstream behavior)
  container.w = pad.left + box.width + pad.right;
  container.h = pad.top + box.height + pad.bottom;
  m.done();
}

// ---------------------------------------------------------------------------
// 9. DisCo (Disconnected Component Compaction)
// ---------------------------------------------------------------------------

function layoutDisCo(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('DisCo Compaction');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 12);
  const sp = getNum(opts, globalOpts, 'spacing.componentComponent', 20);
  const ar = getNum(opts, globalOpts, 'aspectRatio', 1.0);

  const n = nodes.length;
  if (n === 0) {
    container.w = pad.left + pad.right;
    container.h = pad.top + pad.bottom;
    m.done();
    return;
  }

  const nodeIdx = new Map();
  for (let i = 0; i < n; i++) nodeIdx.set(nodes[i], i);
  const eu = new Int32Array(edges.length);
  const ev = new Int32Array(edges.length);
  let em = 0;
  for (let i = 0; i < edges.length; i++) {
    const u = nodeIdx.get(edges[i].srcNode);
    const v = nodeIdx.get(edges[i].tgtNode);
    if (u !== undefined && v !== undefined && u !== v) {
      eu[em] = u; ev[em] = v; em++;
    }
  }
  const comps = findConnectedComponents(n, eu, ev, em);
  const items = comps.map((idxs) => {
    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    for (let i = 0; i < idxs.length; i++) {
      const nd = nodes[idxs[i]];
      if (nd.x < minX) minX = nd.x; if (nd.y < minY) minY = nd.y;
      if (nd.x + nd.w > maxX) maxX = nd.x + nd.w; if (nd.y + nd.h > maxY) maxY = nd.y + nd.h;
    }
    return { idxs, minX, minY, w: maxX - minX, h: maxY - minY, px: 0, py: 0 };
  });

  // Pack largest perimeter first (Freivalds-Dogrusoz-Kikusts heuristic) using tight shelf packing
  items.sort((a, b) => (b.w + b.h) - (a.w + a.h));
  const box = packRectanglesShelf(items, sp, ar, 0);

  const compOfNode = new Int32Array(n);
  for (let ci = 0; ci < items.length; ci++) {
    const it = items[ci];
    const dx = pad.left + it.px - it.minX;
    const dy = pad.top + it.py - it.minY;
    for (let i = 0; i < it.idxs.length; i++) {
      const idx = it.idxs[i];
      compOfNode[idx] = ci;
      nodes[idx].x += dx;
      nodes[idx].y += dy;
    }
    it.dx = dx;
    it.dy = dy;
  }
  // ELK DisCo translates existing edge sections with their component rather than inventing new routes
  for (let i = 0; i < edges.length; i++) {
    const e = edges[i];
    const je = e.js;
    if (Array.isArray(je.sections) && je.sections.length > 0) {
      const u = nodeIdx.get(e.srcNode);
      if (u === undefined) continue;
      const it = items[compOfNode[u]];
      for (let s = 0; s < je.sections.length; s++) {
        const sec = je.sections[s];
        if (sec.startPoint) { sec.startPoint.x += it.dx; sec.startPoint.y += it.dy; }
        if (sec.endPoint) { sec.endPoint.x += it.dx; sec.endPoint.y += it.dy; }
        if (Array.isArray(sec.bendPoints)) {
          for (let b = 0; b < sec.bendPoints.length; b++) {
            sec.bendPoints[b].x += it.dx;
            sec.bendPoints[b].y += it.dy;
          }
        }
      }
    }
  }
  container.w = pad.left + box.width + pad.right;
  container.h = pad.top + box.height + pad.bottom;
  m.done();
}

// ---------------------------------------------------------------------------
// Shared SPOrE helpers: Kruskal MST rooted at rootIdx + overlap factor
// ---------------------------------------------------------------------------

function rectOverlapFactor(ax, ay, aw, ah, bx, by, bw, bh) {
  const acx = ax + aw * 0.5, acy = ay + ah * 0.5;
  const bcx = bx + bw * 0.5, bcy = by + bh * 0.5;
  const dx = Math.abs(bcx - acx);
  const dy = Math.abs(bcy - acy);
  const hw = (aw + bw) * 0.5;
  const hh = (ah + bh) * 0.5;
  if (dx >= hw || dy >= hh) return 1.0;
  if (dx === 0 && dy === 0) return Infinity;
  const tx = dx > 1e-12 ? hw / dx : Infinity;
  const ty = dy > 1e-12 ? hh / dy : Infinity;
  return Math.max(1.0, Math.min(tx, ty));
}

function buildRootedMst(n, eu, ev, costs, m, rootIdx) {
  const order = new Int32Array(m);
  for (let i = 0; i < m; i++) order[i] = i;
  order.sort((a, b) => costs[a] - costs[b]);

  const parent = new Int32Array(n);
  for (let i = 0; i < n; i++) parent[i] = i;
  function find(x) {
    let r = x;
    while (parent[r] !== r) r = parent[r];
    while (x !== r) { const nxt = parent[x]; parent[x] = r; x = nxt; }
    return r;
  }

  const adj = Array.from({ length: n }, () => []);
  let added = 0;
  for (let i = 0; i < m && added < n - 1; i++) {
    const e = order[i];
    const u = eu[e], v = ev[e];
    const ru = find(u), rv = find(v);
    if (ru !== rv) {
      parent[rv] = ru;
      adj[u].push(v);
      adj[v].push(u);
      added++;
    }
  }

  const children = Array.from({ length: n }, () => []);
  const vis = new Uint8Array(n);
  const q = new Int32Array(n);
  let qh = 0, qt = 0;
  vis[rootIdx] = 1;
  q[qt++] = rootIdx;
  while (qh < qt) {
    const u = q[qh++];
    const a = adj[u];
    for (let i = 0; i < a.length; i++) {
      const v = a[i];
      if (!vis[v]) {
        vis[v] = 1;
        children[u].push(v);
        q[qt++] = v;
      }
    }
  }
  return children;
}

function findCenterRoot(cx, cy, n) {
  let mx = 0, my = 0;
  for (let i = 0; i < n; i++) { mx += cx[i]; my += cy[i]; }
  mx /= n; my /= n;
  let best = 0, bestD = Infinity;
  for (let i = 0; i < n; i++) {
    const d = (cx[i] - mx) * (cx[i] - mx) + (cy[i] - my) * (cy[i] - my);
    if (d < bestD) { bestD = d; best = i; }
  }
  return best;
}

// ---------------------------------------------------------------------------
// 10. SPOrE Overlap Removal (GTree: Delaunay + MST + growAt)
// ---------------------------------------------------------------------------

function layoutSporeOverlap(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Overlap removal');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 12);
  const sp = getNum(opts, globalOpts, 'spacing.nodeNode', 8);
  const maxIters = getInt(opts, globalOpts, 'overlapRemoval.maxIterations', 64);

  const n = nodes.length;
  if (n <= 1) {
    if (n === 1) {
      nodes[0].x = pad.left;
      nodes[0].y = pad.top;
      container.w = pad.left + nodes[0].w + pad.right;
      container.h = pad.top + nodes[0].h + pad.bottom;
    } else {
      container.w = pad.left + pad.right;
      container.h = pad.top + pad.bottom;
    }
    m.done();
    return;
  }

  const cx = new Float64Array(n);
  const cy = new Float64Array(n);
  const iw = new Float64Array(n);
  const ih = new Float64Array(n);
  for (let i = 0; i < n; i++) {
    cx[i] = nodes[i].x + nodes[i].w * 0.5;
    cy[i] = nodes[i].y + nodes[i].h * 0.5;
    iw[i] = nodes[i].w + sp;
    ih[i] = nodes[i].h + sp;
  }

  // Slight deterministic jitter for exact coincident centers
  for (let i = 0; i < n; i++) {
    for (let j = i + 1; j < n; j++) {
      if (Math.abs(cx[i] - cx[j]) < 1e-9 && Math.abs(cy[i] - cy[j]) < 1e-9) {
        cx[j] += 0.01 * ((j % 5) + 1);
        cy[j] += 0.01 * (((j + 2) % 5) + 1);
      }
    }
  }

  const origX = new Float64Array(n);
  const origY = new Float64Array(n);
  const sweepOrd = new Int32Array(n);
  for (let i = 0; i < n; i++) sweepOrd[i] = i;

  for (let iter = 0; iter < maxIters; iter++) {
    // Fast scanline overlap check
    sweepOrd.sort((a, b) => (cx[a] - iw[a] * 0.5) - (cx[b] - iw[b] * 0.5));
    const ovU = [];
    const ovV = [];
    for (let i = 0; i < n; i++) {
      const a = sweepOrd[i];
      const aRight = cx[a] + iw[a] * 0.5;
      const aTop = cy[a] - ih[a] * 0.5;
      const aBot = cy[a] + ih[a] * 0.5;
      for (let j = i + 1; j < n; j++) {
        const b = sweepOrd[j];
        if (cx[b] - iw[b] * 0.5 >= aRight - 1e-6) break;
        const bTop = cy[b] - ih[b] * 0.5;
        const bBot = cy[b] + ih[b] * 0.5;
        if (aBot > bTop + 1e-6 && bBot > aTop + 1e-6) {
          ovU.push(a); ovV.push(b);
        }
      }
    }
    if (ovU.length === 0) break;

    const del = delaunayTriangulate(cx, cy, n);
    const totalM = del.count + ovU.length;
    const allU = new Int32Array(totalM);
    const allV = new Int32Array(totalM);
    allU.set(del.eu); allV.set(del.ev);
    for (let i = 0; i < ovU.length; i++) {
      allU[del.count + i] = ovU[i];
      allV[del.count + i] = ovV[i];
    }

    const costs = new Float64Array(totalM);
    for (let i = 0; i < totalM; i++) {
      const u = allU[i], v = allV[i];
      const t = rectOverlapFactor(
        cx[u] - iw[u] * 0.5, cy[u] - ih[u] * 0.5, iw[u], ih[u],
        cx[v] - iw[v] * 0.5, cy[v] - ih[v] * 0.5, iw[v], ih[v]
      );
      if (t > 1.0) {
        costs[i] = -(t - 1.0) * 1e6; // prioritize overlapping edges in MST
      } else {
        const dx = cx[u] - cx[v], dy = cy[u] - cy[v];
        costs[i] = Math.hypot(dx, dy);
      }
    }

    const root = findCenterRoot(cx, cy, n);
    const children = buildRootedMst(n, allU, allV, costs, totalM, root);
    origX.set(cx);
    origY.set(cy);

    let grew = false;
    function growAt(r) {
      const shiftX = cx[r] - origX[r];
      const shiftY = cy[r] - origY[r];
      const ch = children[r];
      for (let i = 0; i < ch.length; i++) {
        const c = ch[i];
        cx[c] = origX[c] + shiftX;
        cy[c] = origY[c] + shiftY;
        const t = rectOverlapFactor(
          cx[r] - iw[r] * 0.5, cy[r] - ih[r] * 0.5, iw[r], ih[r],
          cx[c] - iw[c] * 0.5, cy[c] - ih[c] * 0.5, iw[c], ih[c]
        );
        if (t > 1.0 + 1e-6) grew = true;
        if (t > 1.0 && Number.isFinite(t)) {
          cx[c] = cx[r] + (origX[c] - origX[r]) * t;
          cy[c] = cy[r] + (origY[c] - origY[r]) * t;
        }
        growAt(c);
      }
    }
    growAt(root);
    if (!grew) break;
  }

  for (let i = 0; i < n; i++) {
    nodes[i].x = cx[i] - nodes[i].w * 0.5;
    nodes[i].y = cy[i] - nodes[i].h * 0.5;
  }
  routeStraightEdges(edges, container.idStr, 2);
  shiftAndSizeContainer(container, nodes, edges, pad, 12);
  m.done();
}

// ---------------------------------------------------------------------------
// 11. SPOrE Compaction (ShrinkTree: Delaunay + MST + Euler-tour swept AABB)
// ---------------------------------------------------------------------------

function rayRectDistance(rx, ry, rw, rh, cx, cy, cw, ch, vx, vy) {
  // Distance along unit vector (vx, vy) that rect C can travel before touching rect R
  const invX = Math.abs(vx) > 1e-12 ? 1 / vx : Infinity;
  const invY = Math.abs(vy) > 1e-12 ? 1 / vy : Infinity;

  let txMin, txMax;
  if (invX === Infinity) {
    if (cx + cw <= rx + 1e-9 || cx >= rx + rw - 1e-9) return Infinity;
    txMin = -Infinity; txMax = Infinity;
  } else if (vx > 0) {
    txMin = (rx - (cx + cw)) * invX;
    txMax = ((rx + rw) - cx) * invX;
  } else {
    txMin = ((rx + rw) - cx) * invX;
    txMax = (rx - (cx + cw)) * invX;
  }

  let tyMin, tyMax;
  if (invY === Infinity) {
    if (cy + ch <= ry + 1e-9 || cy >= ry + rh - 1e-9) return Infinity;
    tyMin = -Infinity; tyMax = Infinity;
  } else if (vy > 0) {
    tyMin = (ry - (cy + ch)) * invY;
    tyMax = ((ry + rh) - cy) * invY;
  } else {
    tyMin = ((ry + rh) - cy) * invY;
    tyMax = (ry - (cy + ch)) * invY;
  }

  const tEnter = Math.max(txMin, tyMin);
  const tExit = Math.min(txMax, tyMax);
  if (tExit <= tEnter + 1e-9 || tExit <= 0) return Infinity;
  return tEnter >= 0 ? tEnter : 0;
}

function layoutSporeCompaction(container, nodes, edges, globalOpts, monitor) {
  const m = monitor.subTask();
  m.begin('Compaction by shrinking a tree');
  const opts = container.opts;
  const pad = parsePadding(getRaw(opts, globalOpts, 'padding'), 12);
  const sp = getNum(opts, globalOpts, 'spacing.nodeNode', 8);
  const ortho = getBool(opts, globalOpts, 'orthogonalCompaction', false);

  const n = nodes.length;
  if (n <= 1) {
    if (n === 1) {
      nodes[0].x = pad.left;
      nodes[0].y = pad.top;
      container.w = pad.left + nodes[0].w + pad.right;
      container.h = pad.top + nodes[0].h + pad.bottom;
    } else {
      container.w = pad.left + pad.right;
      container.h = pad.top + pad.bottom;
    }
    m.done();
    return;
  }

  const rx = new Float64Array(n);
  const ry = new Float64Array(n);
  const rw = new Float64Array(n);
  const rh = new Float64Array(n);
  const cx = new Float64Array(n);
  const cy = new Float64Array(n);
  for (let i = 0; i < n; i++) {
    rx[i] = nodes[i].x - sp * 0.5;
    ry[i] = nodes[i].y - sp * 0.5;
    rw[i] = nodes[i].w + sp;
    rh[i] = nodes[i].h + sp;
    cx[i] = nodes[i].x + nodes[i].w * 0.5;
    cy[i] = nodes[i].y + nodes[i].h * 0.5;
  }

  const del = delaunayTriangulate(cx, cy, n);
  const costs = new Float64Array(del.count);
  for (let i = 0; i < del.count; i++) {
    const u = del.eu[i], v = del.ev[i];
    costs[i] = Math.hypot(cx[u] - cx[v], cy[u] - cy[v]);
  }
  const root = findCenterRoot(cx, cy, n);
  const children = buildRootedMst(n, del.eu, del.ev, costs, del.count, root);

  // Euler tour flattening
  const order = new Int32Array(n);
  const tin = new Int32Array(n);
  const tout = new Int32Array(n);
  let clock = 0;
  function dfs(u) {
    tin[u] = clock;
    order[clock++] = u;
    const ch = children[u];
    for (let i = 0; i < ch.length; i++) dfs(ch[i]);
    tout[u] = clock;
  }
  dfs(root);

  function compact(u) {
    const ch = children[u];
    for (let i = 0; i < ch.length; i++) compact(ch[i]);
    for (let i = 0; i < ch.length; i++) {
      const c = ch[i];
      let vx = cx[u] - cx[c];
      let vy = cy[u] - cy[c];
      if (ortho) {
        if (Math.abs(vx) >= Math.abs(vy)) vy = 0;
        else vx = 0;
      }
      const vLen = Math.hypot(vx, vy);
      if (vLen < 1e-9) continue;
      const ux = vx / vLen, uy = vy / vLen;

      let minD = rayRectDistance(rx[u], ry[u], rw[u], rh[u], rx[c], ry[c], rw[c], rh[c], ux, uy);
      if (!Number.isFinite(minD)) minD = vLen;
      if (minD <= 1e-6) continue;

      const cStart = tin[c], cEnd = tout[c];
      let subMinX = Infinity, subMinY = Infinity, subMaxX = -Infinity, subMaxY = -Infinity;
      for (let k = cStart; k < cEnd; k++) {
        const id = order[k];
        if (rx[id] < subMinX) subMinX = rx[id];
        if (ry[id] < subMinY) subMinY = ry[id];
        if (rx[id] + rw[id] > subMaxX) subMaxX = rx[id] + rw[id];
        if (ry[id] + rh[id] > subMaxY) subMaxY = ry[id] + rh[id];
      }

      for (let rPos = 0; rPos < n && minD > 1e-6; rPos++) {
        if (rPos >= cStart && rPos < cEnd) { rPos = cEnd - 1; continue; }
        const r = order[rPos];
        const dxS = ux * minD, dyS = uy * minD;
        if (rx[r] + rw[r] < Math.min(subMinX, subMinX + dxS) - 1 ||
            rx[r] > Math.max(subMaxX, subMaxX + dxS) + 1 ||
            ry[r] + rh[r] < Math.min(subMinY, subMinY + dyS) - 1 ||
            ry[r] > Math.max(subMaxY, subMaxY + dyS) + 1) continue;

        for (let k = cStart; k < cEnd; k++) {
          const id = order[k];
          if (r === u && id === c) continue;
          const d = rayRectDistance(rx[r], ry[r], rw[r], rh[r], rx[id], ry[id], rw[id], rh[id], ux, uy);
          if (d < minD) minD = d;
          if (minD <= 1e-6) break;
        }
      }

      if (minD > 1e-6) {
        const sx = ux * minD, sy = uy * minD;
        for (let k = cStart; k < cEnd; k++) {
          const id = order[k];
          rx[id] += sx; ry[id] += sy;
          cx[id] += sx; cy[id] += sy;
        }
      }
    }
  }
  compact(root);

  for (let i = 0; i < n; i++) {
    nodes[i].x = rx[i] + sp * 0.5;
    nodes[i].y = ry[i] + sp * 0.5;
  }
  routeStraightEdges(edges, container.idStr, 2);
  shiftAndSizeContainer(container, nodes, edges, pad, 12);
  m.done();
}

module.exports = {
  layoutFixed,
  layoutBox,
  layoutRandom,
  layoutMrTree,
  layoutRadial,
  layoutForce,
  layoutStress,
  layoutRectPacking,
  layoutDisCo,
  layoutSporeOverlap,
  layoutSporeCompaction,
};
