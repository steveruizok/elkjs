/*******************************************************************************
 * Copyright (c) 2025 Kiel University, Steve Ruiz and contributors.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

'use strict';

const { createRegistry, layoutGraph } = require('./index');

const enqueueMicrotask = (typeof queueMicrotask === 'function')
  ? queueMicrotask
  : (fn) => Promise.resolve().then(fn);

function createDispatcher() {
  const registry = createRegistry();

  function execCommand(data) {
    switch (data.cmd) {
      case 'register':
        registry.register(data.algorithms);
        return undefined;
      case 'algorithms':
        return registry.getAlgorithms();
      case 'options':
        return registry.getOptions();
      case 'categories':
        return registry.getCategories();
      case 'layout':
        return layoutGraph(registry, data.graph, data.layoutOptions || null, data.options || null);
      default:
        return undefined;
    }
  }

  function handleMessage(data, postMessage) {
    try {
      const res = execCommand(data);
      if (data.cmd === 'register') {
        postMessage({ id: data.id });
      } else {
        postMessage({ id: data.id, data: res });
      }
    } catch (err) {
      postMessage({ id: data && data.id, error: err });
    }
  }

  return { execCommand, handleMessage };
}

class FakeWorker {
  constructor() {
    this.__isSyncFakeWorker = true;
    this.terminated = false;
    this.onmessage = null;
    this.onerror = null;
    this._dispatcher = createDispatcher();
  }

  dispatchSync(msg) {
    if (this.terminated) {
      throw new Error('ELK worker has been terminated.');
    }
    return this._dispatcher.execCommand(msg);
  }

  postMessage(msg) {
    if (this.terminated) return;
    enqueueMicrotask(() => {
      if (this.terminated) return;
      this._dispatcher.handleMessage(msg, (reply) => {
        if (!this.terminated && typeof this.onmessage === 'function') {
          this.onmessage({ data: reply });
        }
      });
    });
  }

  terminate() {
    this.terminated = true;
  }
}

function attachNodeWorker(nodeRequire) {
  if (typeof nodeRequire !== 'function') return;
  try {
    const wt = nodeRequire('node:worker_threads');
    if (wt && !wt.isMainThread && wt.parentPort) {
      const pp = wt.parentPort;
      const dispatcher = createDispatcher();
      pp.on('message', (data) => {
        dispatcher.handleMessage(data, (reply) => {
          try {
            pp.postMessage(reply);
          } catch (cloneErr) {
            if (reply && reply.error) {
              pp.postMessage({
                id: reply.id,
                error: { message: reply.error.message || String(reply.error), stack: reply.error.stack },
              });
            } else {
              throw cloneErr;
            }
          }
        });
      });
    }
  } catch (_) {
    // Not running inside node:worker_threads
  }
}

if (typeof module !== 'undefined' && module.exports) {
  Object.defineProperty(module.exports, '__esModule', { value: true });
  module.exports = {
    default: FakeWorker,
    Worker: FakeWorker,
    attachNodeWorker,
  };
}

// Browser Web Worker / web-worker context
if (typeof document === 'undefined' && typeof self !== 'undefined' && typeof self.postMessage === 'function') {
  const dispatcher = createDispatcher();
  self.onmessage = function (event) {
    dispatcher.handleMessage(event.data, (reply) => {
      try {
        self.postMessage(reply);
      } catch (cloneErr) {
        if (reply && reply.error) {
          self.postMessage({
            id: reply.id,
            error: { message: reply.error.message || String(reply.error), stack: reply.error.stack },
          });
        } else {
          throw cloneErr;
        }
      }
    });
  };
} else if (
  typeof process !== 'undefined' &&
  process.versions &&
  process.versions.node &&
  typeof module !== 'undefined' &&
  typeof module.require === 'function'
) {
  attachNodeWorker(module.require.bind(module));
}
