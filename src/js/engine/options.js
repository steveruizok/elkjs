/*******************************************************************************
 * Copyright (c) 2025 Kiel University, Steve Ruiz and contributors.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

'use strict';

// Lazy-loaded & expanded ELK 0.13.0 metadata catalog (keeps cold start near zero)
const rawMetaJson = require('./metadata.json');

let _expandedMeta = null;

function getMeta() {
  if (_expandedMeta !== null) return _expandedMeta;
  const parsed = typeof rawMetaJson === 'string'
    ? JSON.parse(rawMetaJson.replace(/\$/g, 'org.eclipse.elk.'))
    : rawMetaJson;
  const a = parsed.a.map((alg) => {
    const out = {
      id: alg.id,
      name: alg.name,
      description: alg.description,
    };
    if (alg.category !== undefined) out.category = alg.category;
    if (alg.knownOptions !== undefined) out.knownOptions = alg.knownOptions.slice();
    if (alg.supportedFeatures !== undefined) out.supportedFeatures = alg.supportedFeatures.slice();
    return out;
  });
  const o = parsed.o.map((opt) => {
    const out = {
      id: opt.id,
      name: opt.name,
      description: opt.description,
    };
    if (opt.group !== undefined) out.group = opt.group;
    if (opt.type !== undefined) out.type = opt.type;
    if (opt.targets !== undefined) out.targets = opt.targets.slice();
    return out;
  });
  const c = parsed.c.map((cat) => {
    const out = {
      id: cat.id,
      name: cat.name,
      description: cat.description,
    };
    if (cat.knownLayouters !== undefined && cat.knownLayouters.length > 0) {
      out.knownLayouters = cat.knownLayouters.slice();
    }
    return out;
  });
  _expandedMeta = { a, o, c, m: parsed.m };
  return _expandedMeta;
}

const KNOWN_ALGORITHM_MAP = {
  'org.eclipse.elk.fixed': 'fixed',
  'elk.fixed': 'fixed',
  'fixed': 'fixed',
  'org.eclipse.elk.box': 'box',
  'elk.box': 'box',
  'box': 'box',
  'org.eclipse.elk.random': 'random',
  'elk.random': 'random',
  'random': 'random',
  'org.eclipse.elk.layered': 'layered',
  'elk.layered': 'layered',
  'layered': 'layered',
  'org.eclipse.elk.stress': 'stress',
  'elk.stress': 'stress',
  'stress': 'stress',
  'org.eclipse.elk.mrtree': 'mrtree',
  'elk.mrtree': 'mrtree',
  'mrtree': 'mrtree',
  'org.eclipse.elk.radial': 'radial',
  'elk.radial': 'radial',
  'radial': 'radial',
  'org.eclipse.elk.force': 'force',
  'elk.force': 'force',
  'force': 'force',
  'org.eclipse.elk.disco': 'disco',
  'elk.disco': 'disco',
  'disco': 'disco',
  'org.eclipse.elk.sporeOverlap': 'sporeOverlap',
  'elk.sporeOverlap': 'sporeOverlap',
  'sporeOverlap': 'sporeOverlap',
  'org.eclipse.elk.sporeCompaction': 'sporeCompaction',
  'elk.sporeCompaction': 'sporeCompaction',
  'sporeCompaction': 'sporeCompaction',
  'org.eclipse.elk.rectpacking': 'rectpacking',
  'elk.rectpacking': 'rectpacking',
  'rectpacking': 'rectpacking',
};

const CORE_ALGORITHMS = ['fixed', 'box', 'random'];

const DEFAULT_ALGORITHMS = [
  'layered',
  'stress',
  'mrtree',
  'radial',
  'force',
  'disco',
  'sporeOverlap',
  'sporeCompaction',
  'rectpacking',
];

function createRegistry() {
  const registered = new Set(CORE_ALGORITHMS);
  return {
    registered,
    register(algs) {
      if (!Array.isArray(algs)) return;
      for (let i = 0; i < algs.length; i++) {
        const a = algs[i];
        if (typeof a === 'string') {
          if (a === 'sporeOverlap' || a === 'sporeCompaction') {
            registered.add('sporeOverlap');
            registered.add('sporeCompaction');
          } else if (DEFAULT_ALGORITHMS.includes(a)) {
            registered.add(a);
          }
        }
      }
    },
    resolveAlgorithm(raw) {
      if (raw == null || raw === '') return 'layered';
      const str = String(raw).trim();
      if (str === '') return 'layered';
      const canonical = KNOWN_ALGORITHM_MAP[str];
      if (!canonical || !registered.has(canonical)) {
        throw unsupportedConfig(`Layout algorithm '${str}' not found for container.`);
      }
      return canonical;
    },
    getAlgorithms() {
      const meta = getMeta();
      const allowed = new Set(meta.m._core.a);
      for (const alg of registered) {
        const entry = meta.m[alg];
        if (entry) {
          for (let i = 0; i < entry.a.length; i++) allowed.add(entry.a[i]);
        }
      }
      return meta.a.filter((x) => allowed.has(x.id));
    },
    getOptions() {
      const meta = getMeta();
      const allowed = new Set(meta.m._core.o);
      for (const alg of registered) {
        const entry = meta.m[alg];
        if (entry) {
          for (let i = 0; i < entry.o.length; i++) allowed.add(entry.o[i]);
        }
      }
      return meta.o.filter((x) => allowed.has(x.id));
    },
    getCategories() {
      const meta = getMeta();
      return meta.c;
    },
  };
}

// ---------------------------------------------------------------------------
// ELK-compatible error constructors
// ---------------------------------------------------------------------------

function unsupportedConfig(msg) {
  return new Error(`org.eclipse.elk.core.UnsupportedConfigurationException: ${msg}`);
}

function unsupportedGraph(msg) {
  return new Error(`org.eclipse.elk.core.UnsupportedGraphException: ${msg}`);
}

function jsonImportError(msg) {
  return new Error(`org.eclipse.elk.graph.json.JsonImportException: ${msg}`);
}

// ---------------------------------------------------------------------------
// Fast option-key normalization & lookup
// Maps any suffix (e.g. 'algorithm', 'elk.direction', 'org.eclipse.elk.layered.spacing.nodeNodeBetweenLayers')
// to a compact canonical key via an Object.create(null) cache.
// ---------------------------------------------------------------------------

const CANONICAL_OPT_CACHE = Object.create(null);

const KNOWN_SHORT_KEYS = {
  'algorithm': 'algorithm',
  'direction': 'direction',
  'padding': 'padding',
  'position': 'position',
  'bendPoints': 'bendPoints',
  'hierarchyHandling': 'hierarchyHandling',
  'edgeRouting': 'edgeRouting',
  'aspectRatio': 'aspectRatio',
  'randomSeed': 'randomSeed',
  'separateConnectedComponents': 'separateConnectedComponents',
  'noLayout': 'noLayout',
  'priority': 'priority',
  'fixedGraphSize': 'nodeSize.fixedGraphSize',
  'interactive': 'interactive',
  'interactiveLayout': 'interactiveLayout',
  'thoroughness': 'thoroughness',
  'portConstraints': 'portConstraints',
  'layerConstraint': 'layerConstraint',
  'iterations': 'iterations',
  'iterationLimit': 'iterationLimit',
  'temperature': 'temperature',
  'repulsion': 'repulsion',
  'repulsivePower': 'repulsivePower',
  'model': 'model',
  'desiredEdgeLength': 'desiredEdgeLength',
  'epsilon': 'epsilon',
  'dimension': 'dimension',
  'fixed': 'fixed',
  'radius': 'radius',
  'rotate': 'rotate',
  'compactor': 'compactor',
  'sorter': 'sorter',
  'wedgeCriteria': 'wedgeCriteria',
  'packingMode': 'packingMode',
  'borderOffset': 'port.borderOffset',
  'side': 'port.side',
  'index': 'port.index',
  'port.side': 'port.side',
  'port.index': 'port.index',
  'port.borderOffset': 'port.borderOffset',
  'port.anchor': 'port.anchor',
  'port.alignment': 'port.alignment',
  'portAlignment.default': 'portAlignment.default',
  'nodeLabels.placement': 'nodeLabels.placement',
  'nodeLabels.padding': 'nodeLabels.padding',
  'portLabels.placement': 'portLabels.placement',
  'edgeLabels.placement': 'edgeLabels.placement',
  'nodeSize.constraints': 'nodeSize.constraints',
  'nodeSize.minimum': 'nodeSize.minimum',
  'nodeSize.options': 'nodeSize.options',
  'nodeSize.fixedGraphSize': 'nodeSize.fixedGraphSize',
  'margins': 'margins',
  'json.shapeCoords': 'json.shapeCoords',
  'json.edgeCoords': 'json.edgeCoords',
  'shapeCoords': 'json.shapeCoords',
  'edgeCoords': 'json.edgeCoords',
  'spacing.nodeNode': 'spacing.nodeNode',
  'spacing.nodeNodeBetweenLayers': 'spacing.nodeNodeBetweenLayers',
  'spacing.edgeNode': 'spacing.edgeNode',
  'spacing.edgeNodeBetweenLayers': 'spacing.edgeNodeBetweenLayers',
  'spacing.edgeEdge': 'spacing.edgeEdge',
  'spacing.edgeEdgeBetweenLayers': 'spacing.edgeEdgeBetweenLayers',
  'spacing.componentComponent': 'spacing.componentComponent',
  'spacing.portPort': 'spacing.portPort',
  'spacing.portsSurrounding': 'spacing.portsSurrounding',
  'spacing.labelNode': 'spacing.labelNode',
  'spacing.labelLabel': 'spacing.labelLabel',
  'spacing.labelPortHorizontal': 'spacing.labelPortHorizontal',
  'spacing.labelPortVertical': 'spacing.labelPortVertical',
  'spacing.edgeLabel': 'spacing.edgeLabel',
  'spacing.nodeSelfLoop': 'spacing.nodeSelfLoop',
  'spacing.baseValue': 'spacing.baseValue',
  'nodeNode': 'spacing.nodeNode',
  'nodeNodeBetweenLayers': 'spacing.nodeNodeBetweenLayers',
  'edgeNode': 'spacing.edgeNode',
  'edgeNodeBetweenLayers': 'spacing.edgeNodeBetweenLayers',
  'edgeEdge': 'spacing.edgeEdge',
  'edgeEdgeBetweenLayers': 'spacing.edgeEdgeBetweenLayers',
  'componentComponent': 'spacing.componentComponent',
  'portPort': 'spacing.portPort',
  'labelNode': 'spacing.labelNode',
  'labelLabel': 'spacing.labelLabel',
  'edgeLabel': 'spacing.edgeLabel',
  'cycleBreaking.strategy': 'cycleBreaking.strategy',
  'layering.strategy': 'layering.strategy',
  'layering.layerConstraint': 'layerConstraint',
  'layering.coffmanGraham.layerBound': 'layering.coffmanGraham.layerBound',
  'layering.networkSimplex.nodeFlexibility': 'layering.networkSimplex.nodeFlexibility',
  'layering.networkSimplex.thoroughness': 'layering.networkSimplex.thoroughness',
  'crossingMinimization.strategy': 'crossingMinimization.strategy',
  'crossingMinimization.greedySwitch.type': 'crossingMinimization.greedySwitch.type',
  'crossingMinimization.forceNodeModelOrder': 'crossingMinimization.forceNodeModelOrder',
  'nodePlacement.strategy': 'nodePlacement.strategy',
  'nodePlacement.bk.fixedAlignment': 'nodePlacement.bk.fixedAlignment',
  'nodePlacement.favorStraightEdges': 'nodePlacement.favorStraightEdges',
  'considerModelOrder.strategy': 'considerModelOrder.strategy',
  'edgeRoutingMode': 'edgeRoutingMode',
  'searchOrder': 'searchOrder',
  'weighting': 'weighting',
  'compaction': 'compaction',
  'edgeEndTextureLength': 'edgeEndTextureLength',
  'omitNodeMicroLayout': 'omitNodeMicroLayout',
  'orthogonalCompaction': 'orthogonalCompaction',
  'overlapRemoval.maxIterations': 'overlapRemoval.maxIterations',
  'overlapRemoval.runScanline': 'overlapRemoval.runScanline',
  'processingOrder.rootSelection': 'processingOrder.rootSelection',
  'processingOrder.spanningTreeCostFunction': 'processingOrder.spanningTreeCostFunction',
  'processingOrder.treeConstruction': 'processingOrder.treeConstruction',
  'underlyingLayoutAlgorithm': 'underlyingLayoutAlgorithm',
  'compactionStrategy': 'compactionStrategy',
  'packing.strategy': 'packing.strategy',
  'widthApproximation.strategy': 'widthApproximation.strategy',
  'widthApproximation.targetWidth': 'widthApproximation.targetWidth',
  'whiteSpaceElimination.strategy': 'whiteSpaceElimination.strategy',
  'partitioning.activate': 'partitioning.activate',
  'partitioning.partition': 'partitioning.partition',
  'mergeEdges': 'mergeEdges',
  'scaleFactor': 'scaleFactor',
  'contentAlignment': 'contentAlignment',
  'alignment': 'alignment',
  'nodeLayering.networkSimplex.thoroughness': 'layering.networkSimplex.thoroughness',
};

const ALG_PREFIXES = [
  'layered.',
  'force.',
  'stress.',
  'mrtree.',
  'radial.',
  'rectpacking.',
  'disco.',
  'spore.',
  'box.',
  'fixed.',
  'random.',
  'polyomino.',
  'topdown.',
];

// Normalize an ELK layout option key to its canonical short name (cached).
function canonicalKey(key) {
  const cached = CANONICAL_OPT_CACHE[key];
  if (cached !== undefined) return cached;

  let k = key;
  if (k.startsWith('org.eclipse.elk.')) {
    k = k.slice(16);
  } else if (k.startsWith('eclipse.elk.')) {
    k = k.slice(12);
  } else if (k.startsWith('elk.')) {
    k = k.slice(4);
  }

  let mapped = KNOWN_SHORT_KEYS[k];
  if (!mapped) {
    for (let i = 0; i < ALG_PREFIXES.length; i++) {
      const p = ALG_PREFIXES[i];
      if (k.startsWith(p)) {
        const sub = k.slice(p.length);
        if (KNOWN_SHORT_KEYS[sub]) {
          mapped = KNOWN_SHORT_KEYS[sub];
          break;
        }
        k = sub;
        break;
      }
    }
  }
  const result = mapped || k;
  CANONICAL_OPT_CACHE[key] = result;
  return result;
}

// Fast option reader: returns element's own option if present, else global fallback, else undefined.
function readRawOption(elemOpts, globalOpts, canon) {
  if (elemOpts !== null) {
    for (const k in elemOpts) {
      if (canonicalKey(k) === canon) {
        const v = elemOpts[k];
        if (v !== null && v !== undefined) return v;
      }
    }
  }
  if (globalOpts !== null) {
    const gv = globalOpts[canon];
    if (gv !== null && gv !== undefined) return gv;
  }
  return undefined;
}

// Normalize a raw options object once into a flat null-prototype map keyed by canonicalKey.
// Returns null if empty/absent.
function normalizeOptions(raw) {
  if (!raw || typeof raw !== 'object') return null;
  let out = null;
  for (const k in raw) {
    if (!Object.prototype.hasOwnProperty.call(raw, k)) continue;
    const v = raw[k];
    if (v === null || v === undefined) continue;
    if (out === null) out = Object.create(null);
    out[canonicalKey(k)] = v;
  }
  return out;
}

function getElemRawOpts(el) {
  if (!el) return null;
  const o = el.layoutOptions || el.properties;
  return o && typeof o === 'object' ? o : null;
}

function getOpt(normElem, normGlobal, canon, fallback) {
  if (normElem !== null) {
    const v = normElem[canon];
    if (v !== undefined) return v;
  }
  if (normGlobal !== null) {
    const v = normGlobal[canon];
    if (v !== undefined) return v;
  }
  return fallback;
}

function getNum(normElem, normGlobal, canon, fallback) {
  const v = getOpt(normElem, normGlobal, canon, undefined);
  if (v === undefined) return fallback;
  if (typeof v === 'number') return Number.isFinite(v) ? v : fallback;
  const n = parseFloat(v);
  return Number.isFinite(n) ? n : fallback;
}

function getInt(normElem, normGlobal, canon, fallback) {
  const v = getOpt(normElem, normGlobal, canon, undefined);
  if (v === undefined) return fallback;
  if (typeof v === 'number') return Number.isFinite(v) ? (v | 0) : fallback;
  const n = parseInt(v, 10);
  return Number.isFinite(n) ? n : fallback;
}

function getBool(normElem, normGlobal, canon, fallback) {
  const v = getOpt(normElem, normGlobal, canon, undefined);
  if (v === undefined) return fallback;
  if (typeof v === 'boolean') return v;
  const s = String(v).trim().toLowerCase();
  if (s === 'true') return true;
  if (s === 'false') return false;
  return fallback;
}

function getStr(normElem, normGlobal, canon, fallback) {
  const v = getOpt(normElem, normGlobal, canon, undefined);
  if (v === undefined) return fallback;
  return String(v).trim();
}

// ---------------------------------------------------------------------------
// ELK data object parsers (ElkPadding, KVector, KVectorChain, NodeLabelPlacement)
// ---------------------------------------------------------------------------

const PADDING_CACHE = Object.create(null);

function parsePadding(val, defaultVal) {
  if (val === undefined || val === null) {
    return { top: defaultVal, right: defaultVal, bottom: defaultVal, left: defaultVal };
  }
  if (typeof val === 'number') {
    const v = Number.isFinite(val) ? val : defaultVal;
    return { top: v, right: v, bottom: v, left: v };
  }
  const str = String(val).trim();
  const cached = PADDING_CACHE[str];
  if (cached !== undefined) {
    return { top: cached.top, right: cached.right, bottom: cached.bottom, left: cached.left };
  }
  const pad = { top: 0, right: 0, bottom: 0, left: 0 };
  const cleaned = str.replace(/^[\[\(\{\s]+|[\]\)\}\s]+$/g, '');
  if (cleaned === '') {
    return { top: defaultVal, right: defaultVal, bottom: defaultVal, left: defaultVal };
  }
  if (cleaned.indexOf('=') !== -1) {
    const parts = cleaned.split(/[,;]+/);
    for (let i = 0; i < parts.length; i++) {
      const part = parts[i].trim();
      if (!part) continue;
      const eq = part.indexOf('=');
      if (eq === -1) continue;
      const side = part.slice(0, eq).trim().toLowerCase();
      const num = parseFloat(part.slice(eq + 1).trim());
      if (!Number.isFinite(num)) continue;
      if (side === 'top' || side === 't') pad.top = num;
      else if (side === 'right' || side === 'r') pad.right = num;
      else if (side === 'bottom' || side === 'b') pad.bottom = num;
      else if (side === 'left' || side === 'l') pad.left = num;
    }
  } else {
    const nums = cleaned.split(/[\s,;]+/).map(Number).filter(Number.isFinite);
    if (nums.length === 1) {
      pad.top = pad.right = pad.bottom = pad.left = nums[0];
    } else if (nums.length === 2) {
      pad.top = pad.bottom = nums[0];
      pad.left = pad.right = nums[1];
    } else if (nums.length >= 4) {
      pad.top = nums[0];
      pad.right = nums[1];
      pad.bottom = nums[2];
      pad.left = nums[3];
    }
  }
  PADDING_CACHE[str] = pad;
  return { top: pad.top, right: pad.right, bottom: pad.bottom, left: pad.left };
}

function parseKVector(val) {
  if (val === undefined || val === null) return null;
  if (typeof val === 'object' && typeof val.x === 'number' && typeof val.y === 'number') {
    return { x: val.x, y: val.y };
  }
  const str = String(val).trim();
  const m = str.match(/([-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?)\s*[,;\s]\s*([-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?)/);
  if (!m) return null;
  const x = parseFloat(m[1]);
  const y = parseFloat(m[2]);
  return Number.isFinite(x) && Number.isFinite(y) ? { x, y } : null;
}

function parseKVectorChain(val) {
  if (val === undefined || val === null) return null;
  if (Array.isArray(val)) return val;
  const str = String(val).trim();
  if (!str) return null;
  const nums = str.match(/[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?/g);
  if (!nums || nums.length < 2) return null;
  const pts = [];
  for (let i = 0; i + 1 < nums.length; i += 2) {
    pts.push({ x: parseFloat(nums[i]), y: parseFloat(nums[i + 1]) });
  }
  return pts;
}

// Parse NodeLabelPlacement bitmask:
// bit 0: INSIDE, bit 1: OUTSIDE
// bit 2: H_LEFT, bit 3: H_CENTER, bit 4: H_RIGHT
// bit 5: V_TOP, bit 6: V_CENTER, bit 7: V_BOTTOM
const NLP_INSIDE = 1;
const NLP_OUTSIDE = 2;
const NLP_H_LEFT = 4;
const NLP_H_CENTER = 8;
const NLP_H_RIGHT = 16;
const NLP_V_TOP = 32;
const NLP_V_CENTER = 64;
const NLP_V_BOTTOM = 128;

const NLP_CACHE = Object.create(null);

function parseNodeLabelPlacement(val) {
  if (val === undefined || val === null) return 0;
  const str = String(val);
  const cached = NLP_CACHE[str];
  if (cached !== undefined) return cached;
  let mask = 0;
  if (str.indexOf('INSIDE') !== -1) mask |= NLP_INSIDE;
  if (str.indexOf('OUTSIDE') !== -1) mask |= NLP_OUTSIDE;
  if (str.indexOf('H_LEFT') !== -1) mask |= NLP_H_LEFT;
  if (str.indexOf('H_CENTER') !== -1) mask |= NLP_H_CENTER;
  if (str.indexOf('H_RIGHT') !== -1) mask |= NLP_H_RIGHT;
  if (str.indexOf('V_TOP') !== -1) mask |= NLP_V_TOP;
  if (str.indexOf('V_CENTER') !== -1) mask |= NLP_V_CENTER;
  if (str.indexOf('V_BOTTOM') !== -1) mask |= NLP_V_BOTTOM;
  NLP_CACHE[str] = mask;
  return mask;
}

// Fast deterministic PRNG (Mulberry32)
function createRng(seed) {
  let a = (seed | 0) || 1;
  return function next() {
    a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

module.exports = {
  CORE_ALGORITHMS,
  DEFAULT_ALGORITHMS,
  createRegistry,
  unsupportedConfig,
  unsupportedGraph,
  jsonImportError,
  canonicalKey,
  normalizeOptions,
  getElemRawOpts,
  readRawOption,
  getOpt,
  getNum,
  getInt,
  getBool,
  getStr,
  parsePadding,
  parseKVector,
  parseKVectorChain,
  parseNodeLabelPlacement,
  NLP_INSIDE,
  NLP_OUTSIDE,
  NLP_H_LEFT,
  NLP_H_CENTER,
  NLP_H_RIGHT,
  NLP_V_TOP,
  NLP_V_CENTER,
  NLP_V_BOTTOM,
  createRng,
};
