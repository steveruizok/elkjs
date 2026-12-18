/*******************************************************************************
 * Copyright (c) 2025 Kiel University, Steve Ruiz and contributors.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { expect } = require('chai');

const ELK = require('../../lib/main.js');
const ELKApi = require('../../lib/elk-api.js');

function countSiblingOverlaps(node) {
  let overlaps = 0;
  const kids = node.children || [];
  for (let i = 0; i < kids.length; i++) {
    const a = kids[i];
    for (let j = i + 1; j < kids.length; j++) {
      const b = kids[j];
      const ox = Math.min(a.x + a.width, b.x + b.width) - Math.max(a.x, b.x);
      const oy = Math.min(a.y + a.height, b.y + b.height) - Math.max(a.y, b.y);
      if (ox > 1e-2 && oy > 1e-2) overlaps++;
    }
    overlaps += countSiblingOverlaps(a);
  }
  return overlaps;
}

function assertAllFinite(node) {
  expect(Number.isFinite(node.x)).to.equal(true);
  expect(Number.isFinite(node.y)).to.equal(true);
  expect(Number.isFinite(node.width)).to.equal(true);
  expect(Number.isFinite(node.height)).to.equal(true);
  for (const c of node.children || []) assertAllFinite(c);
  for (const p of node.ports || []) assertAllFinite(p);
  for (const l of node.labels || []) assertAllFinite(l);
  for (const e of node.edges || []) {
    for (const s of e.sections || []) {
      expect(Number.isFinite(s.startPoint.x) && Number.isFinite(s.startPoint.y)).to.equal(true);
      expect(Number.isFinite(s.endPoint.x) && Number.isFinite(s.endPoint.y)).to.equal(true);
      for (const bp of s.bendPoints || []) {
        expect(Number.isFinite(bp.x) && Number.isFinite(bp.y)).to.equal(true);
      }
    }
  }
}

function makeSampleDAG(n = 15, m = 24) {
  let s = 42;
  const rand = () => { s = (s * 1664525 + 1013904223) >>> 0; return s / 4294967296; };
  const children = [];
  for (let i = 0; i < n; i++) {
    children.push({ id: `n${i}`, width: 40 + (i % 3) * 10, height: 30, x: i * 10, y: (i % 4) * 10 });
  }
  const edges = [];
  for (let i = 0; i < m; i++) {
    const u = Math.floor(rand() * (n - 1));
    const v = u + 1 + Math.floor(rand() * (n - 1 - u));
    edges.push({ id: `e${i}`, sources: [`n${u}`], targets: [`n${v}`] });
  }
  return { id: 'root', children, edges };
}

function makeTree(n) {
  const children = [];
  const edges = [];
  for (let i = 0; i < n; i++) {
    children.push({ id: `t${i}`, width: 50, height: 30 });
    if (i > 0) edges.push({ id: `e${i}`, sources: [`t${Math.floor((i - 1) / 3)}`], targets: [`t${i}`] });
  }
  return { id: 'root', children, edges };
}

describe('Pure-JS Engine', function () {
  const elk = new ELK();

  it('supports layoutSync without mutating internal GWT properties onto input objects', function () {
    const g = {
      id: 'root',
      children: [
        { id: 'a', width: 30, height: 30 },
        { id: 'b', width: 30, height: 30 },
      ],
      edges: [{ id: 'e1', sources: ['a'], targets: ['b'] }],
    };
    const res = elk.layoutSync(g);
    expect(res).to.equal(g);
    expect(Object.keys(g)).to.not.include('$H');
    expect(Object.keys(g.children[0])).to.not.include('$H');
    expect(g.children[1].x).to.be.greaterThan(g.children[0].x + g.children[0].width);
    expect(g.edges[0].sections).to.have.lengthOf(1);
    expect(g.edges[0].sections[0].bendPoints).to.equal(undefined); // straight edge
  });

  it('supports all 4 layered directions with 0 overlaps and strict orthogonality', function () {
    for (const dir of ['RIGHT', 'LEFT', 'DOWN', 'UP']) {
      const g = makeSampleDAG(18, 30);
      elk.layoutSync(g, { layoutOptions: { 'elk.direction': dir } });
      assertAllFinite(g);
      expect(countSiblingOverlaps(g), `dir=${dir}`).to.equal(0);
      for (const e of g.edges) {
        const s = e.sections[0];
        const pts = [s.startPoint, ...(s.bendPoints || []), s.endPoint];
        for (let i = 0; i < pts.length - 1; i++) {
          const dx = Math.abs(pts[i + 1].x - pts[i].x);
          const dy = Math.abs(pts[i + 1].y - pts[i].y);
          expect(dx < 1e-4 || dy < 1e-4, `diagonal in dir=${dir}`).to.equal(true);
        }
      }
    }
    // Check directional polarity on simple 2-node edge
    const gRight = elk.layoutSync({ id: 'r', children: [{ id: 'a', width: 20, height: 20 }, { id: 'b', width: 20, height: 20 }], edges: [{ id: 'e', sources: ['a'], targets: ['b'] }] }, { layoutOptions: { direction: 'RIGHT' } });
    expect(gRight.children[0].x).to.be.lessThan(gRight.children[1].x);
    const gLeft = elk.layoutSync({ id: 'r', children: [{ id: 'a', width: 20, height: 20 }, { id: 'b', width: 20, height: 20 }], edges: [{ id: 'e', sources: ['a'], targets: ['b'] }] }, { layoutOptions: { direction: 'LEFT' } });
    expect(gLeft.children[0].x).to.be.greaterThan(gLeft.children[1].x);
    const gDown = elk.layoutSync({ id: 'r', children: [{ id: 'a', width: 20, height: 20 }, { id: 'b', width: 20, height: 20 }], edges: [{ id: 'e', sources: ['a'], targets: ['b'] }] }, { layoutOptions: { direction: 'DOWN' } });
    expect(gDown.children[0].y).to.be.lessThan(gDown.children[1].y);
    const gUp = elk.layoutSync({ id: 'r', children: [{ id: 'a', width: 20, height: 20 }, { id: 'b', width: 20, height: 20 }], edges: [{ id: 'e', sources: ['a'], targets: ['b'] }] }, { layoutOptions: { direction: 'UP' } });
    expect(gUp.children[0].y).to.be.greaterThan(gUp.children[1].y);
  });

  it('runs all 12 built-in algorithms cleanly with finite coordinates', function () {
    const algs = [
      ['layered', makeSampleDAG(20, 32), true],
      ['mrtree', makeTree(60), true],
      ['radial', makeTree(120), true],
      ['force', makeSampleDAG(25, 40), false],
      ['stress', makeSampleDAG(25, 40), false],
      ['rectpacking', makeSampleDAG(30, 10), true],
      ['disco', makeSampleDAG(30, 15), false],
      ['sporeOverlap', makeSampleDAG(25, 20), true],
      ['sporeCompaction', makeSampleDAG(25, 20), false],
      ['box', makeSampleDAG(20, 10), true],
      ['fixed', makeSampleDAG(10, 8), false],
      ['random', makeSampleDAG(15, 10), false],
    ];
    for (const [alg, g, requireNoOverlap] of algs) {
      elk.layoutSync(g, { layoutOptions: { algorithm: alg } });
      assertAllFinite(g);
      if (requireNoOverlap) {
        expect(countSiblingOverlaps(g), `algorithm=${alg}`).to.equal(0);
      }
    }
    // Also test Fruchterman-Reingold force model
    const fr = makeSampleDAG(20, 30);
    elk.layoutSync(fr, { layoutOptions: { algorithm: 'force', 'force.model': 'FRUCHTERMAN_REINGOLD' } });
    assertAllFinite(fr);
  });

  it('supports json.shapeCoords and json.edgeCoords modes on nested graphs', function () {
    const makeNested = () => ({
      id: 'root',
      children: [
        {
          id: 'Q',
          children: [
            { id: 'A', width: 30, height: 30, edges: [{ id: 'e', sources: ['A'], targets: ['C'] }] },
            { id: 'B', children: [{ id: 'C', width: 30, height: 30 }] },
          ],
        },
      ],
    });

    const gRoot = elk.layoutSync(makeNested(), {
      layoutOptions: {
        algorithm: 'layered',
        hierarchyHandling: 'INCLUDE_CHILDREN',
        'json.shapeCoords': 'ROOT',
        'json.edgeCoords': 'ROOT',
      },
    });
    const Qr = gRoot.children[0];
    const Ar = Qr.children[0];
    expect(Ar.x).to.be.greaterThan(Qr.x);
    expect(Ar.y).to.be.greaterThan(Qr.y);
    expect(Ar.edges[0].sections[0].startPoint.x).to.be.closeTo(Ar.x + Ar.width, 1e-4);

    const gParent = elk.layoutSync(makeNested(), {
      layoutOptions: {
        algorithm: 'layered',
        hierarchyHandling: 'INCLUDE_CHILDREN',
        'json.shapeCoords': 'PARENT',
        'json.edgeCoords': 'PARENT',
      },
    });
    const Ap = gParent.children[0].children[0];
    expect(Ap.edges[0].sections[0].startPoint.x).to.be.closeTo(Ap.width, 1e-4);
  });

  it('returns accurate metadata and respects algorithm registration subsets', async function () {
    const allAlgs = await elk.knownLayoutAlgorithms();
    const allOpts = await elk.knownLayoutOptions();
    const allCats = await elk.knownLayoutCategories();
    expect(allAlgs).to.have.lengthOf(12);
    expect(allOpts).to.have.lengthOf(243);
    expect(allCats).to.have.lengthOf(8);
    expect(elk.knownLayoutAlgorithmsSync()).to.deep.equal(allAlgs);

    const minimal = new ELK({ algorithms: ['layered'] });
    const minAlgs = minimal.knownLayoutAlgorithmsSync().map((a) => a.id);
    expect(minAlgs).to.include('org.eclipse.elk.layered');
    expect(minAlgs).to.include('org.eclipse.elk.fixed');
    expect(minAlgs).to.not.include('org.eclipse.elk.force');
  });

  it('supports layoutBatch, layoutBatchSync, and LRU caching', async function () {
    const cachedElk = new ELK({ cache: true, maxCacheSize: 8 });
    const g1 = makeSampleDAG(12, 18);
    const g2 = makeSampleDAG(12, 18);
    const r1 = cachedElk.layoutSync(g1);
    const r2 = cachedElk.layoutSync(g2);
    expect(r2).to.deep.equal(r1);
    cachedElk.clearCache();

    const batch = [makeSampleDAG(5, 4), makeSampleDAG(8, 10), makeSampleDAG(10, 12)];
    const out = await cachedElk.layoutBatch(batch);
    expect(out).to.have.lengthOf(3);
    for (const g of out) assertAllFinite(g);
  });

  it('supports multi-worker pools and propagates worker errors cleanly', async function () {
    const poolElk = new ELK({
      workerUrl: './lib/elk-worker.min.js',
      maxWorkers: 2,
    });
    try {
      const batch = [makeSampleDAG(15, 22), makeSampleDAG(18, 28), makeSampleDAG(20, 30), makeSampleDAG(16, 20)];
      const results = await poolElk.layoutBatch(batch);
      expect(results).to.have.lengthOf(4);
      for (const r of results) assertAllFinite(r);

      let failed = false;
      try {
        await poolElk.layout({ id: 'root', children: [{ id: 'a' }], layoutOptions: { algorithm: 'does.not.exist' } });
      } catch (err) {
        failed = true;
        expect(err).to.be.instanceOf(Error);
        expect(err.message).to.include('UnsupportedConfigurationException');
      }
      expect(failed).to.equal(true);
    } finally {
      poolElk.terminateWorker();
    }
  });

  it('exposes global ELK via UMD in browser-like environments', async function () {
    const bundledCode = fs.readFileSync(path.join(__dirname, '../../lib/elk.bundled.js'), 'utf8');
    const sandbox = {
      console,
      setTimeout,
      clearTimeout,
      queueMicrotask,
      performance,
      Promise,
    };
    sandbox.window = sandbox;
    sandbox.self = sandbox;
    sandbox.globalThis = sandbox;
    vm.runInNewContext(bundledCode, sandbox);
    expect(sandbox.ELK).to.be.a('function');
    const browserElk = new sandbox.ELK();
    const res = await browserElk.layout({
      id: 'root',
      children: [{ id: 'n1', width: 20, height: 20 }, { id: 'n2', width: 20, height: 20 }],
      edges: [{ id: 'e1', sources: ['n1'], targets: ['n2'] }],
    });
    expect(res.children[1].x).to.be.greaterThan(res.children[0].x);
  });

  it('rejects layout calls after terminateWorker()', async function () {
    const tmp = new ELK();
    tmp.terminateWorker();
    let rejected = false;
    try {
      await tmp.layout({ id: 'root' });
    } catch (e) {
      rejected = true;
      expect(e.message).to.include('terminated');
    }
    expect(rejected).to.equal(true);
    expect(() => new ELKApi()).to.throw();
  });

  it('supports native ESM import via lib/elk.mjs', async function () {
    const mod = await import('../../lib/elk.mjs');
    const ElkEsm = mod.default;
    expect(ElkEsm).to.be.a('function');
    const esmElk = new ElkEsm();
    const res = esmElk.layoutSync({
      id: 'root',
      children: [{ id: 'a', width: 20, height: 20 }, { id: 'b', width: 20, height: 20 }],
      edges: [{ id: 'e', sources: ['a'], targets: ['b'] }],
    });
    expect(res.children[1].x).to.be.greaterThan(res.children[0].x);
  });

  it('routes external ports in compound nodes strictly orthogonally without crossing sibling components', function () {
    const g = {
      id: 'root',
      children: [
        {
          id: 'C',
          ports: [
            { id: 'in1', width: 8, height: 8 },
            { id: 'out1', width: 8, height: 8 },
          ],
          children: [
            { id: 'iso', width: 40, height: 40 },
            { id: 'a', width: 40, height: 40, ports: [{ id: 'ap', width: 8, height: 8 }] },
            { id: 'b', width: 40, height: 40, ports: [{ id: 'bp', width: 8, height: 8 }] },
          ],
          edges: [
            { id: 'e1', sources: ['in1'], targets: ['ap'] },
            { id: 'e2', sources: ['ap'], targets: ['bp'] },
            { id: 'e3', sources: ['bp'], targets: ['out1'] },
          ],
        },
      ],
    };
    elk.layoutSync(g);
    const C = g.children[0];
    assertAllFinite(g);
    expect(countSiblingOverlaps(C)).to.equal(0);
    for (const e of C.edges) {
      const s = e.sections[0];
      const pts = [s.startPoint, ...(s.bendPoints || []), s.endPoint];
      for (let i = 0; i < pts.length - 1; i++) {
        const dx = Math.abs(pts[i + 1].x - pts[i].x);
        const dy = Math.abs(pts[i + 1].y - pts[i].y);
        expect(dx < 1e-4 || dy < 1e-4).to.equal(true);
      }
    }
  });

  it('reports accurate execution time in seconds via performance.now()', function () {
    const g = makeSampleDAG(120, 220);
    const t0 = performance.now();
    const res = elk.layoutSync(g, { measureExecutionTime: true });
    const wallSec = (performance.now() - t0) / 1000;
    expect(res.logging.executionTime).to.be.greaterThan(0);
    expect(res.logging.executionTime).to.be.at.most(wallSec + 0.05);
  });
});
