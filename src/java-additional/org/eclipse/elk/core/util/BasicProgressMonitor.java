/*******************************************************************************
 * Copyright (c) 2009, 2019 Kiel University and others.
 * 
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0.
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License v. 2.0 are satisfied: GPL-3.0 which is available at
 * https://www.gnu.org/licenses/gpl-3.0-standalone.html.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-3.0-or-later
 *******************************************************************************/
package org.eclipse.elk.core.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.eclipse.elk.graph.ElkNode;
import org.eclipse.emf.ecore.util.EcoreUtil;

/**
 * High-resolution JavaScript-optimized BasicProgressMonitor for elkjs.
 * - Uses performance.now() directly as double (sub-microsecond precision in seconds,
 *   fixing the 1,000x millisecond scaling bug and avoiding emulated 64-bit long math).
 * - Lazily allocates child sub-monitor lists.
 */
public class BasicProgressMonitor implements IElkProgressMonitor {

    public static final String ROOT_DEBUG_FOLDER_NAME = "logs";
    private static final int INFINITE_HIERARCHY_LEVELS = -1;

    private BasicProgressMonitor parentMonitor;
    private List<IElkProgressMonitor> children;
    private int maxLevels = INFINITE_HIERARCHY_LEVELS;

    private String taskName;
    private boolean closed = false;
    private float totalWork;
    private float completedWork = 0.0f;
    private float currentChildWork = -1;

    private boolean recordLogs = false;
    private boolean persistLogs = false;
    private List<String> logMessages = null;
    private List<LoggedGraph> logGraphs = null;

    private boolean recordExecutionTime = false;
    private double startTimeMs;
    private double totalTime;

    public BasicProgressMonitor() {
    }

    @Deprecated
    public BasicProgressMonitor(final int themaxLevels) {
        withMaxHierarchyLevels(themaxLevels);
    }

    private static native double nowMs() /*-{
        if (typeof performance !== 'undefined' && typeof performance.now === 'function') {
            return performance.now();
        }
        return Date.now();
    }-*/;

    public BasicProgressMonitor withMaxHierarchyLevels(final int levels) {
        this.maxLevels = levels < 0 ? INFINITE_HIERARCHY_LEVELS : levels;
        return this;
    }

    public BasicProgressMonitor withLogging(final boolean enabled) {
        recordLogs = enabled;
        if (recordLogs) {
            logMessages = new ArrayList<String>();
            logGraphs = new ArrayList<LoggedGraph>();
        } else {
            logMessages = null;
            logGraphs = null;
        }
        return this;
    }

    public BasicProgressMonitor withLogPersistence(final boolean enabled) {
        persistLogs = enabled;
        return this;
    }

    public BasicProgressMonitor withExecutionTimeMeasurement(final boolean enabled) {
        recordExecutionTime = enabled;
        return this;
    }

    @Override
    public final boolean begin(final String name, final float thetotalWork) {
        if (closed) {
            throw new IllegalStateException("The task is already done.");
        } else if (this.taskName != null) {
            return false;
        } else {
            if (name == null) {
                throw new NullPointerException();
            }
            this.taskName = name;
            this.totalWork = thetotalWork;
            doBegin(name, thetotalWork, parentMonitor == null, maxLevels);
            if (recordExecutionTime) {
                startTimeMs = nowMs();
            }
            return true;
        }
    }

    protected void doBegin(final String name, final float newTotalWork,
            final boolean topInstance, final int maxHierarchyLevels) {
    }

    @Override
    public final void worked(final float work) {
        if (work > 0 && !closed) {
            internalWorked(work);
        }
    }

    private void internalWorked(final float work) {
        if (totalWork > 0 && completedWork < totalWork) {
            completedWork += work;
            doWorked(completedWork, totalWork, parentMonitor == null);
            if (parentMonitor != null && parentMonitor.currentChildWork > 0 && maxLevels != 0) {
                parentMonitor.internalWorked(work / totalWork * parentMonitor.currentChildWork);
            }
        }
    }

    protected void doWorked(final float thecompletedWork, final float thetotalWork,
            final boolean topInstance) {
    }

    @Override
    public final void done() {
        if (taskName == null) {
            throw new IllegalStateException("The task has not begun yet.");
        }
        if (!closed) {
            if (recordExecutionTime) {
                totalTime = (nowMs() - startTimeMs) * 1.0e-3;
            }
            if (completedWork < totalWork) {
                internalWorked(totalWork - completedWork);
            }
            doDone(parentMonitor == null, maxLevels);
            closed = true;
        }
    }

    protected void doDone(final boolean topInstance, final int maxHierarchyLevels) {
    }

    @Override
    public boolean isRunning() {
        return taskName != null && !closed;
    }

    @Override
    public boolean isCanceled() {
        return false;
    }

    @Override
    public String getTaskName() {
        return taskName;
    }

    @Override
    public final IElkProgressMonitor subTask(final float work) {
        if (!closed) {
            BasicProgressMonitor subMonitor = doSubTask(work, maxLevels);
            if (children == null) {
                children = new ArrayList<IElkProgressMonitor>(4);
            }
            children.add(subMonitor);
            subMonitor.parentMonitor = this;
            currentChildWork = work;
            return subMonitor;
        } else {
            return null;
        }
    }

    protected BasicProgressMonitor doSubTask(final float work, final int maxHierarchyLevels) {
        int newMaxHierarchyLevels = maxHierarchyLevels > 0 ? maxHierarchyLevels - 1 : maxHierarchyLevels;
        return new BasicProgressMonitor()
                .withMaxHierarchyLevels(newMaxHierarchyLevels)
                .withLogging(recordLogs)
                .withLogPersistence(persistLogs)
                .withExecutionTimeMeasurement(recordExecutionTime);
    }

    @Override
    public final List<IElkProgressMonitor> getSubMonitors() {
        if (children == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(children);
    }

    @Override
    public final IElkProgressMonitor getParentMonitor() {
        return parentMonitor;
    }

    @Override
    public boolean isLoggingEnabled() {
        return recordLogs;
    }

    @Override
    public boolean isLogPersistenceEnabled() {
        return persistLogs;
    }

    @Override
    public void log(final Object object) {
        if (recordLogs && object != null) {
            logMessages.add(object.toString());
        }
    }

    @Override
    public List<String> getLogs() {
        return logMessages == null ? null : Collections.unmodifiableList(logMessages);
    }

    @Override
    public void logGraph(final ElkNode graph, final String tag) {
        if (recordLogs && graph != null) {
            logGraph(EcoreUtil.copy(graph), tag, LoggedGraph.Type.ELK);
        }
    }

    @Override
    public void logGraph(final Object object, final String tag, final LoggedGraph.Type graphType) {
        if (recordLogs && object != null && graphType != null) {
            logGraphs.add(new LoggedGraph(object, tag, graphType));
        }
    }

    @Override
    public List<LoggedGraph> getLoggedGraphs() {
        return logGraphs == null ? null : Collections.unmodifiableList(logGraphs);
    }

    @Override
    public boolean isExecutionTimeMeasured() {
        return recordExecutionTime;
    }

    @Override
    public final double getExecutionTime() {
        return totalTime;
    }
}
