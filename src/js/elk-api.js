/*******************************************************************************
 * Copyright (c) 2017, 2025 Kiel University and others.
 * 
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0.
 * 
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License v. 2.0 are satisfied: GPL-3.0 which is available at
 * https://www.gnu.org/licenses/gpl-3.0-standalone.html.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

const DEFAULT_ALGORITHMS = [
  'layered',
  'stress',
  'mrtree',
  'radial',
  'force',
  'disco',
  'sporeOverlap',
  'sporeCompaction',
  'rectpacking'
]

export default class ELK {

  constructor({
    defaultLayoutOptions = {},
    algorithms = DEFAULT_ALGORITHMS,
    workerFactory,
    workerUrl,
    maxWorkers = 1,
    cache = false,
    maxCacheSize = 128
  } = {}) {
    this.defaultLayoutOptions = defaultLayoutOptions
    this.algorithms = algorithms
    this.initialized = false
    this.terminated = false
    this._cacheEnabled = Boolean(cache)
    this._maxCacheSize = maxCacheSize > 0 ? maxCacheSize : 128
    this._cache = this._cacheEnabled ? new Map() : null

    if (typeof workerUrl === 'undefined' && typeof workerFactory === 'undefined') {
      throw new Error("Cannot construct an ELK without both 'workerUrl' and 'workerFactory'.")
    }

    let factory = workerFactory
    if (typeof workerUrl !== 'undefined' && typeof workerFactory === 'undefined') {
      factory = function (url) { return new Worker(url) }
    }
    this._workerFactory = factory
    this._workerUrl = workerUrl

    const worker = factory(workerUrl)
    if (!worker || typeof worker.postMessage !== 'function') {
      throw new TypeError("Created worker does not provide the required 'postMessage' function.")
    }

    this.worker = new PromisedWorker(worker)

    if (this.worker.isSyncCapable) {
      this.worker.execSync({
        cmd: 'register',
        algorithms: algorithms
      })
      this.initialized = true
      this._initPromise = Promise.resolve()
    } else {
      this._initPromise = this.worker.postMessage({
        cmd: 'register',
        algorithms: algorithms
      }).then(() => {
        this.initialized = true
      })
      // Prevent unhandled rejection at construction time while keeping _initPromise rejected for callers
      this._initPromise.catch(() => {})
    }

    // Optional multi-worker pool for parallel batch layouts
    this._pool = null
    this._maxWorkers = (!this.worker.isSyncCapable && maxWorkers > 1) ? Math.floor(maxWorkers) : 1
    if (this._maxWorkers > 1) {
      this._initPool()
    }
  }

  _initPool() {
    this._pool = [{ pw: this.worker, init: this._initPromise, inflight: 0 }]
    for (let i = 1; i < this._maxWorkers; i++) {
      const raw = this._workerFactory(this._workerUrl)
      const pw = new PromisedWorker(raw)
      const init = pw.postMessage({
        cmd: 'register',
        algorithms: this.algorithms
      })
      init.catch(() => {})
      this._pool.push({ pw, init, inflight: 0 })
    }
  }

  _pickWorkerSlot() {
    if (!this._pool || this._pool.length <= 1) {
      return null
    }
    let best = this._pool[0]
    for (let i = 1; i < this._pool.length; i++) {
      if (this._pool[i].inflight < best.inflight) {
        best = this._pool[i]
      }
    }
    return best
  }

  layout(graph, {
    layoutOptions = this.defaultLayoutOptions,
    logging = false,
    measureExecutionTime = false,
    cache = this._cacheEnabled
  } = {}) {
    if (!graph) {
      return Promise.reject(new Error("Missing mandatory parameter 'graph'."))
    }
    if (this.terminated) {
      return Promise.reject(new Error('ELK worker has been terminated.'))
    }

    if (this.worker.isSyncCapable) {
      return Promise.resolve().then(() =>
        this.layoutSync(graph, { layoutOptions, logging, measureExecutionTime, cache })
      )
    }

    const msg = {
      cmd: 'layout',
      graph: graph,
      layoutOptions: layoutOptions,
      options: {
        logging: logging,
        measureExecutionTime: measureExecutionTime
      }
    }

    const slot = this._pickWorkerSlot()
    if (slot) {
      slot.inflight++
      return slot.init
        .then(() => slot.pw.postMessage(msg))
        .finally(() => { slot.inflight-- })
    }

    return this._initPromise.then(() => this.worker.postMessage(msg))
  }

  /**
   * Synchronous graph layout execution (available whenever running in-thread without an external Web Worker).
   * Eliminates Promise/microtask overhead completely for interactive diagram editors and SSR.
   */
  layoutSync(graph, {
    layoutOptions = this.defaultLayoutOptions,
    logging = false,
    measureExecutionTime = false,
    cache = this._cacheEnabled
  } = {}) {
    if (!graph) {
      throw new Error("Missing mandatory parameter 'graph'.")
    }
    if (this.terminated) {
      throw new Error('ELK worker has been terminated.')
    }
    if (!this.worker.isSyncCapable) {
      throw new Error("layoutSync() is only supported when running in-thread (without 'workerUrl').")
    }

    let cacheKey = null
    if (cache && !logging && !measureExecutionTime) {
      cacheKey = computeGraphCacheKey(graph, layoutOptions)
      if (cacheKey !== null && this._cache && this._cache.has(cacheKey)) {
        const snapshot = this._cache.get(cacheKey)
        // Refresh LRU order
        this._cache.delete(cacheKey)
        this._cache.set(cacheKey, snapshot)
        applyLayoutSnapshot(graph, snapshot)
        if ('logging' in graph) delete graph.logging
        return graph
      }
    }

    const result = this.worker.execSync({
      cmd: 'layout',
      graph: graph,
      layoutOptions: layoutOptions,
      options: {
        logging: logging,
        measureExecutionTime: measureExecutionTime
      }
    })

    if (cacheKey !== null) {
      if (!this._cache) this._cache = new Map()
      if (this._cache.size >= this._maxCacheSize) {
        const oldestKey = this._cache.keys().next().value
        this._cache.delete(oldestKey)
      }
      this._cache.set(cacheKey, extractLayoutSnapshot(result))
    }

    return result
  }

  /**
   * Lay out a batch of graphs, automatically distributing across the worker pool if configured.
   */
  layoutBatch(graphs, options = {}) {
    if (!Array.isArray(graphs)) {
      return Promise.reject(new TypeError("Parameter 'graphs' must be an array."))
    }
    if (this.worker.isSyncCapable) {
      return Promise.resolve().then(() => this.layoutBatchSync(graphs, options))
    }
    return Promise.all(graphs.map((g) => this.layout(g, options)))
  }

  /**
   * Synchronously lay out an array of graphs in-thread.
   */
  layoutBatchSync(graphs, options = {}) {
    if (!Array.isArray(graphs)) {
      throw new TypeError("Parameter 'graphs' must be an array.")
    }
    const out = new Array(graphs.length)
    for (let i = 0; i < graphs.length; i++) {
      out[i] = this.layoutSync(graphs[i], options)
    }
    return out
  }

  clearCache() {
    if (this._cache) {
      this._cache.clear()
    }
  }

  knownLayoutAlgorithms() {
    if (this.worker.isSyncCapable) {
      return Promise.resolve().then(() => this.knownLayoutAlgorithmsSync())
    }
    return this._initPromise.then(() => this.worker.postMessage({ cmd: 'algorithms' }))
  }

  knownLayoutAlgorithmsSync() {
    if (!this.worker.isSyncCapable) {
      throw new Error("knownLayoutAlgorithmsSync() is only supported when running in-thread.")
    }
    return this.worker.execSync({ cmd: 'algorithms' })
  }

  knownLayoutOptions() {
    if (this.worker.isSyncCapable) {
      return Promise.resolve().then(() => this.knownLayoutOptionsSync())
    }
    return this._initPromise.then(() => this.worker.postMessage({ cmd: 'options' }))
  }

  knownLayoutOptionsSync() {
    if (!this.worker.isSyncCapable) {
      throw new Error("knownLayoutOptionsSync() is only supported when running in-thread.")
    }
    return this.worker.execSync({ cmd: 'options' })
  }

  knownLayoutCategories() {
    if (this.worker.isSyncCapable) {
      return Promise.resolve().then(() => this.knownLayoutCategoriesSync())
    }
    return this._initPromise.then(() => this.worker.postMessage({ cmd: 'categories' }))
  }

  knownLayoutCategoriesSync() {
    if (!this.worker.isSyncCapable) {
      throw new Error("knownLayoutCategoriesSync() is only supported when running in-thread.")
    }
    return this.worker.execSync({ cmd: 'categories' })
  }

  terminateWorker() {
    this.terminated = true
    if (this._pool) {
      for (let i = 0; i < this._pool.length; i++) {
        this._pool[i].pw.terminate()
      }
      this._pool = null
    } else if (this.worker) {
      this.worker.terminate()
    }
  }

}

class PromisedWorker {

  constructor(worker) {
    if (worker === undefined) {
      throw new Error("Missing mandatory parameter 'worker'.")
    }
    this.resolvers = Object.create(null)
    this.id = 0
    this.worker = worker
    this.isSyncCapable = Boolean(
      worker.__isSyncFakeWorker && typeof worker.dispatchSync === 'function'
    )

    this.worker.onmessage = (answer) => {
      this.receive(this, answer)
    }

    this.worker.onerror = (err) => {
      const error = err instanceof Error
        ? err
        : new Error((err && err.message) ? err.message : 'ELK Web Worker error')
      this.rejectAll(error)
    }
  }

  execSync(msg) {
    try {
      return this.worker.dispatchSync(msg)
    } catch (err) {
      this.convertGwtStyleError(err)
      throw err
    }
  }

  postMessage(msg) {
    const id = this.id++
    msg.id = id
    const self = this
    return new Promise(function (resolve, reject) {
      self.resolvers[id] = function (err, res) {
        if (err) {
          self.convertGwtStyleError(err)
          reject(err)
        } else {
          resolve(res)
        }
      }
      self.worker.postMessage(msg)
    })
  }

  receive(self, answer) {
    const json = answer && answer.data
    if (!json) return
    const resolver = self.resolvers[json.id]
    if (resolver) {
      delete self.resolvers[json.id]
      if (json.error) {
        let err = json.error
        if (!(err instanceof Error) && typeof err === 'object') {
          const wrapped = new Error(err.message || String(err))
          if (err.stack) wrapped.stack = err.stack
          if (err.cause) wrapped.cause = err.cause
          if (err.__java$exception) wrapped.__java$exception = err.__java$exception
          err = wrapped
        }
        resolver(err)
      } else {
        resolver(null, json.data)
      }
    }
  }

  rejectAll(error) {
    const pending = this.resolvers
    this.resolvers = Object.create(null)
    for (const id in pending) {
      pending[id](error)
    }
  }

  terminate() {
    this.rejectAll(new Error('ELK worker terminated.'))
    if (this.worker && typeof this.worker.terminate === 'function') {
      this.worker.terminate()
    }
  }

  convertGwtStyleError(err) {
    if (!err || typeof err !== 'object') {
      return
    }
    const javaException = err['__java$exception']
    if (javaException) {
      if (javaException.cause && javaException.cause.backingJsObject) {
        err.cause = javaException.cause.backingJsObject
        this.convertGwtStyleError(err.cause)
      }
      delete err['__java$exception']
    }
  }
}

function computeGraphCacheKey(graph, layoutOptions) {
  try {
    return JSON.stringify([layoutOptions || null, stripOutputCoords(graph)])
  } catch (_) {
    return null
  }
}

function stripOutputCoords(node) {
  if (!node || typeof node !== 'object') return node
  return {
    id: node.id,
    w: node.width,
    h: node.height,
    o: node.layoutOptions || node.properties || null,
    s: node.individualSpacings || null,
    p: node.ports ? node.ports.map((p) => ({
      id: p.id, w: p.width, h: p.height, px: p.x, py: p.y,
      o: p.layoutOptions || p.properties || null,
      l: p.labels ? p.labels.map((l) => ({ id: l.id, t: l.text, w: l.width, h: l.height, o: l.layoutOptions || l.properties || null })) : null
    })) : null,
    l: node.labels ? node.labels.map((l) => ({ id: l.id, t: l.text, w: l.width, h: l.height, o: l.layoutOptions || l.properties || null })) : null,
    c: node.children ? node.children.map(stripOutputCoords) : null,
    e: node.edges ? node.edges.map((e) => ({
      id: e.id,
      src: e.sources || e.source,
      sp: e.sourcePort,
      tgt: e.targets || e.target,
      tp: e.targetPort,
      o: e.layoutOptions || e.properties || null,
      l: e.labels ? e.labels.map((l) => ({ id: l.id, t: l.text, w: l.width, h: l.height, o: l.layoutOptions || l.properties || null })) : null
    })) : null
  }
}

function extractLayoutSnapshot(node) {
  return {
    x: node.x,
    y: node.y,
    width: node.width,
    height: node.height,
    ports: node.ports ? node.ports.map((p) => ({
      x: p.x, y: p.y, width: p.width, height: p.height,
      labels: p.labels ? p.labels.map((l) => ({ x: l.x, y: l.y, width: l.width, height: l.height })) : null
    })) : null,
    labels: node.labels ? node.labels.map((l) => ({ x: l.x, y: l.y, width: l.width, height: l.height })) : null,
    edges: node.edges ? node.edges.map((e) => ({
      container: e.container,
      sections: e.sections ? JSON.parse(JSON.stringify(e.sections)) : undefined,
      junctionPoints: e.junctionPoints ? JSON.parse(JSON.stringify(e.junctionPoints)) : undefined,
      labels: e.labels ? e.labels.map((l) => ({ x: l.x, y: l.y, width: l.width, height: l.height })) : null
    })) : null,
    children: node.children ? node.children.map(extractLayoutSnapshot) : null
  }
}

function applyLayoutSnapshot(node, snap) {
  node.x = snap.x
  node.y = snap.y
  node.width = snap.width
  node.height = snap.height
  if (snap.ports && node.ports) {
    for (let i = 0; i < snap.ports.length; i++) {
      const sp = snap.ports[i], tp = node.ports[i]
      tp.x = sp.x; tp.y = sp.y; tp.width = sp.width; tp.height = sp.height
      if (sp.labels && tp.labels) {
        for (let j = 0; j < sp.labels.length; j++) {
          Object.assign(tp.labels[j], sp.labels[j])
        }
      }
    }
  }
  if (snap.labels && node.labels) {
    for (let i = 0; i < snap.labels.length; i++) {
      Object.assign(node.labels[i], snap.labels[i])
    }
  }
  if (snap.edges && node.edges) {
    for (let i = 0; i < snap.edges.length; i++) {
      const se = snap.edges[i], te = node.edges[i]
      if (se.container !== undefined) te.container = se.container
      if (se.sections !== undefined) te.sections = JSON.parse(JSON.stringify(se.sections))
      if (se.junctionPoints !== undefined) te.junctionPoints = JSON.parse(JSON.stringify(se.junctionPoints))
      if (se.labels && te.labels) {
        for (let j = 0; j < se.labels.length; j++) {
          Object.assign(te.labels[j], se.labels[j])
        }
      }
    }
  }
  if (snap.children && node.children) {
    for (let i = 0; i < snap.children.length; i++) {
      applyLayoutSnapshot(node.children[i], snap.children[i])
    }
  }
}
