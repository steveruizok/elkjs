/*******************************************************************************
 * Copyright (c) 2025 Kiel University, Steve Ruiz and contributors.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/

'use strict';

const hasPerf = typeof performance !== 'undefined' && typeof performance.now === 'function';
function nowMs() {
  return hasPerf ? performance.now() : Date.now();
}

const NOOP_MONITOR = {
  recordLogs: false,
  recordTime: false,
  begin() {},
  done() {},
  log() {},
  subTask() { return NOOP_MONITOR; },
  toJson() { return undefined; },
};

class ProgressMonitor {
  constructor(recordLogs, recordTime) {
    this.recordLogs = Boolean(recordLogs);
    this.recordTime = Boolean(recordTime);
    this.name = '';
    this.logs = null;
    this.children = null;
    this._startMs = 0;
    this.executionTime = 0;
  }

  begin(name) {
    this.name = name || '';
    if (this.recordTime) {
      this._startMs = nowMs();
    }
  }

  done() {
    if (this.recordTime) {
      this.executionTime = (nowMs() - this._startMs) * 1e-3;
    }
  }

  log(msg) {
    if (this.recordLogs && msg !== null && msg !== undefined) {
      if (this.logs === null) this.logs = [];
      this.logs.push(String(msg));
    }
  }

  subTask() {
    const child = new ProgressMonitor(this.recordLogs, this.recordTime);
    if (this.children === null) this.children = [];
    this.children.push(child);
    return child;
  }

  toJson() {
    const out = { name: this.name };
    if (this.recordLogs && this.logs !== null && this.logs.length > 0) {
      out.logs = this.logs;
    }
    if (this.recordTime) {
      out.executionTime = this.executionTime;
    }
    if (this.children !== null && this.children.length > 0) {
      const ch = new Array(this.children.length);
      for (let i = 0; i < this.children.length; i++) {
        ch[i] = this.children[i].toJson();
      }
      out.children = ch;
    }
    return out;
  }
}

function createMonitor(recordLogs, recordTime) {
  if (!recordLogs && !recordTime) return NOOP_MONITOR;
  return new ProgressMonitor(recordLogs, recordTime);
}

module.exports = { NOOP_MONITOR, ProgressMonitor, createMonitor };
