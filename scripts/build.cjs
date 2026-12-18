#!/usr/bin/env node
/**
 * Pure-Node build script for elkjs (zero Java/GWT required).
 * Produces the full lib/ artifact set:
 *   - lib/elk-worker.js       (unminified worker + FakeWorker)
 *   - lib/elk-worker.min.js   (minified worker + FakeWorker)
 *   - lib/elk-api.js          (UMD: CJS + AMD + global ELK, API only)
 *   - lib/elk.bundled.js      (UMD: CJS + AMD + global ELK, API + inline engine)
 *   - lib/main.js             (CJS Node entry point with worker_threads + FakeWorker)
 *   - lib/elk.mjs             (ESM entry point)
 *   - lib/*.d.ts              (TypeScript declarations)
 */

'use strict';

const fs = require('node:fs');
const path = require('node:path');
const esbuild = require('esbuild');

const rootDir = path.resolve(__dirname, '..');
const libDir = path.join(rootDir, 'lib');
const srcJs = path.join(rootDir, 'src', 'js');
const typingsDir = path.join(rootDir, 'typings');

function wrapUmd(globalName, iifeCode) {
  return (
    '(function(root,factory){' +
    'if(typeof exports==="object"&&typeof module==="object"){var e=factory();Object.defineProperty(exports,"__esModule",{value:true});module.exports=e;e.default=e;}' +
    'else if(typeof define==="function"&&define.amd){define([],factory);}' +
    'else if(typeof exports==="object"){exports["' + globalName + '"]=factory();}' +
    'else{root["' + globalName + '"]=factory();}' +
    '})(typeof globalThis!=="undefined"?globalThis:typeof self!=="undefined"?self:this,function(){\n' +
    iifeCode + '\nreturn (__ELK_EXPORT__&&__ELK_EXPORT__.default)||__ELK_EXPORT__;\n});\n'
  );
}

// Wrap worker IIFE so it works in CJS (require('./elk-worker.js')),
// browser Web Workers (new Worker('./elk-worker.js')), and Node worker_threads.
function wrapWorker(iifeCode) {
  return (
    '(function(){\n' +
    iifeCode +
    '\nvar _w=(__ELK_WORKER__&&(__ELK_WORKER__.Worker||__ELK_WORKER__.default))||__ELK_WORKER__;' +
    '\nif(typeof process!=="undefined"&&process.versions&&process.versions.node&&typeof module==="object"&&typeof module.require==="function"&&__ELK_WORKER__&&typeof __ELK_WORKER__.attachNodeWorker==="function"){__ELK_WORKER__.attachNodeWorker(module.require.bind(module));}' +
    '\nif(typeof module==="object"&&module.exports){Object.defineProperty(module.exports,"__esModule",{value:true});module.exports={"default":_w,Worker:_w};}' +
    '\n})();\n'
  );
}

async function build() {
  const t0 = performance.now();
  fs.rmSync(libDir, { recursive: true, force: true });
  fs.mkdirSync(libDir, { recursive: true });

  const common = {
    bundle: true,
    platform: 'neutral',
    mainFields: ['main', 'module'],
    target: ['es2020'],
    loader: { '.json': 'text' },
    legalComments: 'none',
  };

  // 1. Worker (unminified)
  const wPretty = await esbuild.build({
    ...common,
    entryPoints: [path.join(srcJs, 'engine', 'worker.js')],
    format: 'iife',
    globalName: '__ELK_WORKER__',
    minify: false,
    write: false,
  });
  fs.writeFileSync(path.join(libDir, 'elk-worker.js'), wrapWorker(wPretty.outputFiles[0].text));

  // 2. Worker (minified)
  const wMin = await esbuild.build({
    ...common,
    entryPoints: [path.join(srcJs, 'engine', 'worker.js')],
    format: 'iife',
    globalName: '__ELK_WORKER__',
    minify: true,
    write: false,
  });
  fs.writeFileSync(path.join(libDir, 'elk-worker.min.js'), wrapWorker(wMin.outputFiles[0].text));

  // 3. elk-api.js (UMD: CJS, AMD, browser <script>)
  const apiRes = await esbuild.build({
    ...common,
    entryPoints: [path.join(srcJs, 'main-api.js')],
    format: 'iife',
    globalName: '__ELK_EXPORT__',
    minify: true,
    write: false,
  });
  fs.writeFileSync(path.join(libDir, 'elk-api.js'), wrapUmd('ELK', apiRes.outputFiles[0].text));

  const inlineWorkerPlugin = {
    name: 'inline-worker',
    setup(b) {
      b.onResolve({ filter: /^\.\/elk-worker\.min\.js$/ }, () => ({
        path: path.join(srcJs, 'engine', 'worker.js'),
      }));
    },
  };

  // 4. elk.bundled.js (UMD: browser-ready API + inline engine)
  const bundledRes = await esbuild.build({
    ...common,
    entryPoints: [path.join(srcJs, 'main-node.js')],
    format: 'iife',
    globalName: '__ELK_EXPORT__',
    minify: true,
    write: false,
    plugins: [inlineWorkerPlugin],
  });
  fs.writeFileSync(path.join(libDir, 'elk.bundled.js'), wrapUmd('ELK', bundledRes.outputFiles[0].text));

  // 5. main.js (CJS Node entry point)
  await esbuild.build({
    ...common,
    entryPoints: [path.join(srcJs, 'main-node.js')],
    outfile: path.join(libDir, 'main.js'),
    format: 'cjs',
    minify: true,
    external: ['./elk-worker.min.js'],
  });

  // 6. elk.mjs (ESM wrapper)
  const esmRes = await esbuild.build({
    ...common,
    entryPoints: [path.join(srcJs, 'main-node.js')],
    format: 'iife',
    globalName: '__ELK_EXPORT__',
    minify: true,
    write: false,
    plugins: [inlineWorkerPlugin],
  });
  fs.writeFileSync(
    path.join(libDir, 'elk.mjs'),
    esmRes.outputFiles[0].text + '\nexport default (__ELK_EXPORT__&&__ELK_EXPORT__.default)||__ELK_EXPORT__;\n'
  );

  // 7. Copy TypeScript declarations
  for (const file of fs.readdirSync(typingsDir)) {
    if (file.endsWith('.d.ts')) {
      fs.copyFileSync(path.join(typingsDir, file), path.join(libDir, file));
    }
  }

  const dt = performance.now() - t0;
  console.log('Built pure-JS elkjs into lib/ in ' + dt.toFixed(1) + ' ms');
}

build().catch((err) => {
  console.error(err);
  process.exit(1);
});
