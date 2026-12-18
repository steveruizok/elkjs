/*******************************************************************************
 * Copyright (c) 2021, 2025 Kiel University and others.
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
const ELK = require('./elk-api.js').default

// Opaque dynamic require for Node-only worker modules so browser bundlers
// (Webpack, Vite, Rollup, Next.js, Browserify) never fail with
// "Can't resolve 'web-worker'" or "Can't resolve 'worker_threads'".
function getNodeRequire() {
  if (
    typeof process !== 'undefined' &&
    process.versions &&
    process.versions.node &&
    typeof module !== 'undefined' &&
    typeof module.require === 'function'
  ) {
    return module.require.bind(module)
  }
  return null
}

function createNodeWorkerThread(wt, pathMod, url) {
  const resolved = (typeof url === 'string' && !url.startsWith('file:'))
    ? pathMod.resolve(url)
    : url
  const thread = new wt.Worker(resolved)
  const wrapper = {
    onmessage: null,
    onerror: null,
    postMessage(msg) {
      thread.postMessage(msg)
    },
    terminate() {
      thread.terminate()
    }
  }
  thread.on('message', (data) => {
    if (typeof wrapper.onmessage === 'function') {
      wrapper.onmessage({ data })
    }
  })
  thread.on('error', (err) => {
    if (typeof wrapper.onerror === 'function') {
      wrapper.onerror(err)
    }
  })
  return wrapper
}

class ELKNode extends ELK {
  constructor(options = {}) {
    const optionsClone = Object.assign({}, options)

    if (options.workerUrl && !optionsClone.workerFactory) {
      const nodeReq = getNodeRequire()
      if (nodeReq) {
        let configured = false
        try {
          const wt = nodeReq('node:worker_threads')
          const pathMod = nodeReq('node:path')
          if (wt && wt.Worker) {
            optionsClone.workerFactory = function (url) {
              return createNodeWorkerThread(wt, pathMod, url)
            }
            configured = true
          }
        } catch (_) {}

        if (!configured) {
          try {
            const WebWorker = nodeReq('web-worker')
            optionsClone.workerFactory = function (url) {
              return new WebWorker(url)
            }
            configured = true
          } catch (_) {}
        }

        if (!configured) {
          console.warn(
            "Web worker requested in Node.js, but neither 'node:worker_threads' nor 'web-worker' could be loaded.\n" +
            '... Falling back to non-web worker version.'
          )
        }
      } else if (typeof Worker === 'function') {
        optionsClone.workerFactory = function (url) {
          return new Worker(url)
        }
      }
    }

    if (!optionsClone.workerFactory) {
      const { Worker: FakeWorker } = require('./elk-worker.min.js')
      optionsClone.workerFactory = function (url) {
        return new FakeWorker(url)
      }
    }

    super(optionsClone)
  }
}

Object.defineProperty(module.exports, '__esModule', {
  value: true
})
module.exports = ELKNode
ELKNode.default = ELKNode
