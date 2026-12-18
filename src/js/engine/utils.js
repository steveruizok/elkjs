/*******************************************************************************
 * Copyright (c) 2025 Kiel University, Steve Ruiz and contributors.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

'use strict';

const {
  getNum,
  getStr,
  parsePadding,
  parseNodeLabelPlacement,
  NLP_INSIDE,
  NLP_OUTSIDE,
  NLP_H_LEFT,
  NLP_H_CENTER,
  NLP_H_RIGHT,
  NLP_V_TOP,
  NLP_V_CENTER,
  NLP_V_BOTTOM,
} = require('./options');

// Port side codes (matching ELK PortSide clockwise order)
const SIDE_UNDEFINED = 0;
const SIDE_NORTH = 1;
const SIDE_EAST = 2;
const SIDE_SOUTH = 3;
const SIDE_WEST = 4;

function parsePortSide(val) {
  if (!val) return SIDE_UNDEFINED;
  switch (String(val).trim()) {
    case 'NORTH': return SIDE_NORTH;
    case 'EAST': return SIDE_EAST;
    case 'SOUTH': return SIDE_SOUTH;
    case 'WEST': return SIDE_WEST;
    default: return SIDE_UNDEFINED;
  }
}

// Compute outer port anchor point relative to the port's owning node top-left (in node local space)
function portAnchorLocal(p, side) {
  if (side === SIDE_EAST) return { x: p.x + p.w, y: p.y + p.h * 0.5 };
  if (side === SIDE_WEST) return { x: p.x, y: p.y + p.h * 0.5 };
  if (side === SIDE_NORTH) return { x: p.x + p.w * 0.5, y: p.y };
  if (side === SIDE_SOUTH) return { x: p.x + p.w * 0.5, y: p.y + p.h };
  return { x: p.x + p.w * 0.5, y: p.y + p.h * 0.5 };
}

// Place node labels and compute node margins (top, right, bottom, left) from labels + ports.
function placeNodeLabels(node, globalOpts, labelNodeSpacing, labelLabelSpacing) {
  const labels = node.labels;
  if (!labels || labels.length === 0) return;

  const nodePad = parsePadding(
    (node.opts && node.opts['nodeLabels.padding']) || (globalOpts && globalOpts['nodeLabels.padding']),
    5
  );
  const nodePlacement = parseNodeLabelPlacement(
    (node.opts && node.opts['nodeLabels.placement']) || (globalOpts && globalOpts['nodeLabels.placement'])
  );

  // Stack labels sharing the same placement bucket vertically
  const buckets = Object.create(null);
  const bucketKeys = [];
  for (let i = 0; i < labels.length; i++) {
    const lbl = labels[i];
    const lblRaw = lbl.opts ? lbl.opts['nodeLabels.placement'] : undefined;
    const mask = lblRaw !== undefined ? parseNodeLabelPlacement(lblRaw) : nodePlacement;
    if (mask === 0) continue; // FIXED / unspecified -> leave coordinates untouched
    let arr = buckets[mask];
    if (!arr) {
      arr = [];
      buckets[mask] = arr;
      bucketKeys.push(mask);
    }
    arr.push(lbl);
  }

  for (let b = 0; b < bucketKeys.length; b++) {
    const mask = bucketKeys[b];
    const arr = buckets[mask];
    let totalH = 0;
    for (let i = 0; i < arr.length; i++) {
      totalH += arr[i].h;
      if (i > 0) totalH += labelLabelSpacing;
    }

    const inside = (mask & NLP_INSIDE) !== 0 || (mask & NLP_OUTSIDE) === 0;
    const hLeft = (mask & NLP_H_LEFT) !== 0;
    const hRight = (mask & NLP_H_RIGHT) !== 0;
    const vTop = (mask & NLP_V_TOP) !== 0;
    const vBottom = (mask & NLP_V_BOTTOM) !== 0;
    const vCenter = (mask & NLP_V_CENTER) !== 0;

    let startY;
    if (inside) {
      if (vTop) startY = nodePad.top;
      else if (vBottom) startY = node.h - nodePad.bottom - totalH;
      else startY = (node.h - totalH) * 0.5;
    } else {
      if (vTop) startY = -labelNodeSpacing - totalH;
      else if (vBottom) startY = node.h + labelNodeSpacing;
      else startY = (node.h - totalH) * 0.5;
    }

    let curY = startY;
    for (let i = 0; i < arr.length; i++) {
      const lbl = arr[i];
      let lx;
      if (inside) {
        if (hLeft) lx = nodePad.left;
        else if (hRight) lx = node.w - nodePad.right - lbl.w;
        else lx = (node.w - lbl.w) * 0.5;
      } else if (vCenter && !vTop && !vBottom) {
        if (hLeft) lx = -labelNodeSpacing - lbl.w;
        else if (hRight) lx = node.w + labelNodeSpacing;
        else lx = (node.w - lbl.w) * 0.5;
      } else {
        if (hLeft) lx = 0;
        else if (hRight) lx = node.w - lbl.w;
        else lx = (node.w - lbl.w) * 0.5;
      }
      lbl.x = lx;
      lbl.y = curY;
      curY += lbl.h + labelLabelSpacing;
    }
  }
}

// Compute node margin extending outside [0, node.w] x [0, node.h] due to ports & labels
function computeNodeMargins(node, extraMargin) {
  let mTop = extraMargin ? extraMargin.top : 0;
  let mRight = extraMargin ? extraMargin.right : 0;
  let mBottom = extraMargin ? extraMargin.bottom : 0;
  let mLeft = extraMargin ? extraMargin.left : 0;

  const ports = node.ports;
  if (ports) {
    for (let i = 0; i < ports.length; i++) {
      const p = ports[i];
      if (p.x < -mLeft) mLeft = -p.x;
      if (p.y < -mTop) mTop = -p.y;
      if (p.x + p.w - node.w > mRight) mRight = p.x + p.w - node.w;
      if (p.y + p.h - node.h > mBottom) mBottom = p.y + p.h - node.h;
    }
  }

  const labels = node.labels;
  if (labels) {
    for (let i = 0; i < labels.length; i++) {
      const l = labels[i];
      if (l.w === 0 && l.h === 0) continue;
      if (l.x < -mLeft) mLeft = -l.x;
      if (l.y < -mTop) mTop = -l.y;
      if (l.x + l.w - node.w > mRight) mRight = l.x + l.w - node.w;
      if (l.y + l.h - node.h > mBottom) mBottom = l.y + l.h - node.h;
    }
  }

  node.mTop = mTop;
  node.mRight = mRight;
  node.mBottom = mBottom;
  node.mLeft = mLeft;
}

// Distribute ports along a single side of a node according to ELK DISTRIBUTED spacing.
// Ports array is ordered top-to-bottom (EAST/WEST) or left-to-right (NORTH/SOUTH).
function distributePortsOnSide(node, sidePorts, side, portPortSpacing, globalOpts) {
  const k = sidePorts.length;
  if (k === 0) return;

  const horiz = (side === SIDE_NORTH || side === SIDE_SOUTH);
  const sideLen = horiz ? node.w : node.h;

  let totalPortSize = 0;
  for (let i = 0; i < k; i++) {
    totalPortSize += horiz ? sidePorts[i].w : sidePorts[i].h;
  }

  // Distributed spacing: equal margins & gaps along the side
  const minGap = portPortSpacing;
  const free = sideLen - totalPortSize;
  const gap = free > 0 ? free / (k + 1) : minGap;
  let pos = free > 0 ? gap : (sideLen - (totalPortSize + minGap * (k - 1))) * 0.5;

  for (let i = 0; i < k; i++) {
    const p = sidePorts[i];
    const bo = getNum(p.opts, node.opts || globalOpts, 'port.borderOffset', 0);
    if (side === SIDE_EAST) {
      p.x = node.w - bo;
      p.y = pos;
      pos += p.h + gap;
    } else if (side === SIDE_WEST) {
      p.x = -p.w + bo;
      p.y = pos;
      pos += p.h + gap;
    } else if (side === SIDE_NORTH) {
      p.x = pos;
      p.y = -p.h + bo;
      pos += p.w + gap;
    } else if (side === SIDE_SOUTH) {
      p.x = pos;
      p.y = node.h - bo;
      pos += p.w + gap;
    }
  }
}

// Simplify a flat [x0, y0, x1, y1, ...] polyline by removing duplicate & collinear intermediate points.
function writeEdgeSectionFromPoints(edge, pts, containerId) {
  const n = pts.length;
  if (n < 2) return;

  const eps = 1e-6;
  const sx = pts[0].x;
  const sy = pts[0].y;
  const ex = pts[n - 1].x;
  const ey = pts[n - 1].y;

  let bendPoints = null;
  if (n > 2) {
    const filtered = [pts[0]];
    for (let i = 1; i < n; i++) {
      const prev = filtered[filtered.length - 1];
      const cur = pts[i];
      if (Math.abs(cur.x - prev.x) < eps && Math.abs(cur.y - prev.y) < eps) continue;
      if (filtered.length >= 2) {
        const pp = filtered[filtered.length - 2];
        const sameX = Math.abs(pp.x - prev.x) < eps && Math.abs(prev.x - cur.x) < eps;
        const sameY = Math.abs(pp.y - prev.y) < eps && Math.abs(prev.y - cur.y) < eps;
        if (sameX || sameY) {
          filtered[filtered.length - 1] = cur;
          continue;
        }
      }
      filtered.push(cur);
    }
    if (filtered.length > 2) {
      bendPoints = filtered.slice(1, filtered.length - 1);
    }
  }

  edge.routedStart = { x: sx, y: sy };
  edge.routedEnd = { x: ex, y: ey };
  edge.routedBends = bendPoints;
  edge.containerId = containerId;
}

// Place edge labels centered along the longest/middle segment of the routed edge.
function placeEdgeLabels(edge, edgeLabelSpacing) {
  const labels = edge.labels;
  if (!labels || labels.length === 0 || !edge.routedStart || !edge.routedEnd) return;

  const pts = edge.routedBends
    ? [edge.routedStart, ...edge.routedBends, edge.routedEnd]
    : [edge.routedStart, edge.routedEnd];

  let totalLen = 0;
  for (let i = 0; i < pts.length - 1; i++) {
    totalLen += Math.hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y);
  }

  for (let li = 0; li < labels.length; li++) {
    const lbl = labels[li];
    const placement = getStr(lbl.opts, null, 'edgeLabels.placement', 'CENTER');
    const frac = placement === 'TAIL' ? 0.15 : (placement === 'HEAD' ? 0.85 : 0.5);
    const target = totalLen * frac;
    let acc = 0;
    let mx = (pts[0].x + pts[pts.length - 1].x) * 0.5;
    let my = (pts[0].y + pts[pts.length - 1].y) * 0.5;
    for (let i = 0; i < pts.length - 1; i++) {
      const segLen = Math.hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y);
      if (acc + segLen >= target && segLen > 1e-6) {
        const t = (target - acc) / segLen;
        mx = pts[i].x + (pts[i + 1].x - pts[i].x) * t;
        my = pts[i].y + (pts[i + 1].y - pts[i].y) * t;
        break;
      }
      acc += segLen;
    }
    lbl.x = mx - lbl.w * 0.5;
    lbl.y = my - lbl.h - edgeLabelSpacing;
  }
}

// Fast 2D shelf packing for rectangular components (or box/rectpacking).
// items: array of { w, h, ... }, returns { width, height } and sets item.px, item.py.
function packRectanglesShelf(items, spacing, aspectRatio, targetWidthOverride) {
  const n = items.length;
  if (n === 0) return { width: 0, height: 0 };
  if (n === 1) {
    items[0].px = 0;
    items[0].py = 0;
    return { width: items[0].w, height: items[0].h };
  }

  let totalArea = 0;
  let maxW = 0;
  for (let i = 0; i < n; i++) {
    const it = items[i];
    totalArea += (it.w + spacing) * (it.h + spacing);
    if (it.w > maxW) maxW = it.w;
  }

  const ar = aspectRatio > 0 ? aspectRatio : 1.6;
  const targetW = targetWidthOverride > 0
    ? Math.max(maxW, targetWidthOverride)
    : Math.max(maxW, Math.sqrt(totalArea * ar) - spacing);

  let curX = 0;
  let curY = 0;
  let rowH = 0;
  let outW = 0;

  for (let i = 0; i < n; i++) {
    const it = items[i];
    if (curX > 0 && curX + it.w > targetW) {
      curX = 0;
      curY += rowH + spacing;
      rowH = 0;
    }
    it.px = curX;
    it.py = curY;
    const right = curX + it.w;
    if (right > outW) outW = right;
    curX = right + spacing;
    if (it.h > rowH) rowH = it.h;
  }

  return { width: outW, height: curY + rowH };
}

// Exact box-edge intersection point for a ray from center of box (cx, cy, w, h) toward (tx, ty)
function clipToRectBorder(cx, cy, w, h, tx, ty) {
  const dx = tx - cx;
  const dy = ty - cy;
  const hw = w * 0.5;
  const hh = h * 0.5;
  if (hw <= 0 && hh <= 0) return { x: cx, y: cy };
  if (Math.abs(dx) < 1e-9 && Math.abs(dy) < 1e-9) return { x: cx, y: cy };
  let t = Infinity;
  if (Math.abs(dx) > 1e-9) t = Math.min(t, hw / Math.abs(dx));
  if (Math.abs(dy) > 1e-9) t = Math.min(t, hh / Math.abs(dy));
  return { x: cx + dx * t, y: cy + dy * t };
}

// Connected components over undirected edges (n nodes, eu/ev typed or plain arrays).
// Returns array of Int32Array node-index lists.
function findConnectedComponents(n, eu, ev, m) {
  if (n === 0) return [];
  const parent = new Int32Array(n);
  const rank = new Int32Array(n);
  for (let i = 0; i < n; i++) parent[i] = i;

  function find(x) {
    let r = x;
    while (parent[r] !== r) r = parent[r];
    while (x !== r) {
      const nxt = parent[x];
      parent[x] = r;
      x = nxt;
    }
    return r;
  }

  for (let i = 0; i < m; i++) {
    const ra = find(eu[i]);
    const rb = find(ev[i]);
    if (ra !== rb) {
      if (rank[ra] < rank[rb]) parent[ra] = rb;
      else if (rank[ra] > rank[rb]) parent[rb] = ra;
      else { parent[rb] = ra; rank[ra]++; }
    }
  }

  const rootToComp = new Int32Array(n);
  rootToComp.fill(-1);
  const sizes = [];
  for (let i = 0; i < n; i++) {
    const r = find(i);
    let cid = rootToComp[r];
    if (cid === -1) {
      cid = sizes.length;
      rootToComp[r] = cid;
      sizes.push(0);
    }
    sizes[cid]++;
  }

  if (sizes.length === 1) {
    const all = new Int32Array(n);
    for (let i = 0; i < n; i++) all[i] = i;
    return [all];
  }

  const comps = new Array(sizes.length);
  const cursors = new Int32Array(sizes.length);
  for (let c = 0; c < sizes.length; c++) comps[c] = new Int32Array(sizes[c]);
  for (let i = 0; i < n; i++) {
    const cid = rootToComp[find(i)];
    comps[cid][cursors[cid]++] = i;
  }
  return comps;
}

// Fast flat-array X-sorted sweep-pruned Bowyer-Watson Delaunay triangulation.
// Returns { eu: Int32Array, ev: Int32Array, count: number } of undirected vertex index pairs.
function delaunayTriangulate(xs, ys, n) {
  if (n < 2) return { eu: new Int32Array(0), ev: new Int32Array(0), count: 0 };
  if (n === 2) {
    return { eu: Int32Array.from([0]), ev: Int32Array.from([1]), count: 1 };
  }

  const order = new Int32Array(n);
  for (let i = 0; i < n; i++) order[i] = i;
  order.sort((a, b) => (xs[a] - xs[b]) || (ys[a] - ys[b]));

  const vx = new Float64Array(n + 3);
  const vy = new Float64Array(n + 3);
  const origIdx = new Int32Array(n);
  const dupU = [];
  const dupV = [];
  let uCount = 0;

  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
  for (let i = 0; i < n; i++) {
    const id = order[i];
    const x = xs[id];
    const y = ys[id];
    if (uCount > 0 && Math.abs(x - vx[uCount - 1]) < 1e-9 && Math.abs(y - vy[uCount - 1]) < 1e-9) {
      dupU.push(origIdx[uCount - 1]);
      dupV.push(id);
      continue;
    }
    origIdx[uCount] = id;
    vx[uCount] = x;
    vy[uCount] = y;
    if (x < minX) minX = x;
    if (y < minY) minY = y;
    if (x > maxX) maxX = x;
    if (y > maxY) maxY = y;
    uCount++;
  }

  const outU = dupU.slice();
  const outV = dupV.slice();

  if (uCount < 2) {
    return { eu: Int32Array.from(outU), ev: Int32Array.from(outV), count: outU.length };
  }
  if (uCount === 2) {
    outU.push(origIdx[0]); outV.push(origIdx[1]);
    return { eu: Int32Array.from(outU), ev: Int32Array.from(outV), count: outU.length };
  }

  const sizeX = maxX - minX;
  const sizeY = maxY - minY;
  const wiggle = Math.max(50, Math.max(sizeX, sizeY) * 2 + 50);
  const s0 = uCount, s1 = uCount + 1, s2 = uCount + 2;
  vx[s0] = minX - wiggle; vy[s0] = minY - sizeX - wiggle;
  vx[s1] = minX - wiggle; vy[s1] = maxY + sizeX + wiggle;
  vx[s2] = maxX + sizeY * 0.5 + wiggle; vy[s2] = minY + sizeY * 0.5;

  let triCap = Math.max(64, uCount * 4);
  let ta = new Int32Array(triCap);
  let tb = new Int32Array(triCap);
  let tc = new Int32Array(triCap);
  let tcx = new Float64Array(triCap);
  let tcy = new Float64Array(triCap);
  let trSq = new Float64Array(triCap);
  let tMaxX = new Float64Array(triCap);
  let active = new Int32Array(triCap);
  let completed = new Int32Array(triCap);
  let activeLen = 0;
  let completedLen = 0;
  let triCount = 0;

  let badTris = new Int32Array(64);
  let polyU = new Int32Array(128);
  let polyV = new Int32Array(128);

  const growI = (arr, cap) => { const b = new Int32Array(cap); b.set(arr); return b; };
  const growF = (arr, cap) => { const b = new Float64Array(cap); b.set(arr); return b; };

  function initCircle(t) {
    const a = ta[t], b = tb[t], c = tc[t];
    const ax = vx[a], ay = vy[a];
    const bx = vx[b], by = vy[b];
    const cx = vx[c], cy = vy[c];
    const abx = bx - ax, aby = by - ay;
    const acx = cx - ax, acy = cy - ay;
    const bcx = cx - bx, bcy = cy - by;
    const g = 2 * (abx * bcy - aby * bcx);
    if (Math.abs(g) < 1e-12) return false;
    const e = abx * (ax + bx) + aby * (ay + by);
    const f = acx * (ax + cx) + acy * (ay + cy);
    const px = (acy * e - aby * f) / g;
    const py = (abx * f - acx * e) / g;
    const dx = ax - px, dy = ay - py;
    const r = Math.sqrt(dx * dx + dy * dy);
    const rf = Math.max(0, r - 1e-6);
    tcx[t] = px; tcy[t] = py;
    trSq[t] = rf * rf;
    tMaxX[t] = px + r;
    return true;
  }

  ta[0] = s0; tb[0] = s1; tc[0] = s2;
  initCircle(0);
  triCount = 1;
  active[activeLen++] = 0;

  for (let p = 0; p < uCount; p++) {
    const px = vx[p], py = vy[p];
    let badCount = 0;
    let ai = 0;
    while (ai < activeLen) {
      const t = active[ai];
      if (tMaxX[t] < px) {
        if (completedLen >= completed.length) completed = growI(completed, completed.length * 2);
        completed[completedLen++] = t;
        active[ai] = active[--activeLen];
        continue;
      }
      const dx = px - tcx[t], dy = py - tcy[t];
      if (dx * dx + dy * dy < trSq[t]) {
        if (badCount >= badTris.length) badTris = growI(badTris, badTris.length * 2);
        badTris[badCount++] = t;
        active[ai] = active[--activeLen];
        continue;
      }
      ai++;
    }

    const maxE = badCount * 3;
    if (maxE > polyU.length) {
      polyU = new Int32Array(maxE * 2);
      polyV = new Int32Array(maxE * 2);
    }
    let ec = 0;
    for (let i = 0; i < badCount; i++) {
      const t = badTris[i];
      const v0 = ta[t], v1 = tb[t], v2 = tc[t];
      polyU[ec] = v0; polyV[ec++] = v1;
      polyU[ec] = v1; polyV[ec++] = v2;
      polyU[ec] = v2; polyV[ec++] = v0;
    }

    for (let i = 0; i < ec; i++) {
      const u1 = polyU[i];
      if (u1 === -1) continue;
      const v1 = polyV[i];
      for (let j = i + 1; j < ec; j++) {
        const u2 = polyU[j];
        if (u2 === -1) continue;
        const v2 = polyV[j];
        if ((u1 === u2 && v1 === v2) || (u1 === v2 && v1 === u2)) {
          polyU[i] = -1;
          polyU[j] = -1;
          break;
        }
      }
    }

    for (let i = 0; i < ec; i++) {
      const u = polyU[i];
      if (u === -1) continue;
      const v = polyV[i];
      if (triCount >= triCap) {
        triCap *= 2;
        ta = growI(ta, triCap); tb = growI(tb, triCap); tc = growI(tc, triCap);
        tcx = growF(tcx, triCap); tcy = growF(tcy, triCap);
        trSq = growF(trSq, triCap); tMaxX = growF(tMaxX, triCap);
      }
      const nt = triCount++;
      ta[nt] = p; tb[nt] = u; tc[nt] = v;
      if (initCircle(nt)) {
        if (activeLen >= active.length) active = growI(active, active.length * 2);
        active[activeLen++] = nt;
      }
    }
  }

  const seen = new Set();
  const stride = uCount + 1;
  function addEdge(a, b) {
    if (a >= uCount || b >= uCount) return;
    const lo = a < b ? a : b;
    const hi = a < b ? b : a;
    const key = lo * stride + hi;
    if (!seen.has(key)) {
      seen.add(key);
      outU.push(origIdx[lo]);
      outV.push(origIdx[hi]);
    }
  }

  for (let i = 0; i < completedLen; i++) {
    const t = completed[i];
    addEdge(ta[t], tb[t]); addEdge(tb[t], tc[t]); addEdge(tc[t], ta[t]);
  }
  for (let i = 0; i < activeLen; i++) {
    const t = active[i];
    addEdge(ta[t], tb[t]); addEdge(tb[t], tc[t]); addEdge(tc[t], ta[t]);
  }

  if (seen.size < uCount - 1) {
    for (let i = 0; i < uCount - 1; i++) addEdge(i, i + 1);
  }

  return { eu: Int32Array.from(outU), ev: Int32Array.from(outV), count: outU.length };
}

module.exports = {
  SIDE_UNDEFINED,
  SIDE_NORTH,
  SIDE_EAST,
  SIDE_SOUTH,
  SIDE_WEST,
  parsePortSide,
  portAnchorLocal,
  placeNodeLabels,
  computeNodeMargins,
  distributePortsOnSide,
  writeEdgeSectionFromPoints,
  placeEdgeLabels,
  packRectanglesShelf,
  clipToRectBorder,
  findConnectedComponents,
  delaunayTriangulate,
};
