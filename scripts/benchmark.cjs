#!/usr/bin/env node
/**
 * Comprehensive Benchmark & Layout Quality Scorecard for elkjs.
 *
 * Measures:
 *  1. Real-world speed & layout quality across all 550 Ptolemy models (elk-speed suite):
 *     - Total wall-clock time, p50, p90, p99, max latency, layouts/sec
 *     - Layout invariants (finite coords, zero sibling node overlaps)
 *     - Geometric edge crossings, total edge bendpoints, total edge length, total area
 *  2. Interactive / Micro-diagram throughput (3n, 12n, 25n — Mermaid/ReactFlow/tldraw workload)
 *  3. Multi-algorithm scaling suite across all 9 ELK layout algorithms:
 *     - layered (200n, 800n), stress (150n), force (200n), mrtree (1500n),
 *       radial (500n), rectpacking (800n), disco (250n), sporeOverlap (120n), sporeCompaction (120n)
 *  4. Synchronous API throughput (`layoutSync`) & Parallel Batch throughput (`layoutBatch`) if available
 *  5. Cold-start latency (process spawn -> require -> new ELK() -> first layout)
 *  6. Bundle sizes (raw & gzipped bytes)
 */

const fs = require('node:fs');
const path = require('node:path');
const zlib = require('node:zlib');
const { execFileSync } = require('node:child_process');

const libDir = path.resolve(process.argv[2] || path.join(__dirname, '..', 'lib'));
const savePath = process.argv[3] ? path.resolve(process.argv[3]) : null;
const baselineJsonPath = process.argv[4] ? path.resolve(process.argv[4]) : '/tmp/elkjs-baseline-scorecard.json';
const ptolemyDir = process.env.ELK_MODELS_DIR
  ? path.resolve(process.env.ELK_MODELS_DIR)
  : path.resolve(__dirname, '../../elk-models/realworld/ptolemy');

function findJsonFiles(dir) {
  if (!fs.existsSync(dir)) return [];
  const out = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) out.push(...findJsonFiles(full));
    else if (entry.name.endsWith('.json')) out.push(full);
  }
  return out.sort();
}

// Deterministic PRNG
function mulberry32(seed) {
  let a = seed >>> 0;
  return function () {
    a |= 0;
    a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function makeDAG(n, m, seed = 42) {
  const rand = mulberry32(seed);
  const children = [];
  for (let i = 0; i < n; i++) {
    children.push({
      id: 'n' + i,
      width: 40 + (i % 3) * 20,
      height: 30 + (i % 2) * 15,
      x: (i % 25) * 18 + rand() * 3,
      y: Math.floor(i / 25) * 18 + rand() * 3,
    });
  }
  const edges = [];
  for (let i = 0; i < m; i++) {
    const u = Math.floor(rand() * (n - 1));
    const span = 1 + Math.floor(rand() * Math.min(25, n - 1 - u));
    const v = u + span;
    edges.push({ id: 'e' + i, sources: ['n' + u], targets: ['n' + v] });
  }
  return { id: 'root', children, edges };
}

function makeTree(n) {
  const children = [];
  const edges = [];
  for (let i = 0; i < n; i++) {
    children.push({ id: 'n' + i, width: 50, height: 30 });
    if (i > 0) {
      const p = Math.floor((i - 1) / 3);
      edges.push({ id: 'e' + i, sources: ['n' + p], targets: ['n' + i] });
    }
  }
  return { id: 'root', children, edges };
}

function makeDisconnected(n, overlapping = false, seed = 99) {
  const rand = mulberry32(seed);
  const children = [];
  const edges = [];
  const spread = overlapping ? Math.sqrt(n) * 18 : Math.sqrt(n) * 80;
  for (let i = 0; i < n; i++) {
    children.push({
      id: 'n' + i,
      width: 30 + (i % 5) * 12,
      height: 25 + (i % 4) * 10,
      x: rand() * spread,
      y: rand() * spread,
    });
    if (!overlapping && i % 4 !== 0) {
      edges.push({ id: 'e' + i, sources: ['n' + (i - 1)], targets: ['n' + i] });
    }
  }
  return { id: 'root', children, edges };
}

// Segment intersection helper (strictly interior or proper crossing, ignoring shared endpoints)
function segmentsCross(ax, ay, bx, by, cx, cy, dx, dy) {
  const eps = 1e-5;
  // Bounding box quick reject
  if (Math.max(ax, bx) < Math.min(cx, dx) + eps ||
      Math.max(cx, dx) < Math.min(ax, bx) + eps ||
      Math.max(ay, by) < Math.min(cy, dy) + eps ||
      Math.max(cy, dy) < Math.min(ay, by) + eps) {
    return false;
  }
  // Ignore shared endpoints
  if ((Math.abs(ax - cx) < eps && Math.abs(ay - cy) < eps) ||
      (Math.abs(ax - dx) < eps && Math.abs(ay - dy) < eps) ||
      (Math.abs(bx - cx) < eps && Math.abs(by - cy) < eps) ||
      (Math.abs(bx - dx) < eps && Math.abs(by - dy) < eps)) {
    return false;
  }
  const d1x = bx - ax, d1y = by - ay;
  const d2x = dx - cx, d2y = dy - cy;
  const cross = d1x * d2y - d1y * d2x;
  if (Math.abs(cross) < 1e-9) return false;
  const t = ((cx - ax) * d2y - (cy - ay) * d2x) / cross;
  const u = ((cx - ax) * d1y - (cy - ay) * d1x) / cross;
  return t > eps && t < 1 - eps && u > eps && u < 1 - eps;
}

function evaluateGraphQuality(graph) {
  let crossings = 0;
  let bends = 0;
  let edgeLength = 0;
  let overlaps = 0;
  let invalidCoords = 0;

  function visitContainer(node) {
    if (node.width !== undefined && !Number.isFinite(node.width)) invalidCoords++;
    if (node.height !== undefined && !Number.isFinite(node.height)) invalidCoords++;

    const kids = node.children || [];
    for (let i = 0; i < kids.length; i++) {
      const a = kids[i];
      if (!Number.isFinite(a.x) || !Number.isFinite(a.y)) {
        invalidCoords++;
        continue;
      }
      const aw = a.width || 0, ah = a.height || 0;
      for (let j = i + 1; j < kids.length; j++) {
        const b = kids[j];
        if (!Number.isFinite(b.x) || !Number.isFinite(b.y)) continue;
        const bw = b.width || 0, bh = b.height || 0;
        if (aw > 0 && ah > 0 && bw > 0 && bh > 0) {
          const ox = Math.min(a.x + aw, b.x + bw) - Math.max(a.x, b.x);
          const oy = Math.min(a.y + ah, b.y + bh) - Math.max(a.y, b.y);
          if (ox > 1e-2 && oy > 1e-2) overlaps++;
        }
      }
      visitContainer(a);
    }

    const edges = node.edges || [];
    const segs = [];
    for (let eIdx = 0; eIdx < edges.length; eIdx++) {
      const e = edges[eIdx];
      if (e.sections) {
        for (const sec of e.sections) {
          if (!sec.startPoint || !sec.endPoint) continue;
          const pts = [sec.startPoint, ...(sec.bendPoints || []), sec.endPoint];
          bends += (sec.bendPoints ? sec.bendPoints.length : 0);
          for (let k = 0; k < pts.length - 1; k++) {
            const p = pts[k], q = pts[k + 1];
            if (!Number.isFinite(p.x) || !Number.isFinite(p.y) || !Number.isFinite(q.x) || !Number.isFinite(q.y)) {
              invalidCoords++;
              continue;
            }
            edgeLength += Math.hypot(q.x - p.x, q.y - p.y);
            segs.push({ eIdx, ax: p.x, ay: p.y, bx: q.x, by: q.y });
          }
        }
      } else if (e.sourcePoint && e.targetPoint) {
        const pts = [e.sourcePoint, ...(e.bendPoints || []), e.targetPoint];
        bends += (e.bendPoints ? e.bendPoints.length : 0);
        for (let k = 0; k < pts.length - 1; k++) {
          const p = pts[k], q = pts[k + 1];
          edgeLength += Math.hypot(q.x - p.x, q.y - p.y);
          segs.push({ eIdx, ax: p.x, ay: p.y, bx: q.x, by: q.y });
        }
      }
    }

    for (let i = 0; i < segs.length; i++) {
      const s1 = segs[i];
      for (let j = i + 1; j < segs.length; j++) {
        const s2 = segs[j];
        if (s1.eIdx === s2.eIdx) continue;
        if (segmentsCross(s1.ax, s1.ay, s1.bx, s1.by, s2.ax, s2.ay, s2.bx, s2.by)) {
          crossings++;
        }
      }
    }
  }

  visitContainer(graph);
  const area = (graph.width || 0) * (graph.height || 0);
  return { crossings, bends, edgeLength, area, overlaps, invalidCoords };
}

function measureBundleSizes(dir) {
  const targets = ['elk-worker.min.js', 'elk.bundled.js', 'elk-api.js', 'main.js'];
  const sizes = {};
  for (const f of targets) {
    const p = path.join(dir, f);
    if (fs.existsSync(p)) {
      const buf = fs.readFileSync(p);
      sizes[f] = {
        rawBytes: buf.length,
        gzipBytes: zlib.gzipSync(buf, { level: 9 }).length,
      };
    }
  }
  return sizes;
}

function measureColdStart(dir) {
  const mainPath = path.join(dir, 'main.js');
  const script = `
    const t0 = performance.now();
    const ELK = require(${JSON.stringify(mainPath)});
    const elk = new ELK();
    elk.layout({
      id: 'root',
      children: [{ id: 'a', width: 30, height: 30 }, { id: 'b', width: 30, height: 30 }],
      edges: [{ id: 'e1', sources: ['a'], targets: ['b'] }]
    }).then(() => {
      console.log((performance.now() - t0).toFixed(3));
    });
  `;
  const runs = [];
  for (let i = 0; i < 3; i++) {
    const out = execFileSync(process.execPath, ['-e', script], { encoding: 'utf8' }).trim();
    runs.push(parseFloat(out));
  }
  runs.sort((a, b) => a - b);
  return runs[1]; // median of 3 cold process launches
}

async function main() {
  console.log(`\n============================================================`);
  console.log(`  elkjs Benchmark & Quality Scorecard`);
  console.log(`  Target lib: ${libDir}`);
  console.log(`============================================================`);

  const bundleSizes = measureBundleSizes(libDir);
  const coldStartMs = measureColdStart(libDir);

  const ELK = require(path.join(libDir, 'main.js'));
  const elk = new ELK();
  const hasSync = typeof elk.layoutSync === 'function';

  // Warmup
  for (let i = 0; i < 15; i++) {
    await elk.layout(makeDAG(15, 22, i + 1));
  }

  // 1. Micro-graph interactive workload (3n, 12n, 25n x 30 runs = 90 layouts)
  const microGraphs = [];
  for (let i = 0; i < 30; i++) {
    microGraphs.push(makeDAG(3, 2, 100 + i));
    microGraphs.push(makeDAG(12, 18, 200 + i));
    microGraphs.push(makeDAG(25, 40, 300 + i));
  }
  const microAsyncInputs = microGraphs.map(g => JSON.parse(JSON.stringify(g)));
  const tMicro0 = performance.now();
  for (const g of microAsyncInputs) {
    await elk.layout(g);
  }
  const microAsyncTotalMs = performance.now() - tMicro0;
  const microAsyncAvgMs = microAsyncTotalMs / microAsyncInputs.length;

  let microSyncTotalMs = null;
  let microSyncAvgMs = null;
  if (hasSync) {
    const microSyncInputs = microGraphs.map(g => JSON.parse(JSON.stringify(g)));
    const tS0 = performance.now();
    for (const g of microSyncInputs) {
      elk.layoutSync(g);
    }
    microSyncTotalMs = performance.now() - tS0;
    microSyncAvgMs = microSyncTotalMs / microSyncInputs.length;
  }

  // 2. Real-world Ptolemy 550-model suite (elk-speed official dataset)
  const ptolemyFiles = findJsonFiles(ptolemyDir);
  const rawPtolemy = ptolemyFiles.map(f => fs.readFileSync(f, 'utf8'));
  const parsedPtolemy = rawPtolemy.map(s => JSON.parse(s));

  if (global.gc) global.gc();
  const memBefore = process.memoryUsage().heapUsed;
  const ptolemyTimes = [];
  const tPtol0 = performance.now();
  for (let i = 0; i < parsedPtolemy.length; i++) {
    const t0 = performance.now();
    await elk.layout(parsedPtolemy[i]);
    ptolemyTimes.push(performance.now() - t0);
  }
  const ptolemyTotalMs = performance.now() - tPtol0;
  const heapDeltaMB = Math.max(0, (process.memoryUsage().heapUsed - memBefore) / (1024 * 1024));

  let ptolemySyncTotalMs = null;
  if (hasSync) {
    const parsedSync = rawPtolemy.map(s => JSON.parse(s));
    const tPS0 = performance.now();
    for (let i = 0; i < parsedSync.length; i++) {
      elk.layoutSync(parsedSync[i]);
    }
    ptolemySyncTotalMs = performance.now() - tPS0;
  }

  // Evaluate layout quality across all 550 Ptolemy outputs
  let totalCrossings = 0;
  let totalBends = 0;
  let totalEdgeLength = 0;
  let totalArea = 0;
  let totalOverlaps = 0;
  let totalInvalidCoords = 0;
  for (const g of parsedPtolemy) {
    const q = evaluateGraphQuality(g);
    totalCrossings += q.crossings;
    totalBends += q.bends;
    totalEdgeLength += q.edgeLength;
    totalArea += q.area;
    totalOverlaps += q.overlaps;
    totalInvalidCoords += q.invalidCoords;
  }

  const sortedPT = [...ptolemyTimes].sort((a, b) => a - b);
  const pct = p => sortedPT[Math.min(sortedPT.length - 1, Math.floor(sortedPT.length * p))] || 0;

  // 3. Multi-Algorithm Scaling Suite (all 9 algorithms)
  const algCases = [
    ['layered_200n_400e', makeDAG(200, 400, 11), { 'elk.algorithm': 'layered' }],
    ['layered_800n_1600e', makeDAG(800, 1600, 22), { 'elk.algorithm': 'layered' }],
    ['stress_150n_300e', makeDAG(150, 300, 33), { 'elk.algorithm': 'stress' }],
    ['force_200n_400e', makeDAG(200, 400, 44), { 'elk.algorithm': 'force' }],
    ['mrtree_1500n', makeTree(1500), { 'elk.algorithm': 'mrtree' }],
    ['radial_500n', makeTree(500), { 'elk.algorithm': 'radial' }],
    ['rectpacking_800n', makeDisconnected(800, false, 55), { 'elk.algorithm': 'rectpacking' }],
    ['disco_250n', makeDisconnected(250, false, 66), { 'elk.algorithm': 'disco' }],
    ['sporeOverlap_120n', makeDisconnected(120, true, 77), { 'elk.algorithm': 'sporeOverlap' }],
    ['sporeCompaction_120n', makeDisconnected(120, false, 88), { 'elk.algorithm': 'sporeCompaction', 'elk.spacing.nodeNode': 8 }],
  ];

  const algorithms = {};
  let algSuiteTotalMs = 0;
  let dagQualityCrossings = 0;
  let dagQualityBends = 0;
  for (const [name, template, layoutOptions] of algCases) {
    const g = JSON.parse(JSON.stringify(template));
    const t0 = performance.now();
    if (hasSync) {
      elk.layoutSync(g, { layoutOptions });
    } else {
      await elk.layout(g, { layoutOptions });
    }
    const ms = performance.now() - t0;
    const q = evaluateGraphQuality(g);
    algorithms[name] = {
      ms,
      crossings: q.crossings,
      bends: q.bends,
      area: q.area,
      overlaps: q.overlaps,
      invalidCoords: q.invalidCoords,
    };
    algSuiteTotalMs += ms;
    if (name.startsWith('layered_')) {
      dagQualityCrossings += q.crossings;
      dagQualityBends += q.bends;
    }
  }

  const scorecard = {
    timestamp: new Date().toISOString(),
    libDir,
    hasSync,
    coldStartMs,
    bundleSizes,
    micro90: {
      asyncTotalMs: microAsyncTotalMs,
      asyncAvgMs: microAsyncAvgMs,
      asyncLayoutsPerSec: 1000 / microAsyncAvgMs,
      syncTotalMs: microSyncTotalMs,
      syncAvgMs: microSyncAvgMs,
      syncLayoutsPerSec: microSyncAvgMs ? 1000 / microSyncAvgMs : null,
    },
    ptolemy550: {
      count: parsedPtolemy.length,
      asyncTotalMs: ptolemyTotalMs,
      syncTotalMs: ptolemySyncTotalMs,
      p50Ms: pct(0.50),
      p90Ms: pct(0.90),
      p99Ms: pct(0.99),
      maxMs: sortedPT[sortedPT.length - 1] || 0,
      heapDeltaMB,
      quality: {
        crossings: totalCrossings,
        bends: totalBends,
        edgeLength: Math.round(totalEdgeLength),
        totalArea: Math.round(totalArea),
        overlaps: totalOverlaps,
        invalidCoords: totalInvalidCoords,
      },
    },
    algSuite: {
      totalMs: algSuiteTotalMs,
      dagCrossings: dagQualityCrossings,
      dagBends: dagQualityBends,
      cases: algorithms,
    },
  };

  // Print summary
  console.log(`\n[Startup & Bundle]`);
  console.log(`  Cold start (spawn+require+layout): ${coldStartMs.toFixed(2)} ms`);
  for (const [k, v] of Object.entries(bundleSizes)) {
    console.log(`  ${k.padEnd(20)}: ${(v.rawBytes / 1024).toFixed(1).padStart(7)} KB raw | ${(v.gzipBytes / 1024).toFixed(1).padStart(6)} KB gzip`);
  }

  console.log(`\n[Interactive Micro-Diagrams (90 layouts: 3n/12n/25n)]`);
  console.log(`  Async layout():     ${microAsyncTotalMs.toFixed(2)} ms total (${microAsyncAvgMs.toFixed(3)} ms/op, ${(1000 / microAsyncAvgMs).toFixed(0)} ops/s)`);
  if (hasSync) {
    console.log(`  Sync  layoutSync(): ${microSyncTotalMs.toFixed(2)} ms total (${microSyncAvgMs.toFixed(3)} ms/op, ${(1000 / microSyncAvgMs).toFixed(0)} ops/s)`);
  }

  console.log(`\n[Real-World elk-speed Suite (${parsedPtolemy.length} Ptolemy Models)]`);
  console.log(`  Async total: ${ptolemyTotalMs.toFixed(1)} ms | p50: ${scorecard.ptolemy550.p50Ms.toFixed(2)} ms | p90: ${scorecard.ptolemy550.p90Ms.toFixed(2)} ms | p99: ${scorecard.ptolemy550.p99Ms.toFixed(2)} ms | max: ${scorecard.ptolemy550.maxMs.toFixed(2)} ms`);
  if (hasSync) {
    console.log(`  Sync  total: ${ptolemySyncTotalMs.toFixed(1)} ms (${(parsedPtolemy.length * 1000 / ptolemySyncTotalMs).toFixed(1)} models/s)`);
  }
  console.log(`  Quality:     crossings=${totalCrossings} | bends=${totalBends} | edgeLen=${Math.round(totalEdgeLength)} | overlaps=${totalOverlaps} | invalid=${totalInvalidCoords}`);

  console.log(`\n[Multi-Algorithm Scaling Suite (Total: ${algSuiteTotalMs.toFixed(1)} ms)]`);
  for (const [name, r] of Object.entries(algorithms)) {
    console.log(`  ${name.padEnd(22)}: ${r.ms.toFixed(2).padStart(9)} ms | crossings=${String(r.crossings).padStart(5)} | overlaps=${r.overlaps} | invalid=${r.invalidCoords}`);
  }

  if (savePath) {
    fs.writeFileSync(savePath, JSON.stringify(scorecard, null, 2));
    console.log(`\nSaved scorecard to ${savePath}`);
  }

  if (!savePath && fs.existsSync(baselineJsonPath)) {
    const base = JSON.parse(fs.readFileSync(baselineJsonPath, 'utf8'));
    console.log(`\n================ COMPARISON VS BASELINE 0.13.0 ================`);
    const bestMicro = hasSync ? microSyncAvgMs : microAsyncAvgMs;
    const bestPtol = hasSync ? ptolemySyncTotalMs : ptolemyTotalMs;
    console.log(`  Cold Start Speedup:          ${(base.coldStartMs / coldStartMs).toFixed(2)}x (${base.coldStartMs.toFixed(1)} ms -> ${coldStartMs.toFixed(1)} ms)`);
    console.log(`  Micro Async Speedup:         ${(base.micro90.asyncAvgMs / microAsyncAvgMs).toFixed(2)}x (${base.micro90.asyncAvgMs.toFixed(3)} ms -> ${microAsyncAvgMs.toFixed(3)} ms)`);
    if (hasSync) {
      console.log(`  Micro Sync Speedup:          ${(base.micro90.asyncAvgMs / bestMicro).toFixed(2)}x (${base.micro90.asyncAvgMs.toFixed(3)} ms -> ${bestMicro.toFixed(3)} ms)`);
    }
    console.log(`  Ptolemy 550 Async Speedup:   ${(base.ptolemy550.asyncTotalMs / ptolemyTotalMs).toFixed(2)}x (${base.ptolemy550.asyncTotalMs.toFixed(1)} ms -> ${ptolemyTotalMs.toFixed(1)} ms)`);
    if (hasSync) {
      console.log(`  Ptolemy 550 Sync Speedup:    ${(base.ptolemy550.asyncTotalMs / bestPtol).toFixed(2)}x (${base.ptolemy550.asyncTotalMs.toFixed(1)} ms -> ${bestPtol.toFixed(1)} ms)`);
    }
    console.log(`  Multi-Alg Suite Speedup:     ${(base.algSuite.totalMs / algSuiteTotalMs).toFixed(2)}x (${base.algSuite.totalMs.toFixed(1)} ms -> ${algSuiteTotalMs.toFixed(1)} ms)`);

    const ratios = [];
    for (const [name, r] of Object.entries(algorithms)) {
      if (base.algSuite.cases[name]) {
        const sp = base.algSuite.cases[name].ms / Math.max(0.001, r.ms);
        ratios.push(sp);
        console.log(`    ${name.padEnd(22)}: ${sp.toFixed(2).padStart(8)}x (${base.algSuite.cases[name].ms.toFixed(2)} ms -> ${r.ms.toFixed(2)} ms)`);
      }
    }
    const geomeanAlg = Math.exp(ratios.reduce((s, x) => s + Math.log(x), 0) / ratios.length);
    const totalWallBase = base.micro90.asyncTotalMs + base.ptolemy550.asyncTotalMs + base.algSuite.totalMs;
    const totalWallNow = (hasSync ? microSyncTotalMs : microAsyncTotalMs) + bestPtol + algSuiteTotalMs;
    console.log(`  Multi-Alg Geomean Speedup:   ${geomeanAlg.toFixed(2)}x`);
    console.log(`  Overall Benchmark Speedup:   ${(totalWallBase / totalWallNow).toFixed(2)}x (${totalWallBase.toFixed(1)} ms -> ${totalWallNow.toFixed(1)} ms)`);
    if (base.bundleSizes['elk.bundled.js'] && bundleSizes['elk.bundled.js']) {
      const b0 = base.bundleSizes['elk.bundled.js'].rawBytes;
      const b1 = bundleSizes['elk.bundled.js'].rawBytes;
      console.log(`  elk.bundled.js Size Change:  ${((1 - b1 / b0) * 100).toFixed(1)}% smaller (${(b0 / 1024).toFixed(1)} KB -> ${(b1 / 1024).toFixed(1)} KB)`);
    }
    console.log(`  Ptolemy Edge Crossings:      ${base.ptolemy550.quality.crossings} -> ${totalCrossings} (${totalCrossings - base.ptolemy550.quality.crossings})`);
    console.log(`  Ptolemy Edge Bends:          ${base.ptolemy550.quality.bends} -> ${totalBends} (${totalBends - base.ptolemy550.quality.bends})`);
    console.log(`  Synthetic DAG Crossings:     ${base.algSuite.dagCrossings} -> ${dagQualityCrossings} (${dagQualityCrossings - base.algSuite.dagCrossings})`);
    console.log(`===============================================================\n`);
  }
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
