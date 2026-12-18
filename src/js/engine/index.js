/*******************************************************************************
 * Copyright (c) 2025 Kiel University, Steve Ruiz and contributors.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

'use strict';

const {
  createRegistry,
  normalizeOptions,
  getElemRawOpts,
  getBool,
  getStr,
  getNum,
  jsonImportError,
  unsupportedGraph,
} = require('./options');

const { createMonitor } = require('./monitor');
const {
  SIDE_NORTH,
  SIDE_EAST,
  SIDE_SOUTH,
  SIDE_WEST,
  parsePortSide,
  writeEdgeSectionFromPoints,
  placeEdgeLabels,
} = require('./utils');

const { layoutLayered } = require('./layered');
const {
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
} = require('./algorithms');

// ---------------------------------------------------------------------------
// ID validation (matches ELK JsonAdapter: string or finite integer only)
// ---------------------------------------------------------------------------

function extractId(obj) {
  if (!obj || typeof obj !== 'object') {
    throw jsonImportError('Every element must have an id.');
  }
  const id = obj.id;
  if (id === undefined) {
    throw jsonImportError('Every element must have an id.');
  }
  if (typeof id === 'string') {
    return { raw: id, str: id, key: 's:' + id };
  }
  if (typeof id === 'number' && Number.isFinite(id) && id % 1 === 0) {
    const str = String(id);
    return { raw: id, str, key: 'n:' + str };
  }
  let dbg;
  try { dbg = JSON.stringify(id); } catch (_) { dbg = String(id); }
  throw jsonImportError(`Id must be a string or an integer: '${dbg}'.`);
}

function refIdKey(val) {
  if (typeof val === 'string') return 's:' + val;
  if (typeof val === 'number' && Number.isFinite(val) && val % 1 === 0) return 'n:' + val;
  let dbg;
  try { dbg = JSON.stringify(val); } catch (_) { dbg = String(val); }
  throw jsonImportError(`Id must be a string or an integer: '${dbg}'.`);
}

function finiteOr(v, fallback) {
  return typeof v === 'number' && Number.isFinite(v) ? v : fallback;
}

// ---------------------------------------------------------------------------
// Import JS ELK JSON -> lightweight internal graph (zero mutation of inputs)
// ---------------------------------------------------------------------------

function importLabels(jsArr) {
  if (!Array.isArray(jsArr) || jsArr.length === 0) return null;
  const out = [];
  for (let i = 0; i < jsArr.length; i++) {
    const jl = jsArr[i];
    if (!jl || typeof jl !== 'object' || Array.isArray(jl)) continue;
    out.push({
      js: jl,
      x: finiteOr(jl.x, 0),
      y: finiteOr(jl.y, 0),
      w: finiteOr(jl.width, 0),
      h: finiteOr(jl.height, 0),
      opts: normalizeOptions(getElemRawOpts(jl)),
    });
  }
  return out.length > 0 ? out : null;
}

function importGraph(jsRoot) {
  if (!jsRoot || typeof jsRoot !== 'object' || Array.isArray(jsRoot)) {
    throw jsonImportError('Top-level graph must be an object.');
  }

  const nodeByKey = Object.create(null);
  const portByKey = Object.create(null);
  const allEdges = [];

  function walkNode(jsNode, parent, depth) {
    const id = extractId(jsNode);
    const node = {
      js: jsNode,
      rawId: id.raw,
      idStr: id.str,
      parent,
      depth,
      x: finiteOr(jsNode.x, 0),
      y: finiteOr(jsNode.y, 0),
      w: finiteOr(jsNode.width, 0),
      h: finiteOr(jsNode.height, 0),
      mTop: 0,
      mRight: 0,
      mBottom: 0,
      mLeft: 0,
      opts: normalizeOptions(getElemRawOpts(jsNode)),
      ports: null,
      labels: importLabels(jsNode.labels),
      children: null,
      containedEdges: null,
      gx: 0,
      gy: 0,
      scm: 'PARENT',
      ecm: 'CONTAINER',
      _idx: -1,
      _sideBuckets: null,
      _extPort: null,
      _extSide: 0,
      _borderX: 0,
      _borderY: 0,
      extraMargin: null,
    };
    nodeByKey[id.key] = node;

    if (Array.isArray(jsNode.ports) && jsNode.ports.length > 0) {
      const ports = [];
      for (let i = 0; i < jsNode.ports.length; i++) {
        const jp = jsNode.ports[i];
        if (!jp || typeof jp !== 'object' || Array.isArray(jp)) continue;
        const pid = extractId(jp);
        const port = {
          js: jp,
          rawId: pid.raw,
          idStr: pid.str,
          owner: node,
          x: finiteOr(jp.x, 0),
          y: finiteOr(jp.y, 0),
          w: finiteOr(jp.width, 0),
          h: finiteOr(jp.height, 0),
          opts: normalizeOptions(getElemRawOpts(jp)),
          labels: importLabels(jp.labels),
          inCount: 0,
          outCount: 0,
          _side: 0,
          _ord: 0,
          _gid: -1,
          _tSide: -1,
        };
        portByKey[pid.key] = port;
        ports.push(port);
      }
      if (ports.length > 0) node.ports = ports;
    }

    if (Array.isArray(jsNode.children) && jsNode.children.length > 0) {
      const children = [];
      for (let i = 0; i < jsNode.children.length; i++) {
        const jc = jsNode.children[i];
        if (jc && typeof jc === 'object' && !Array.isArray(jc)) {
          children.push(walkNode(jc, node, depth + 1));
        }
      }
      if (children.length > 0) node.children = children;
    }

    return node;
  }

  const root = walkNode(jsRoot, null, 0);

  function resolveShape(key) {
    const nd = nodeByKey[key];
    if (nd !== undefined) return { node: nd, port: null, rawId: nd.rawId };
    const pt = portByKey[key];
    if (pt !== undefined) return { node: pt.owner, port: pt, rawId: pt.rawId };
    throw jsonImportError(`Referenced shape does not exist: ${key.slice(2)}`);
  }

  function findLCA(a, b) {
    let u = a, v = b;
    while (u.depth > v.depth) u = u.parent;
    while (v.depth > u.depth) v = v.parent;
    while (u !== v) {
      u = u.parent;
      v = v.parent;
    }
    return u;
  }

  function isDescendant(node, anc) {
    let cur = node.parent;
    while (cur !== null) {
      if (cur === anc) return true;
      cur = cur.parent;
    }
    return false;
  }

  function walkEdges(node) {
    const jsEdges = node.js.edges;
    if (Array.isArray(jsEdges) && jsEdges.length > 0) {
      for (let i = 0; i < jsEdges.length; i++) {
        const je = jsEdges[i];
        if (!je || typeof je !== 'object' || Array.isArray(je)) continue;
        const eid = extractId(je);
        const extended = je.sources !== undefined || je.targets !== undefined;
        let srcRef, tgtRef;
        let extraSources = null, extraTargets = null;

        if (extended) {
          const srcs = Array.isArray(je.sources) ? je.sources : [];
          const tgts = Array.isArray(je.targets) ? je.targets : [];
          if (srcs.length === 0 || tgts.length === 0) {
            throw jsonImportError(`An edge must have at least one source and one target (edge id: '${eid.str}').`);
          }
          srcRef = resolveShape(refIdKey(srcs[0]));
          tgtRef = resolveShape(refIdKey(tgts[0]));
          if (srcs.length > 1) extraSources = srcs.slice(1).map((x) => resolveShape(refIdKey(x)));
          if (tgts.length > 1) extraTargets = tgts.slice(1).map((x) => resolveShape(refIdKey(x)));
        } else {
          if (je.source === undefined || je.source === null) {
            throw jsonImportError(`Id must be a string or an integer: 'undefined'.`);
          }
          if (je.target === undefined || je.target === null) {
            throw jsonImportError(`Id must be a string or an integer: 'undefined'.`);
          }
          const srcNode = nodeByKey[refIdKey(je.source)];
          if (!srcNode) throw jsonImportError(`An edge must have a source node (edge id: '${eid.str}').`);
          let srcPort = null;
          if (je.sourcePort !== undefined && je.sourcePort !== null) {
            srcPort = portByKey[refIdKey(je.sourcePort)] || null;
            if (srcPort && srcPort.owner !== srcNode) {
              throw jsonImportError(`The source port of an edge must be a port of the edge's source node (edge id: '${eid.str}').`);
            }
          }
          const tgtNode = nodeByKey[refIdKey(je.target)];
          if (!tgtNode) throw jsonImportError(`An edge must have a target node (edge id: '${eid.str}').`);
          let tgtPort = null;
          if (je.targetPort !== undefined && je.targetPort !== null) {
            tgtPort = portByKey[refIdKey(je.targetPort)] || null;
            if (tgtPort && tgtPort.owner !== tgtNode) {
              throw jsonImportError(`The target port of an edge must be a port of the edge's target node (edge id: '${eid.str}').`);
            }
          }
          srcRef = { node: srcNode, port: srcPort, rawId: srcPort ? srcPort.rawId : srcNode.rawId };
          tgtRef = { node: tgtNode, port: tgtPort, rawId: tgtPort ? tgtPort.rawId : tgtNode.rawId };
        }

        if (srcRef.port) srcRef.port.outCount++;
        if (tgtRef.port) tgtRef.port.inCount++;

        // Compute ELK containment node (ElkGraphUtil.findBestEdgeContainment)
        let container;
        if (srcRef.node === tgtRef.node) {
          container = srcRef.node.parent || srcRef.node;
        } else if (isDescendant(srcRef.node, tgtRef.node)) {
          container = tgtRef.node;
        } else if (isDescendant(tgtRef.node, srcRef.node)) {
          container = srcRef.node;
        } else {
          container = findLCA(srcRef.node, tgtRef.node);
        }

        const edge = {
          js: je,
          rawId: eid.raw,
          idStr: eid.str,
          origParent: node,
          container,
          srcNode: srcRef.node,
          srcPort: srcRef.port,
          srcRawId: srcRef.rawId,
          tgtNode: tgtRef.node,
          tgtPort: tgtRef.port,
          tgtRawId: tgtRef.rawId,
          extraSources,
          extraTargets,
          opts: normalizeOptions(getElemRawOpts(je)),
          labels: importLabels(je.labels),
          routedStart: null,
          routedEnd: null,
          routedBends: null,
          containerId: container.idStr,
        };
        if (container.containedEdges === null) container.containedEdges = [];
        container.containedEdges.push(edge);
        allEdges.push(edge);
      }
    }

    if (node.children) {
      for (let i = 0; i < node.children.length; i++) walkEdges(node.children[i]);
    }
  }

  walkEdges(root);
  return { root, allEdges };
}

// ---------------------------------------------------------------------------
// Recursive Layout Engine (SEPARATE_CHILDREN + INCLUDE_CHILDREN + external ports)
// ---------------------------------------------------------------------------

function runAlgorithm(alg, container, nodes, edges, globalOpts, monitor) {
  switch (alg) {
    case 'layered': layoutLayered(container, nodes, edges, globalOpts, monitor); break;
    case 'fixed': layoutFixed(container, nodes, edges, globalOpts, monitor); break;
    case 'box': layoutBox(container, nodes, edges, globalOpts, monitor); break;
    case 'random': layoutRandom(container, nodes, edges, globalOpts, monitor); break;
    case 'mrtree': layoutMrTree(container, nodes, edges, globalOpts, monitor); break;
    case 'radial': layoutRadial(container, nodes, edges, globalOpts, monitor); break;
    case 'force': layoutForce(container, nodes, edges, globalOpts, monitor); break;
    case 'stress': layoutStress(container, nodes, edges, globalOpts, monitor); break;
    case 'rectpacking': layoutRectPacking(container, nodes, edges, globalOpts, monitor); break;
    case 'disco': layoutDisCo(container, nodes, edges, globalOpts, monitor); break;
    case 'sporeOverlap': layoutSporeOverlap(container, nodes, edges, globalOpts, monitor); break;
    case 'sporeCompaction': layoutSporeCompaction(container, nodes, edges, globalOpts, monitor); break;
    default: layoutLayered(container, nodes, edges, globalOpts, monitor); break;
  }
}

function layoutRecursively(registry, node, globalOpts, inheritedHH, monitor) {
  if (getBool(node.opts, globalOpts, 'noLayout', false)) return;

  const children = node.children;
  if (!children || children.length === 0) {
    // Leaf node still needs empty container padding if it's the root (e.g. { id: 'x' })
    if (node.parent === null) {
      const alg = registry.resolveAlgorithm(getStr(node.opts, globalOpts, 'algorithm', ''));
      runAlgorithm(alg, node, [], node.containedEdges || [], globalOpts, monitor);
    }
    return;
  }

  let hh = getStr(node.opts, globalOpts, 'hierarchyHandling', 'INHERIT');
  if (!hh || hh === 'INHERIT') hh = inheritedHH;

  const alg = registry.resolveAlgorithm(getStr(node.opts, globalOpts, 'algorithm', ''));

  // Always lay out child subgraphs recursively bottom-up so every compound node gets its size
  for (let i = 0; i < children.length; i++) {
    layoutRecursively(registry, children[i], globalOpts, hh, monitor);
  }

  const allContained = node.containedEdges || [];
  const childSet = new Set(children);
  const directEdges = [];
  const extPortDummies = [];
  const extPortToDummy = new Map();
  const extPortRewrites = []; // { edge, oldSrcNode, oldSrcPort, oldTgtNode, oldTgtPort }
  const crossEdges = [];

  for (let i = 0; i < allContained.length; i++) {
    const e = allContained[i];
    const sIsSelf = e.srcNode === node;
    const tIsSelf = e.tgtNode === node;
    const sIsChild = childSet.has(e.srcNode);
    const tIsChild = childSet.has(e.tgtNode);

    if (sIsChild && tIsChild) {
      directEdges.push(e);
      continue;
    }

    // External port edge: one endpoint is an explicit port on `node`, the other is a direct child
    const sIsExtPort = sIsSelf && e.srcPort !== null;
    const tIsExtPort = tIsSelf && e.tgtPort !== null;

    if ((sIsExtPort && tIsChild) || (tIsExtPort && sIsChild)) {
      const nodePc = getStr(node.opts, globalOpts, 'portConstraints', 'UNDEFINED');
      const nodeFixedSide = nodePc === 'FIXED_SIDE' || nodePc === 'FIXED_ORDER' || nodePc === 'FIXED_POS' || nodePc === 'FIXED_RATIO';
      const getExtDummy = (port, isSource) => {
        let d = extPortToDummy.get(port);
        if (!d) {
          let side = nodeFixedSide ? parsePortSide(getStr(port.opts, null, 'port.side', '')) : 0;
          if (side === 0) side = isSource ? SIDE_WEST : SIDE_EAST;
          // Always route external ports via layer 0 (WEST/NORTH/SOUTH source) or last layer (EAST/target)
          // so the horizontal/orthogonal border stub stays strictly outside sibling nodes!
          const lc = (side === SIDE_WEST || (side !== SIDE_EAST && isSource))
            ? 'FIRST_SEPARATE' : 'LAST_SEPARATE';
          d = {
            js: null,
            rawId: port.rawId,
            idStr: port.idStr,
            parent: node,
            depth: node.depth + 1,
            x: 0, y: 0, w: 0, h: 0,
            mTop: 0, mRight: 0, mBottom: 0, mLeft: 0,
            opts: lc !== 'NONE' ? { layerConstraint: lc } : null,
            ports: null, labels: null, children: null, containedEdges: null,
            gx: 0, gy: 0, scm: 'PARENT', ecm: 'CONTAINER',
            _idx: -1, _sideBuckets: null,
            _extPort: port,
            _extSide: side,
            _borderX: 0, _borderY: 0,
            extraMargin: null,
          };
          extPortToDummy.set(port, d);
          extPortDummies.push(d);
        }
        return d;
      };

      const oldSN = e.srcNode, oldSP = e.srcPort, oldTN = e.tgtNode, oldTP = e.tgtPort;
      if (sIsExtPort) { e.srcNode = getExtDummy(e.srcPort, true); e.srcPort = null; }
      if (tIsExtPort) { e.tgtNode = getExtDummy(e.tgtPort, false); e.tgtPort = null; }
      extPortRewrites.push({ edge: e, oldSN, oldSP, oldTN, oldTP });
      directEdges.push(e);
      continue;
    }

    // Direct port-to-port pass-through on the same container (e.g. WEST ext port -> EAST ext port)
    if (sIsExtPort && tIsExtPort) {
      crossEdges.push(e);
      continue;
    }

    // Cross-hierarchy or portless parent-child edge (e.g. a1 -> A in test-bug-8.js)
    if (hh !== 'INCLUDE_CHILDREN') {
      throw unsupportedGraph(
        `Edge '${e.idStr}' crosses hierarchy boundaries of '${node.idStr}', ` +
        `which requires hierarchyHandling=INCLUDE_CHILDREN.`
      );
    }
    crossEdges.push(e);
  }

  const layoutNodes = extPortDummies.length > 0 ? children.concat(extPortDummies) : children;
  if (extPortDummies.length > 0) {
    // Keep external-port components in a single layered pass so FIRST_SEPARATE sits on the
    // outermost left border and LAST_SEPARATE on the outermost right border (no edge crosses a sibling component).
    const prevOpts = node.opts;
    const merged = prevOpts ? Object.assign(Object.create(null), prevOpts) : Object.create(null);
    merged.separateConnectedComponents = false;
    node.opts = merged;
    runAlgorithm(alg, node, layoutNodes, directEdges, globalOpts, monitor);
    node.opts = prevOpts;
  } else {
    runAlgorithm(alg, node, layoutNodes, directEdges, globalOpts, monitor);
  }

  // Restore external-port edge endpoints and pin external ports to container border
  if (extPortDummies.length > 0) {
    for (let i = 0; i < extPortDummies.length; i++) {
      const d = extPortDummies[i];
      const p = d._extPort;
      const side = d._extSide;
      const bo = getNum(p.opts, node.opts || globalOpts, 'port.borderOffset', 0);
      if (side === SIDE_WEST) {
        p.x = -p.w + bo;
        p.y = Math.max(0, Math.min(node.h - p.h, d.y - p.h * 0.5));
      } else if (side === SIDE_EAST) {
        p.x = node.w - bo;
        p.y = Math.max(0, Math.min(node.h - p.h, d.y - p.h * 0.5));
      } else if (side === SIDE_NORTH) {
        p.x = Math.max(0, Math.min(node.w - p.w, d.x - p.w * 0.5));
        p.y = -p.h + bo;
      } else {
        p.x = Math.max(0, Math.min(node.w - p.w, d.x - p.w * 0.5));
        p.y = node.h - bo;
      }
      // Also record relative-to-container inner border coordinate
      d._borderX = side === SIDE_WEST ? 0 : (side === SIDE_EAST ? node.w : p.x + p.w * 0.5);
      d._borderY = side === SIDE_NORTH ? 0 : (side === SIDE_SOUTH ? node.h : p.y + p.h * 0.5);
    }

    const extendOrthogonalStart = (e, d) => {
      if (!e.routedStart) return;
      const bx = d._borderX, by = d._borderY;
      const ox = e.routedStart.x, oy = e.routedStart.y;
      if (Math.abs(bx - ox) < 1e-5 && Math.abs(by - oy) < 1e-5) return;
      const existing = e.routedBends ? [e.routedStart, ...e.routedBends, e.routedEnd] : [e.routedStart, e.routedEnd];
      const prefix = [{ x: bx, y: by }];
      if (d._extSide === SIDE_WEST || d._extSide === SIDE_EAST) {
        if (Math.abs(by - oy) > 1e-5) {
          prefix.push({ x: ox * 0.5 + bx * 0.5, y: by });
          prefix.push({ x: ox * 0.5 + bx * 0.5, y: oy });
        }
      } else {
        // NORTH/SOUTH: step vertically into border padding corridor, then horizontally to d.x (layer 0/last)
        const corrY = d._extSide === SIDE_NORTH ? Math.min(oy, 6) : Math.max(oy, node.h - 6);
        prefix.push({ x: bx, y: corrY });
        prefix.push({ x: ox, y: corrY });
      }
      writeEdgeSectionFromPoints(e, prefix.concat(existing), e.containerId);
    };

    const extendOrthogonalEnd = (e, d) => {
      if (!e.routedEnd) return;
      const bx = d._borderX, by = d._borderY;
      const ox = e.routedEnd.x, oy = e.routedEnd.y;
      if (Math.abs(bx - ox) < 1e-5 && Math.abs(by - oy) < 1e-5) return;
      const existing = e.routedBends ? [e.routedStart, ...e.routedBends, e.routedEnd] : [e.routedStart, e.routedEnd];
      const suffix = [];
      if (d._extSide === SIDE_WEST || d._extSide === SIDE_EAST) {
        if (Math.abs(by - oy) > 1e-5) {
          suffix.push({ x: ox * 0.5 + bx * 0.5, y: oy });
          suffix.push({ x: ox * 0.5 + bx * 0.5, y: by });
        }
      } else {
        const corrY = d._extSide === SIDE_NORTH ? Math.min(oy, 6) : Math.max(oy, node.h - 6);
        suffix.push({ x: ox, y: corrY });
        suffix.push({ x: bx, y: corrY });
      }
      suffix.push({ x: bx, y: by });
      writeEdgeSectionFromPoints(e, existing.concat(suffix), e.containerId);
    };

    for (let i = 0; i < extPortRewrites.length; i++) {
      const rw = extPortRewrites[i];
      const e = rw.edge;
      if (rw.oldSP && e.srcNode._extPort === rw.oldSP) {
        extendOrthogonalStart(e, e.srcNode);
      }
      if (rw.oldTP && e.tgtNode._extPort === rw.oldTP) {
        extendOrthogonalEnd(e, e.tgtNode);
      }
      e.srcNode = rw.oldSN;
      e.srcPort = rw.oldSP;
      e.tgtNode = rw.oldTN;
      e.tgtPort = rw.oldTP;
    }
  }

  // Route cross-hierarchy edges cleanly in `node`-local coordinates (INCLUDE_CHILDREN)
  if (crossEdges.length > 0) {
    const relToContainer = (nd) => {
      let x = 0, y = 0, cur = nd;
      while (cur && cur !== node) {
        x += cur.x;
        y += cur.y;
        cur = cur.parent;
      }
      return { x, y };
    };
    for (let i = 0; i < crossEdges.length; i++) {
      const e = crossEdges[i];
      const sOff = relToContainer(e.srcNode);
      const tOff = relToContainer(e.tgtNode);
      let sx, sy, tx, ty;
      if (e.srcNode === node) {
        sx = 0;
        sy = Math.max(0, Math.min(node.h, tOff.y + e.tgtNode.h * 0.5));
      } else if (e.srcPort) {
        sx = sOff.x + e.srcPort.x + e.srcPort.w * 0.5;
        sy = sOff.y + e.srcPort.y + e.srcPort.h * 0.5;
      } else {
        sx = sOff.x + e.srcNode.w;
        sy = sOff.y + e.srcNode.h * 0.5;
      }
      if (e.tgtNode === node) {
        tx = node.w;
        ty = Math.max(0, Math.min(node.h, sy));
      } else if (e.tgtPort) {
        tx = tOff.x + e.tgtPort.x + e.tgtPort.w * 0.5;
        ty = tOff.y + e.tgtPort.y + e.tgtPort.h * 0.5;
      } else {
        tx = tOff.x;
        ty = tOff.y + e.tgtNode.h * 0.5;
      }
      if (Math.abs(sy - ty) < 1e-6) {
        writeEdgeSectionFromPoints(e, [{ x: sx, y: sy }, { x: tx, y: ty }], node.idStr);
      } else {
        const midX = (sx + tx) * 0.5;
        writeEdgeSectionFromPoints(e, [
          { x: sx, y: sy },
          { x: midX, y: sy },
          { x: midX, y: ty },
          { x: tx, y: ty },
        ], node.idStr);
      }
      placeEdgeLabels(e, 2);
    }
  }
}

// ---------------------------------------------------------------------------
// Export computed layout back into the user's JS graph object (in-place)
// ---------------------------------------------------------------------------

function exportGraph(root, allEdges, globalOpts) {
  function writeShapes(node, parentGx, parentGy, parentScm, parentEcm) {
    let scm = getStr(node.opts, globalOpts, 'json.shapeCoords', 'INHERIT');
    if (!scm || scm === 'INHERIT') scm = node.parent ? parentScm : 'PARENT';
    let ecm = getStr(node.opts, globalOpts, 'json.edgeCoords', 'INHERIT');
    if (!ecm || ecm === 'INHERIT') ecm = node.parent ? parentEcm : 'CONTAINER';

    const gx = node.x + parentGx;
    const gy = node.y + parentGy;
    node.gx = gx;
    node.gy = gy;
    node.scm = scm;
    node.ecm = ecm;

    const jn = node.js;
    jn.x = (node.parent && parentScm === 'ROOT') ? gx : node.x;
    jn.y = (node.parent && parentScm === 'ROOT') ? gy : node.y;
    jn.width = node.w;
    jn.height = node.h;

    if (node.labels) {
      const dx = scm === 'ROOT' ? gx : 0;
      const dy = scm === 'ROOT' ? gy : 0;
      for (let i = 0; i < node.labels.length; i++) {
        const l = node.labels[i];
        l.js.x = l.x + dx;
        l.js.y = l.y + dy;
        l.js.width = l.w;
        l.js.height = l.h;
      }
    }

    if (node.ports) {
      const pdx = scm === 'ROOT' ? gx : 0;
      const pdy = scm === 'ROOT' ? gy : 0;
      for (let i = 0; i < node.ports.length; i++) {
        const p = node.ports[i];
        p.js.x = p.x + pdx;
        p.js.y = p.y + pdy;
        p.js.width = p.w;
        p.js.height = p.h;
        if (p.labels) {
          const ldx = scm === 'ROOT' ? (gx + p.x) : 0;
          const ldy = scm === 'ROOT' ? (gy + p.y) : 0;
          for (let j = 0; j < p.labels.length; j++) {
            const l = p.labels[j];
            l.js.x = l.x + ldx;
            l.js.y = l.y + ldy;
            l.js.width = l.w;
            l.js.height = l.h;
          }
        }
      }
    }

    if (node.children) {
      for (let i = 0; i < node.children.length; i++) {
        writeShapes(node.children[i], gx, gy, scm, ecm);
      }
    }
  }

  writeShapes(root, 0, 0, 'PARENT', 'CONTAINER');

  for (let i = 0; i < allEdges.length; i++) {
    const e = allEdges[i];
    const je = e.js;
    const ecm = e.origParent ? e.origParent.ecm : 'CONTAINER';
    let offX = 0, offY = 0;
    if (ecm === 'ROOT') {
      offX = e.container.gx;
      offY = e.container.gy;
    } else if (ecm === 'PARENT' && e.origParent) {
      offX = e.container.gx - e.origParent.gx;
      offY = e.container.gy - e.origParent.gy;
    }

    if (e.routedStart && e.routedEnd) {
      const existingSec = Array.isArray(je.sections) && je.sections.length > 0 && je.sections[0] && typeof je.sections[0] === 'object'
        ? je.sections[0] : null;
      const sec = existingSec ? Object.assign({}, existingSec) : { id: e.idStr + '_s0' };
      sec.startPoint = { x: e.routedStart.x + offX, y: e.routedStart.y + offY };
      sec.endPoint = { x: e.routedEnd.x + offX, y: e.routedEnd.y + offY };
      if (e.routedBends && e.routedBends.length > 0) {
        const bps = new Array(e.routedBends.length);
        for (let b = 0; b < e.routedBends.length; b++) {
          bps[b] = { x: e.routedBends[b].x + offX, y: e.routedBends[b].y + offY };
        }
        sec.bendPoints = bps;
      } else if ('bendPoints' in sec) {
        delete sec.bendPoints;
      }
      sec.incomingShape = e.srcRawId;
      sec.outgoingShape = e.tgtRawId;
      je.sections = [sec];
    }

    if (ecm === 'CONTAINER') {
      je.container = e.container.idStr;
    }

    if (e.labels) {
      for (let j = 0; j < e.labels.length; j++) {
        const l = e.labels[j];
        l.js.x = l.x + offX;
        l.js.y = l.y + offY;
        l.js.width = l.w;
        l.js.height = l.h;
      }
    }
  }
}

function layoutGraph(registry, graphObj, layoutOptionsObj, optionsObj) {
  const { root, allEdges } = importGraph(graphObj);
  const globalOpts = normalizeOptions(layoutOptionsObj);

  const recordLogs = Boolean(optionsObj && optionsObj.logging === true);
  const recordTime = Boolean(optionsObj && optionsObj.measureExecutionTime === true);
  const monitor = createMonitor(recordLogs, recordTime);

  monitor.begin('Recursive Graph Layout');
  layoutRecursively(registry, root, globalOpts, 'SEPARATE_CHILDREN', monitor);
  monitor.done();

  exportGraph(root, allEdges, globalOpts);

  if (recordLogs || recordTime) {
    graphObj.logging = monitor.toJson();
  } else if ('logging' in graphObj) {
    delete graphObj.logging;
  }

  return graphObj;
}

module.exports = {
  createRegistry,
  layoutGraph,
};
