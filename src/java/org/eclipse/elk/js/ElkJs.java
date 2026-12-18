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
package org.eclipse.elk.js;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gwt.core.client.EntryPoint;
import com.google.gwt.core.client.JavaScriptObject;
import com.google.gwt.core.client.JsArray;
import com.google.gwt.core.client.JsArrayString;
import com.google.gwt.json.client.JSONArray;
import com.google.gwt.json.client.JSONObject;

import org.eclipse.elk.core.LayoutConfigurator;
import org.eclipse.elk.core.RecursiveGraphLayoutEngine;
import org.eclipse.elk.core.data.ILayoutMetaData;
import org.eclipse.elk.core.data.LayoutMetaDataService;
import org.eclipse.elk.core.data.LayoutOptionData;
import org.eclipse.elk.core.options.CoreOptions;
import org.eclipse.elk.core.util.BasicProgressMonitor;
import org.eclipse.elk.core.util.ElkUtil;
import org.eclipse.elk.core.util.IElkProgressMonitor;
import org.eclipse.elk.core.util.LoggedGraph;

import org.eclipse.elk.graph.ElkEdge;
import org.eclipse.elk.graph.ElkLabel;
import org.eclipse.elk.graph.ElkNode;
import org.eclipse.elk.graph.ElkPort;
import org.eclipse.elk.graph.json.JsonMetaDataConverter;

import org.eclipse.elk.alg.common.compaction.options.PolyominoOptions;
import org.eclipse.elk.alg.disco.options.DisCoMetaDataProvider;
import org.eclipse.elk.alg.layered.options.LayeredMetaDataProvider;
import org.eclipse.elk.alg.force.options.ForceMetaDataProvider;
import org.eclipse.elk.alg.force.options.StressMetaDataProvider;
import org.eclipse.elk.alg.mrtree.options.MrTreeMetaDataProvider;
import org.eclipse.elk.alg.radial.options.RadialMetaDataProvider;
import org.eclipse.elk.alg.spore.options.SporeMetaDataProvider;
import org.eclipse.elk.alg.rectpacking.options.RectPackingMetaDataProvider;

/**
 * GWT EntryPoint for elkjs worker and synchronous in-thread engine.
 */
public class ElkJs implements EntryPoint {

    private static final LayoutMetaDataService SERVICE = LayoutMetaDataService.getInstance();
    private static final RecursiveGraphLayoutEngine ENGINE = new RecursiveGraphLayoutEngine();
    private static boolean coreRegistered = false;
    private static final Set<String> REGISTERED_ALGS = new HashSet<String>();

    /** Singleton zero-allocation progress monitor when neither logging nor timing is requested. */
    private static final IElkProgressMonitor NOOP_MONITOR = new IElkProgressMonitor() {
        @Override public boolean isCanceled() { return false; }
        @Override public boolean begin(final String name, final float totalWork) { return false; }
        @Override public void worked(final float work) { }
        @Override public void done() { }
        @Override public boolean isRunning() { return false; }
        @Override public String getTaskName() { return null; }
        @Override public IElkProgressMonitor subTask(final float work) { return this; }
        @Override public List<IElkProgressMonitor> getSubMonitors() { return Collections.emptyList(); }
        @Override public IElkProgressMonitor getParentMonitor() { return null; }
        @Override public boolean isLoggingEnabled() { return false; }
        @Override public boolean isLogPersistenceEnabled() { return false; }
        @Override public void log(final Object object) { }
        @Override public List<String> getLogs() { return null; }
        @Override public void logGraph(final ElkNode graph, final String tag) { }
        @Override public void logGraph(final Object graph, final String tag, final LoggedGraph.Type graphType) { }
        @Override public List<LoggedGraph> getLoggedGraphs() { return null; }
        @Override public boolean isExecutionTimeMeasured() { return false; }
        @Override public double getExecutionTime() { return 0; }
    };

    @Override
    public void onModuleLoad() {
        exportLayout();
    }

    // CHECKSTYLEOFF LineLength
    private static native void exportLayout() /*-{
        var enqueueMicrotask = (typeof queueMicrotask === 'function')
            ? queueMicrotask
            : function(fn) { Promise.resolve().then(fn); };

        function execCommand(data) {
            switch (data.cmd) {
                case 'algorithms':
                    return @org.eclipse.elk.js.ElkJs::getLayoutAlgorithms(*)();
                case 'categories':
                    return @org.eclipse.elk.js.ElkJs::getLayoutCategories(*)();
                case 'options':
                    return @org.eclipse.elk.js.ElkJs::getLayoutOptions(*)();
                case 'register':
                    @org.eclipse.elk.js.ElkJs::registerLayoutAlgorithms(*)(data.algorithms);
                    return undefined;
                case 'layout':
                    @org.eclipse.elk.js.ElkJs::layout(*)(data.graph, data.layoutOptions || null, data.options || null);
                    return data.graph;
                default:
                    return undefined;
            }
        }

        function Dispatcher(worker) {
            var _this = this;
            this.execSync = execCommand;
            this.dispatch = function(event) {
                var data = event.data;
                var res = execCommand(data);
                if (data.cmd === 'register') {
                    worker.postMessage({ id: data.id });
                } else {
                    worker.postMessage({ id: data.id, data: res });
                }
            };

            this.saveDispatch = function(event) {
                try {
                    _this.dispatch(event);
                } catch (err) {
                    worker.postMessage({ id: event.data && event.data.id, error: err });
                }
            };
        }

        function FakeWorker(url) {
            var _this = this;
            this.__isSyncFakeWorker = true;
            this.terminated = false;

            this.dispatcher = new Dispatcher({
                postMessage: function(msg) {
                    if (!_this.terminated && typeof _this.onmessage === 'function') {
                        _this.onmessage({ data: msg });
                    }
                }
            });

            this.dispatchSync = function(msg) {
                return execCommand(msg);
            };

            this.postMessage = function(msg) {
                if (_this.terminated) return;
                enqueueMicrotask(function() {
                    if (!_this.terminated) {
                        _this.dispatcher.saveDispatch({ data: msg });
                    }
                });
            };

            this.terminate = function() {
                _this.terminated = true;
            };
        }

        if (typeof module !== "undefined" && module.exports) {
            Object.defineProperty(exports, "__esModule", {
                value: true
            });
            module.exports = {
                'default': FakeWorker,
                Worker: FakeWorker,
                execSync: execCommand
            };
        }

        if (typeof document === "undefined" && typeof self !== "undefined") {
            var dispatcher = new Dispatcher(self);
            self.onmessage = dispatcher.saveDispatch;
        } else if (typeof process !== "undefined" && process.versions && process.versions.node && typeof require === "function") {
            try {
                var wtMod = 'worker' + '_threads';
                var wt = require(wtMod);
                if (wt && !wt.isMainThread && wt.parentPort) {
                    var pp = wt.parentPort;
                    var nodeDispatcher = new Dispatcher({
                        postMessage: function(msg) {
                            try {
                                pp.postMessage(msg);
                            } catch (cloneErr) {
                                // GWT Error objects may carry non-cloneable internal closures; serialize cleanly
                                if (msg && msg.error) {
                                    pp.postMessage({
                                        id: msg.id,
                                        error: {
                                            message: msg.error.message || ('' + msg.error),
                                            stack: msg.error.stack
                                        }
                                    });
                                } else {
                                    throw cloneErr;
                                }
                            }
                        }
                    });
                    pp.on('message', function(data) {
                        nodeDispatcher.saveDispatch({ data: data });
                    });
                }
            } catch (e) {
                // Not running inside node:worker_threads
            }
        }
    }-*/;

    public static void registerLayoutAlgorithms(final JavaScriptObject arrayObj) {
        boolean changed = false;
        if (!coreRegistered) {
            SERVICE.registerLayoutMetaDataProviders(new CoreOptions());
            coreRegistered = true;
            changed = true;
        }
        if (arrayObj == null) {
            return;
        }

        final JsArrayString arr = arrayObj.cast();
        final int len = arr.length();
        for (int i = 0; i < len; ++i) {
            String alg = arr.get(i);
            if (alg == null || REGISTERED_ALGS.contains(alg)) {
                continue;
            }
            if (alg.equals("layered")) {
                SERVICE.registerLayoutMetaDataProviders(new LayeredMetaDataProvider());
                REGISTERED_ALGS.add(alg);
                changed = true;
            } else if (alg.equals("force")) {
                SERVICE.registerLayoutMetaDataProviders(new ForceMetaDataProvider());
                REGISTERED_ALGS.add(alg);
                changed = true;
            } else if (alg.equals("stress")) {
                SERVICE.registerLayoutMetaDataProviders(new StressMetaDataProvider());
                REGISTERED_ALGS.add(alg);
                changed = true;
            } else if (alg.equals("mrtree")) {
                SERVICE.registerLayoutMetaDataProviders(new MrTreeMetaDataProvider());
                REGISTERED_ALGS.add(alg);
                changed = true;
            } else if (alg.equals("radial")) {
                SERVICE.registerLayoutMetaDataProviders(new RadialMetaDataProvider());
                REGISTERED_ALGS.add(alg);
                changed = true;
            } else if (alg.equals("disco")) {
                SERVICE.registerLayoutMetaDataProviders(new PolyominoOptions(), new DisCoMetaDataProvider());
                REGISTERED_ALGS.add(alg);
                changed = true;
            } else if (alg.equals("sporeOverlap") || alg.equals("sporeCompaction")) {
                SERVICE.registerLayoutMetaDataProviders(new SporeMetaDataProvider());
                REGISTERED_ALGS.add("sporeOverlap");
                REGISTERED_ALGS.add("sporeCompaction");
                changed = true;
            } else if (alg.equals("rectpacking")) {
                SERVICE.registerLayoutMetaDataProviders(new RectPackingMetaDataProvider());
                REGISTERED_ALGS.add(alg);
                changed = true;
            }
        }
        if (changed) {
            FastJsonImporter.invalidateOptionCaches();
        }
    }

    public static void layout(final JavaScriptObject graphObj,
                              final JavaScriptObject layoutOptionsObj,
                              final JavaScriptObject optionsObj) {
        final FastJsonImporter importer = new FastJsonImporter();
        final ElkNode elkGraph = importer.transform(graphObj);

        if (layoutOptionsObj != null && hasOwnKeys(layoutOptionsObj)) {
            LayoutConfigurator lc = optsToCfgFast(layoutOptionsObj);
            if (lc != null) {
                ElkUtil.applyVisitors(elkGraph, lc);
            }
        }

        final boolean recordLogs = optionsObj != null && getBoolOpt(optionsObj, "logging");
        final boolean recordExecutionTime = optionsObj != null && getBoolOpt(optionsObj, "measureExecutionTime");

        if (recordLogs || recordExecutionTime) {
            final BasicProgressMonitor pm = new BasicProgressMonitor()
                    .withLogging(recordLogs)
                    .withExecutionTimeMeasurement(recordExecutionTime);
            ENGINE.layout(elkGraph, pm);
            setJsLogging(graphObj, collectLogsJs(pm, recordLogs, recordExecutionTime));
        } else {
            ENGINE.layout(elkGraph, NOOP_MONITOR);
            clearJsLogging(graphObj);
        }

        importer.transferLayout(elkGraph);
    }

    private static native boolean hasOwnKeys(JavaScriptObject obj) /*-{
        for (var k in obj) {
            if (Object.prototype.hasOwnProperty.call(obj, k)) {
                return true;
            }
        }
        return false;
    }-*/;

    private static native boolean getBoolOpt(JavaScriptObject obj, String key) /*-{
        return !!(obj && obj[key] === true);
    }-*/;

    private static native void clearJsLogging(JavaScriptObject graphObj) /*-{
        if ('logging' in graphObj) {
            delete graphObj.logging;
        }
    }-*/;

    private static native void setJsLogging(JavaScriptObject graphObj, JavaScriptObject logsObj) /*-{
        graphObj.logging = logsObj;
    }-*/;

    private static JavaScriptObject collectLogsJs(final IElkProgressMonitor currentPM,
                                                  final boolean recordLogs,
                                                  final boolean recordExecutionTime) {
        final JavaScriptObject logObject = createLogNode(currentPM.getTaskName());

        if (recordLogs) {
            List<String> logs = currentPM.getLogs();
            if (logs != null && !logs.isEmpty()) {
                JsArrayString jsLogs = createStringArray();
                for (int i = 0, n = logs.size(); i < n; i++) {
                    jsLogs.push(logs.get(i));
                }
                setLogsArray(logObject, jsLogs);
            }
        }

        if (recordExecutionTime) {
            setExecTime(logObject, currentPM.getExecutionTime());
        }

        List<IElkProgressMonitor> subMonitors = currentPM.getSubMonitors();
        if (subMonitors != null && !subMonitors.isEmpty()) {
            JsArray<JavaScriptObject> children = createObjArray();
            for (int i = 0, n = subMonitors.size(); i < n; i++) {
                children.push(collectLogsJs(subMonitors.get(i), recordLogs, recordExecutionTime));
            }
            setChildrenArray(logObject, children);
        }

        return logObject;
    }

    private static native JavaScriptObject createLogNode(String name) /*-{
        return { name: name };
    }-*/;

    private static native JsArrayString createStringArray() /*-{
        return [];
    }-*/;

    private static native JsArray<JavaScriptObject> createObjArray() /*-{
        return [];
    }-*/;

    private static native void setLogsArray(JavaScriptObject obj, JsArrayString logs) /*-{
        obj.logs = logs;
    }-*/;

    private static native void setExecTime(JavaScriptObject obj, double t) /*-{
        obj.executionTime = t;
    }-*/;

    private static native void setChildrenArray(JavaScriptObject obj, JsArray<JavaScriptObject> children) /*-{
        obj.children = children;
    }-*/;

    public static JavaScriptObject getLayoutAlgorithms() {
        return getLayoutData(SERVICE.getAlgorithmData());
    }

    public static JavaScriptObject getLayoutCategories() {
        return getLayoutData(SERVICE.getCategoryData());
    }

    public static JavaScriptObject getLayoutOptions() {
        return getLayoutData(SERVICE.getOptionData());
    }

    public static JavaScriptObject getLayoutData(final Collection<? extends ILayoutMetaData> data) {
        JSONArray arr = new JSONArray();
        for (ILayoutMetaData ld : data) {
            JSONObject json = JsonMetaDataConverter.toJson(ld);
            arr.set(arr.size(), json);
        }
        return arr.getJavaScriptObject();
    }

    private static LayoutConfigurator optsToCfgFast(final JavaScriptObject opts) {
        final LayoutConfigurator lc = new LayoutConfigurator();
        lc.addFilter(LayoutConfigurator.NO_OVERWRITE);
        final boolean anyConfigured = populateConfigurator(opts, lc);
        return anyConfigured ? lc : null;
    }

    private static native boolean populateConfigurator(JavaScriptObject opts, LayoutConfigurator lc) /*-{
        var any = false;
        for (var k in opts) {
            if (Object.prototype.hasOwnProperty.call(opts, k)) {
                var v = opts[k];
                if (v !== null && v !== undefined) {
                    var serialized = (typeof v === 'string') ? v : ('' + v);
                    if (@org.eclipse.elk.js.ElkJs::configureSingleOption(*)(lc, k, serialized)) {
                        any = true;
                    }
                }
            }
        }
        return any;
    }-*/;

    private static boolean configureSingleOption(final LayoutConfigurator lc,
                                                 final String key,
                                                 final String serialized) {
        final LayoutOptionData option = FastJsonImporter.resolveOptionData(key);
        if (option == null) {
            return false;
        }
        final Object value = FastJsonImporter.parseOptionStringCached(option, serialized);
        if (value == null) {
            return false;
        }
        final Set<LayoutOptionData.Target> targets = option.getTargets();
        boolean configured = false;
        if (targets.contains(LayoutOptionData.Target.NODES)
                || targets.contains(LayoutOptionData.Target.PARENTS)) {
            lc.configure(ElkNode.class).setProperty(option, value);
            configured = true;
        }
        if (targets.contains(LayoutOptionData.Target.EDGES)) {
            lc.configure(ElkEdge.class).setProperty(option, value);
            configured = true;
        }
        if (targets.contains(LayoutOptionData.Target.PORTS)) {
            lc.configure(ElkPort.class).setProperty(option, value);
            configured = true;
        }
        if (targets.contains(LayoutOptionData.Target.LABELS)) {
            lc.configure(ElkLabel.class).setProperty(option, value);
            configured = true;
        }
        return configured;
    }
}
