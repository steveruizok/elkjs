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

import java.util.ArrayList;
import java.util.List;

import com.google.gwt.core.client.JavaScriptObject;
import com.google.gwt.core.client.JsArray;

import org.eclipse.elk.core.data.LayoutMetaDataService;
import org.eclipse.elk.core.data.LayoutOptionData;
import org.eclipse.elk.core.math.KVector;
import org.eclipse.elk.core.math.KVectorChain;
import org.eclipse.elk.core.options.CoreOptions;
import org.eclipse.elk.core.options.EdgeCoords;
import org.eclipse.elk.core.options.ShapeCoords;
import org.eclipse.elk.core.util.IndividualSpacings;
import org.eclipse.elk.graph.ElkBendPoint;
import org.eclipse.elk.graph.ElkConnectableShape;
import org.eclipse.elk.graph.ElkEdge;
import org.eclipse.elk.graph.ElkEdgeSection;
import org.eclipse.elk.graph.ElkGraphElement;
import org.eclipse.elk.graph.ElkLabel;
import org.eclipse.elk.graph.ElkNode;
import org.eclipse.elk.graph.ElkPort;
import org.eclipse.elk.graph.ElkShape;
import org.eclipse.elk.graph.json.JsonImportException;
import org.eclipse.elk.graph.properties.IPropertyHolder;
import org.eclipse.elk.graph.util.ElkGraphUtil;
import org.eclipse.emf.common.util.EList;

/**
 * Zero-wrapper JSNI JSON <-> ElkGraph importer & layout transferrer.
 *
 * Eliminates:
 * - All 14 per-layout Guava HashBiMap / HashMap allocations in JsonImporter.xtend
 * - All GWT JSONObject / JSONArray / JSONNumber / JSONString wrapper allocations
 * - Repeated LayoutMetaDataService suffix scans & repeated string parsing of immutable options
 * - Two full EMF TreeIterator walks during transferLayout
 */
public final class FastJsonImporter {

    private static JavaScriptObject optionLookupCache = createNullMap();
    private static JavaScriptObject immutableValCache = createNullMap();

    /** Clear option lookup caches whenever new layout algorithms/providers are registered. */
    public static void invalidateOptionCaches() {
        optionLookupCache = createNullMap();
        immutableValCache = createNullMap();
    }

    /** Per-import JS lookup tables (keyed by 's:<str>' or 'n:<int>'). */
    private final JavaScriptObject nodeById = createNullMap();
    private final JavaScriptObject portById = createNullMap();
    private final JavaScriptObject sectionById = createNullMap();

    /** List of all created ElkElements so temporary JS back-references can be cleaned if needed. */
    private static native JavaScriptObject createNullMap() /*-{
        return Object.create(null);
    }-*/;

    private static native void jsMapPut(JavaScriptObject map, String key, Object val) /*-{
        map[key] = val;
    }-*/;

    private static native Object jsMapGet(JavaScriptObject map, String key) /*-{
        var v = map[key];
        return v === undefined ? null : v;
    }-*/;

    private static native boolean jsMapHas(JavaScriptObject map, String key) /*-{
        return key in map;
    }-*/;

    private static native void attachJs(Object elkObj, JavaScriptObject jsObj, Object rawId) /*-{
        elkObj.$js = jsObj;
        if (rawId !== undefined) {
            elkObj.$rawId = rawId;
        }
    }-*/;

    private static native void attachEdgeMeta(ElkEdge edge, JavaScriptObject jsObj,
            Object rawId, ElkNode origParent) /*-{
        edge.$js = jsObj;
        edge.$rawId = rawId;
        edge.$origParent = origParent;
    }-*/;

    private static native JavaScriptObject getAttachedJs(Object elkObj) /*-{
        return elkObj.$js || null;
    }-*/;

    private static native Object getAttachedRawId(Object elkObj) /*-{
        return elkObj.$rawId;
    }-*/;

    private static native ElkNode getAttachedOrigParent(ElkEdge edge) /*-{
        return edge.$origParent || null;
    }-*/;

    private static native void setGlobalAndModes(Object elkObj, double gx, double gy,
            ShapeCoords scm, EdgeCoords ecm) /*-{
        elkObj.$gx = gx;
        elkObj.$gy = gy;
        elkObj.$scm = scm;
        elkObj.$ecm = ecm;
    }-*/;

    private static native double getGx(Object elkObj) /*-{
        return elkObj.$gx || 0.0;
    }-*/;

    private static native double getGy(Object elkObj) /*-{
        return elkObj.$gy || 0.0;
    }-*/;

    private static native ShapeCoords getScm(Object elkObj) /*-{
        return elkObj.$scm || null;
    }-*/;

    private static native EdgeCoords getEcm(Object elkObj) /*-{
        return elkObj.$ecm || null;
    }-*/;

    // -------------------------------------------------------------------------
    // JS ID validation & property extraction
    // -------------------------------------------------------------------------

    private static String validateAndKeyId(final JavaScriptObject obj) {
        int status = checkIdStatus(obj);
        if (status == 1) {
            return "s:" + getIdAsStringFast(obj);
        } else if (status == 2) {
            return "n:" + getIdAsStringFast(obj);
        } else if (status == 0) {
            throw new JsonImportException("Every element must have an id.");
        } else {
            throw new JsonImportException("Id must be a string or an integer: '" + getIdDebugString(obj) + "'.");
        }
    }

    private static String validateValueKeyId(final JavaScriptObject arr, final int idx) {
        int status = checkArrIdStatus(arr, idx);
        if (status == 1) {
            return "s:" + getArrIdAsStringFast(arr, idx);
        } else if (status == 2) {
            return "n:" + getArrIdAsStringFast(arr, idx);
        } else {
            throw new JsonImportException("Id must be a string or an integer: '" + getArrIdDebugString(arr, idx) + "'.");
        }
    }

    private static String validatePropKeyId(final JavaScriptObject obj, final String prop, final boolean optional) {
        int status = checkPropIdStatus(obj, prop);
        if (status == 0) {
            if (optional) {
                return null;
            }
            throw new JsonImportException("Id must be a string or an integer: 'undefined'.");
        } else if (status == 1) {
            return "s:" + getPropAsStringFast(obj, prop);
        } else if (status == 2) {
            return "n:" + getPropAsStringFast(obj, prop);
        } else {
            throw new JsonImportException("Id must be a string or an integer: '" + getPropDebugString(obj, prop) + "'.");
        }
    }

    /**
     * Returns:
     *  0 = missing ('id' not in obj or undefined)
     *  1 = valid string
     *  2 = valid integer number
     * -1 = invalid type (float, boolean, null, object, array)
     */
    private static native int checkIdStatus(JavaScriptObject obj) /*-{
        if (!obj || typeof obj !== 'object' || !('id' in obj) || obj.id === undefined) return 0;
        var id = obj.id;
        if (typeof id === 'string') return 1;
        if (typeof id === 'number' && isFinite(id) && (id % 1 === 0)) return 2;
        return -1;
    }-*/;

    private static native String getIdAsStringFast(JavaScriptObject obj) /*-{
        return '' + obj.id;
    }-*/;

    private static native Object getRawId(JavaScriptObject obj) /*-{
        return obj.id;
    }-*/;

    private static native String getIdDebugString(JavaScriptObject obj) /*-{
        try {
            return JSON.stringify(obj.id);
        } catch (e) {
            return '' + obj.id;
        }
    }-*/;

    private static native int checkArrIdStatus(JavaScriptObject arr, int idx) /*-{
        var id = arr[idx];
        if (typeof id === 'string') return 1;
        if (typeof id === 'number' && isFinite(id) && (id % 1 === 0)) return 2;
        return -1;
    }-*/;

    private static native String getArrIdAsStringFast(JavaScriptObject arr, int idx) /*-{
        return '' + arr[idx];
    }-*/;

    private static native String getArrIdDebugString(JavaScriptObject arr, int idx) /*-{
        try {
            return JSON.stringify(arr[idx]);
        } catch (e) {
            return '' + arr[idx];
        }
    }-*/;

    private static native int checkPropIdStatus(JavaScriptObject obj, String prop) /*-{
        if (!(prop in obj) || obj[prop] === undefined || obj[prop] === null) return 0;
        var id = obj[prop];
        if (typeof id === 'string') return 1;
        if (typeof id === 'number' && isFinite(id) && (id % 1 === 0)) return 2;
        return -1;
    }-*/;

    private static native String getPropAsStringFast(JavaScriptObject obj, String prop) /*-{
        return '' + obj[prop];
    }-*/;

    private static native String getPropDebugString(JavaScriptObject obj, String prop) /*-{
        try {
            return JSON.stringify(obj[prop]);
        } catch (e) {
            return '' + obj[prop];
        }
    }-*/;

    private static native String optStringProp(JavaScriptObject obj, String prop) /*-{
        if (!obj || !(prop in obj)) return null;
        var v = obj[prop];
        if (v === null || v === undefined) return null;
        var t = typeof v;
        if (t === 'string') return v;
        if (t === 'number' || t === 'boolean') return '' + v;
        return null;
    }-*/;

    private static native JavaScriptObject optArrayProp(JavaScriptObject obj, String prop) /*-{
        if (!obj) return null;
        var v = obj[prop];
        return Array.isArray(v) ? v : null;
    }-*/;

    private static native JavaScriptObject optObjectProp(JavaScriptObject obj, String prop) /*-{
        if (!obj) return null;
        var v = obj[prop];
        return (v !== null && typeof v === 'object' && !Array.isArray(v)) ? v : null;
    }-*/;

    private static native int arrLength(JavaScriptObject arr) /*-{
        return arr.length;
    }-*/;

    private static native JavaScriptObject arrGetObject(JavaScriptObject arr, int i) /*-{
        var v = arr[i];
        return (v !== null && typeof v === 'object' && !Array.isArray(v)) ? v : null;
    }-*/;

    private static native boolean hasExtendedEdgeEndpoints(JavaScriptObject edge) /*-{
        return ('sources' in edge) || ('targets' in edge);
    }-*/;

    private static native boolean hasPrimitiveEdgeLayout(JavaScriptObject edge) /*-{
        return ('sourcePoint' in edge) || ('targetPoint' in edge) || ('bendPoints' in edge);
    }-*/;

    // -------------------------------------------------------------------------
    // Main Transform: JS Graph -> ElkNode
    // -------------------------------------------------------------------------

    public ElkNode transform(final JavaScriptObject graphObj) {
        if (!isPlainJsObject(graphObj)) {
            throw new JsonImportException("Top-level graph must be an object.");
        }
        ElkNode root = transformNode(graphObj, null);
        transformEdgesRecursively(graphObj, root);
        return root;
    }

    private static native boolean isPlainJsObject(JavaScriptObject o) /*-{
        return o !== null && o !== undefined && typeof o === 'object' && !Array.isArray(o);
    }-*/;

    private ElkNode transformNode(final JavaScriptObject jsNode, final ElkNode parent) {
        final String idKey = validateAndKeyId(jsNode);
        final ElkNode node = ElkGraphUtil.createNode(parent);
        attachJs(node, jsNode, getRawId(jsNode));
        jsMapPut(nodeById, idKey, node);
        node.setIdentifier(getIdAsStringFast(jsNode));

        transformProperties(jsNode, node);
        transformIndividualSpacings(jsNode, node);
        readShapeLayout(jsNode, node);

        final JavaScriptObject ports = optArrayProp(jsNode, "ports");
        if (ports != null) {
            final int len = arrLength(ports);
            for (int i = 0; i < len; i++) {
                JavaScriptObject jsPort = arrGetObject(ports, i);
                if (jsPort != null) {
                    transformPort(jsPort, node);
                }
            }
        }

        transformLabels(jsNode, node);

        final JavaScriptObject children = optArrayProp(jsNode, "children");
        if (children != null) {
            final int len = arrLength(children);
            for (int i = 0; i < len; i++) {
                JavaScriptObject jsChild = arrGetObject(children, i);
                if (jsChild != null) {
                    transformNode(jsChild, node);
                }
            }
        }

        return node;
    }

    private void transformPort(final JavaScriptObject jsPort, final ElkNode parent) {
        final String idKey = validateAndKeyId(jsPort);
        final ElkPort port = ElkGraphUtil.createPort(parent);
        attachJs(port, jsPort, getRawId(jsPort));
        jsMapPut(portById, idKey, port);
        port.setIdentifier(getIdAsStringFast(jsPort));

        transformProperties(jsPort, port);
        readShapeLayout(jsPort, port);
        transformLabels(jsPort, port);
    }

    private void transformLabels(final JavaScriptObject jsElem, final ElkGraphElement parent) {
        final JavaScriptObject labels = optArrayProp(jsElem, "labels");
        if (labels == null) {
            return;
        }
        final int len = arrLength(labels);
        for (int i = 0; i < len; i++) {
            JavaScriptObject jsLabel = arrGetObject(labels, i);
            if (jsLabel != null) {
                String text = optStringProp(jsLabel, "text");
                ElkLabel label = ElkGraphUtil.createLabel(text, parent);
                attachJs(label, jsLabel, null);
                String labelId = optStringProp(jsLabel, "id");
                if (labelId != null) {
                    label.setIdentifier(labelId);
                }
                transformProperties(jsLabel, label);
                readShapeLayout(jsLabel, label);
            }
        }
    }

    private static native void readShapeLayout(JavaScriptObject jsObj, ElkShape shape) /*-{
        var x = jsObj.x;
        if (typeof x === 'number') {
            shape.@org.eclipse.elk.graph.ElkShape::setX(D)(isFinite(x) ? x : 0.0);
        }
        var y = jsObj.y;
        if (typeof y === 'number') {
            shape.@org.eclipse.elk.graph.ElkShape::setY(D)(isFinite(y) ? y : 0.0);
        }
        var w = jsObj.width;
        if (typeof w === 'number') {
            shape.@org.eclipse.elk.graph.ElkShape::setWidth(D)(isFinite(w) ? w : 0.0);
        }
        var h = jsObj.height;
        if (typeof h === 'number') {
            shape.@org.eclipse.elk.graph.ElkShape::setHeight(D)(isFinite(h) ? h : 0.0);
        }
    }-*/;

    // -------------------------------------------------------------------------
    // Options & IndividualSpacings with Lookup + Immutable Value Caching
    // -------------------------------------------------------------------------

    private void transformProperties(final JavaScriptObject jsObj, final IPropertyHolder holder) {
        JavaScriptObject opts = optObjectProp(jsObj, "layoutOptions");
        if (opts == null) {
            opts = optObjectProp(jsObj, "properties");
        }
        if (opts != null) {
            applyOptionsObject(opts, holder);
        }
    }

    private void transformIndividualSpacings(final JavaScriptObject jsObj, final IPropertyHolder holder) {
        final JavaScriptObject indiv = optObjectProp(jsObj, "individualSpacings");
        if (indiv != null) {
            IndividualSpacings spacings;
            if (!holder.hasProperty(CoreOptions.SPACING_INDIVIDUAL)) {
                spacings = new IndividualSpacings();
                holder.setProperty(CoreOptions.SPACING_INDIVIDUAL, spacings);
            } else {
                spacings = holder.getProperty(CoreOptions.SPACING_INDIVIDUAL);
            }
            applyOptionsObject(indiv, spacings);
        }
    }

    private static native void applyOptionsObject(JavaScriptObject opts, IPropertyHolder holder) /*-{
        for (var k in opts) {
            if (Object.prototype.hasOwnProperty.call(opts, k)) {
                var v = opts[k];
                if (v !== null && v !== undefined) {
                    var t = typeof v;
                    if (t === 'string') {
                        @org.eclipse.elk.js.FastJsonImporter::setStringOption(*)(holder, k, v);
                    } else if (t === 'number') {
                        @org.eclipse.elk.js.FastJsonImporter::setNumberOption(*)(holder, k, v);
                    } else if (t === 'boolean') {
                        @org.eclipse.elk.js.FastJsonImporter::setBooleanOption(*)(holder, k, v);
                    }
                }
            }
        }
    }-*/;

    public static LayoutOptionData resolveOptionData(final String key) {
        if (jsMapHas(optionLookupCache, key)) {
            return (LayoutOptionData) jsMapGet(optionLookupCache, key);
        }
        LayoutOptionData data = LayoutMetaDataService.getInstance().getOptionDataBySuffix(key);
        jsMapPut(optionLookupCache, key, data);
        return data;
    }

    public static Object parseOptionStringCached(final LayoutOptionData optionData, final String value) {
        final LayoutOptionData.Type type = optionData.getType();
        if (type == LayoutOptionData.Type.STRING) {
            return value.length() == 0 ? null : value;
        }
        if (type == LayoutOptionData.Type.ENUM
                || type == LayoutOptionData.Type.DOUBLE
                || type == LayoutOptionData.Type.INT
                || type == LayoutOptionData.Type.BOOLEAN) {
            final String cacheKey = optionData.getId() + "\0" + value;
            if (jsMapHas(immutableValCache, cacheKey)) {
                return jsMapGet(immutableValCache, cacheKey);
            }
            Object parsed = optionData.parseValue(value);
            jsMapPut(immutableValCache, cacheKey, parsed);
            return parsed;
        }
        return optionData.parseValue(value);
    }

    private static void setStringOption(final IPropertyHolder holder, final String key, final String value) {
        final LayoutOptionData optionData = resolveOptionData(key);
        if (optionData != null) {
            Object parsed = parseOptionStringCached(optionData, value);
            if (parsed != null) {
                holder.setProperty(optionData, parsed);
            }
        }
    }

    private static void setNumberOption(final IPropertyHolder holder, final String key, final double value) {
        final LayoutOptionData optionData = resolveOptionData(key);
        if (optionData != null) {
            Object parsed;
            LayoutOptionData.Type type = optionData.getType();
            if (type == LayoutOptionData.Type.DOUBLE) {
                parsed = Double.valueOf(value);
            } else if (type == LayoutOptionData.Type.INT) {
                parsed = Integer.valueOf((int) value);
            } else {
                parsed = parseOptionStringCached(optionData, String.valueOf(value));
            }
            if (parsed != null) {
                holder.setProperty(optionData, parsed);
            }
        }
    }

    private static void setBooleanOption(final IPropertyHolder holder, final String key, final boolean value) {
        final LayoutOptionData optionData = resolveOptionData(key);
        if (optionData != null) {
            Object parsed;
            if (optionData.getType() == LayoutOptionData.Type.BOOLEAN) {
                parsed = Boolean.valueOf(value);
            } else {
                parsed = parseOptionStringCached(optionData, String.valueOf(value));
            }
            if (parsed != null) {
                holder.setProperty(optionData, parsed);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Edges & EdgeSections
    // -------------------------------------------------------------------------

    private void transformEdgesRecursively(final JavaScriptObject jsNode, final ElkNode node) {
        final JavaScriptObject edges = optArrayProp(jsNode, "edges");
        if (edges != null) {
            final int len = arrLength(edges);
            for (int i = 0; i < len; i++) {
                JavaScriptObject jsEdge = arrGetObject(edges, i);
                if (jsEdge != null) {
                    ElkEdge elkEdge;
                    if (hasExtendedEdgeEndpoints(jsEdge)) {
                        elkEdge = transformExtendedEdge(jsEdge, node);
                    } else {
                        elkEdge = transformPrimitiveEdge(jsEdge, node);
                    }
                    ElkGraphUtil.updateContainment(elkEdge);
                }
            }
        }

        final JavaScriptObject jsChildren = optArrayProp(jsNode, "children");
        if (jsChildren != null) {
            final EList<ElkNode> elkChildren = node.getChildren();
            final int len = arrLength(jsChildren);
            int elkIdx = 0;
            for (int i = 0; i < len; i++) {
                JavaScriptObject jsChild = arrGetObject(jsChildren, i);
                if (jsChild != null) {
                    transformEdgesRecursively(jsChild, elkChildren.get(elkIdx++));
                }
            }
        }
    }

    private ElkEdge transformPrimitiveEdge(final JavaScriptObject jsEdge, final ElkNode parent) {
        validateAndKeyId(jsEdge);
        final String edgeIdStr = getIdAsStringFast(jsEdge);
        final ElkEdge edge = ElkGraphUtil.createEdge(parent);
        attachEdgeMeta(edge, jsEdge, getRawId(jsEdge), parent);
        edge.setIdentifier(edgeIdStr);

        final String srcKey = validatePropKeyId(jsEdge, "source", false);
        final ElkNode srcNode = (ElkNode) jsMapGet(nodeById, srcKey);
        if (srcNode == null) {
            throw new JsonImportException("An edge must have a source node (edge id: '" + edgeIdStr + "').");
        }
        final String srcPortKey = validatePropKeyId(jsEdge, "sourcePort", true);
        final ElkPort srcPort = srcPortKey != null ? (ElkPort) jsMapGet(portById, srcPortKey) : null;
        if (srcPort != null && srcPort.getParent() != srcNode) {
            throw new JsonImportException(
                    "The source port of an edge must be a port of the edge's source node (edge id: '" + edgeIdStr + "').");
        }
        edge.getSources().add(srcPort != null ? srcPort : srcNode);

        final String tgtKey = validatePropKeyId(jsEdge, "target", false);
        final ElkNode tgtNode = (ElkNode) jsMapGet(nodeById, tgtKey);
        if (tgtNode == null) {
            throw new JsonImportException("An edge must have a target node (edge id: '" + edgeIdStr + "').");
        }
        final String tgtPortKey = validatePropKeyId(jsEdge, "targetPort", true);
        final ElkPort tgtPort = tgtPortKey != null ? (ElkPort) jsMapGet(portById, tgtPortKey) : null;
        if (tgtPort != null && tgtPort.getParent() != tgtNode) {
            throw new JsonImportException(
                    "The target port of an edge must be a port of the edge's target node (edge id: '" + edgeIdStr + "').");
        }
        edge.getTargets().add(tgtPort != null ? tgtPort : tgtNode);

        transformProperties(jsEdge, edge);
        if (hasPrimitiveEdgeLayout(jsEdge)) {
            final ElkEdgeSection section = ElkGraphUtil.createEdgeSection(edge);
            readPrimitiveEdgeSection(jsEdge, section);
        }
        transformLabels(jsEdge, edge);
        return edge;
    }

    private static native void readPrimitiveEdgeSection(JavaScriptObject jsEdge, ElkEdgeSection section) /*-{
        var sp = jsEdge.sourcePoint;
        if (sp && typeof sp === 'object') {
            if (typeof sp.x === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setStartX(D)(sp.x);
            if (typeof sp.y === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setStartY(D)(sp.y);
        }
        var tp = jsEdge.targetPoint;
        if (tp && typeof tp === 'object') {
            if (typeof tp.x === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setEndX(D)(tp.x);
            if (typeof tp.y === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setEndY(D)(tp.y);
        }
        var bps = jsEdge.bendPoints;
        if (Array.isArray(bps)) {
            for (var i = 0; i < bps.length; i++) {
                var bp = bps[i];
                if (bp && typeof bp === 'object') {
                    var bx = typeof bp.x === 'number' ? bp.x : 0.0;
                    var by = typeof bp.y === 'number' ? bp.y : 0.0;
                    @org.eclipse.elk.graph.util.ElkGraphUtil::createBendPoint(Lorg/eclipse/elk/graph/ElkEdgeSection;DD)(section, bx, by);
                }
            }
        }
    }-*/;

    private ElkEdge transformExtendedEdge(final JavaScriptObject jsEdge, final ElkNode parent) {
        validateAndKeyId(jsEdge);
        final String edgeIdStr = getIdAsStringFast(jsEdge);
        final ElkEdge edge = ElkGraphUtil.createEdge(parent);
        attachEdgeMeta(edge, jsEdge, getRawId(jsEdge), parent);
        edge.setIdentifier(edgeIdStr);

        final JavaScriptObject sources = optArrayProp(jsEdge, "sources");
        if (sources != null) {
            final int len = arrLength(sources);
            for (int i = 0; i < len; i++) {
                edge.getSources().add(shapeByIdKey(validateValueKeyId(sources, i)));
            }
        }

        final JavaScriptObject targets = optArrayProp(jsEdge, "targets");
        if (targets != null) {
            final int len = arrLength(targets);
            for (int i = 0; i < len; i++) {
                edge.getTargets().add(shapeByIdKey(validateValueKeyId(targets, i)));
            }
        }

        if (edge.getSources().isEmpty() || edge.getTargets().isEmpty()) {
            throw new JsonImportException(
                    "An edge must have at least one source and one target (edge id: '" + edgeIdStr + "').");
        }

        transformProperties(jsEdge, edge);
        transformEdgeSections(jsEdge, edge, edgeIdStr);
        transformLabels(jsEdge, edge);
        return edge;
    }

    private ElkConnectableShape shapeByIdKey(final String idKey) {
        ElkNode node = (ElkNode) jsMapGet(nodeById, idKey);
        if (node != null) {
            return node;
        }
        ElkPort port = (ElkPort) jsMapGet(portById, idKey);
        if (port != null) {
            return port;
        }
        throw new JsonImportException("Referenced shape does not exist: " + idKey.substring(2));
    }

    private void transformEdgeSections(final JavaScriptObject jsEdge, final ElkEdge edge, final String edgeIdStr) {
        final JavaScriptObject sections = optArrayProp(jsEdge, "sections");
        if (sections == null) {
            return;
        }
        final int len = arrLength(sections);
        if (len == 0) {
            return;
        }

        List<ElkEdgeSection> createdSections = null;
        List<JavaScriptObject> incomingIdsList = null;
        List<JavaScriptObject> outgoingIdsList = null;

        for (int i = 0; i < len; i++) {
            JavaScriptObject jsSec = arrGetObject(sections, i);
            if (jsSec == null) {
                continue;
            }
            String secKey = validateAndKeyId(jsSec);
            ElkEdgeSection elkSection = ElkGraphUtil.createEdgeSection(edge);
            attachJs(elkSection, jsSec, getRawId(jsSec));
            jsMapPut(sectionById, secKey, elkSection);
            elkSection.setIdentifier(getIdAsStringFast(jsSec));

            if (!readSectionCoordinates(jsSec, elkSection)) {
                throw new JsonImportException("All edge sections need a start point and an end point.");
            }

            String incShapeStr = optStringProp(jsSec, "incomingShape");
            if (incShapeStr != null) {
                String key = checkPropIdStatus(jsSec, "incomingShape") == 2 ? "n:" + incShapeStr : "s:" + incShapeStr;
                elkSection.setIncomingShape(shapeByIdKey(key));
            }
            String outShapeStr = optStringProp(jsSec, "outgoingShape");
            if (outShapeStr != null) {
                String key = checkPropIdStatus(jsSec, "outgoingShape") == 2 ? "n:" + outShapeStr : "s:" + outShapeStr;
                elkSection.setOutgoingShape(shapeByIdKey(key));
            }

            JavaScriptObject incSecs = optArrayProp(jsSec, "incomingSections");
            JavaScriptObject outSecs = optArrayProp(jsSec, "outgoingSections");
            if (incSecs != null || outSecs != null) {
                if (createdSections == null) {
                    createdSections = new ArrayList<ElkEdgeSection>(len);
                    incomingIdsList = new ArrayList<JavaScriptObject>(len);
                    outgoingIdsList = new ArrayList<JavaScriptObject>(len);
                }
                createdSections.add(elkSection);
                incomingIdsList.add(incSecs);
                outgoingIdsList.add(outSecs);
            }
        }

        if (createdSections != null) {
            for (int i = 0; i < createdSections.size(); i++) {
                ElkEdgeSection sec = createdSections.get(i);
                JavaScriptObject incSecs = incomingIdsList.get(i);
                if (incSecs != null) {
                    int n = arrLength(incSecs);
                    for (int j = 0; j < n; j++) {
                        String refKey = validateValueKeyId(incSecs, j);
                        ElkEdgeSection ref = (ElkEdgeSection) jsMapGet(sectionById, refKey);
                        if (ref == null) {
                            throw new JsonImportException("Referenced edge section does not exist: "
                                    + refKey.substring(2) + " (edge id: '" + edgeIdStr + "').");
                        }
                        sec.getIncomingSections().add(ref);
                    }
                }
                JavaScriptObject outSecs = outgoingIdsList.get(i);
                if (outSecs != null) {
                    int n = arrLength(outSecs);
                    for (int j = 0; j < n; j++) {
                        String refKey = validateValueKeyId(outSecs, j);
                        ElkEdgeSection ref = (ElkEdgeSection) jsMapGet(sectionById, refKey);
                        if (ref == null) {
                            throw new JsonImportException("Referenced edge section does not exist: "
                                    + refKey.substring(2) + " (edge id: '" + edgeIdStr + "').");
                        }
                        sec.getOutgoingSections().add(ref);
                    }
                }
            }
        }

        if (edge.isConnected() && !edge.isHyperedge() && edge.getSections().size() == 1) {
            ElkEdgeSection section = edge.getSections().get(0);
            if (section.getIncomingShape() == null && section.getOutgoingShape() == null) {
                section.setIncomingShape(edge.getSources().get(0));
                section.setOutgoingShape(edge.getTargets().get(0));
            }
        }
    }

    private static native boolean readSectionCoordinates(JavaScriptObject jsSec, ElkEdgeSection section) /*-{
        var sp = jsSec.startPoint;
        if (!sp || typeof sp !== 'object') return false;
        if (typeof sp.x === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setStartX(D)(sp.x);
        if (typeof sp.y === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setStartY(D)(sp.y);

        var ep = jsSec.endPoint;
        if (!ep || typeof ep !== 'object') return false;
        if (typeof ep.x === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setEndX(D)(ep.x);
        if (typeof ep.y === 'number') section.@org.eclipse.elk.graph.ElkEdgeSection::setEndY(D)(ep.y);

        var bps = jsSec.bendPoints;
        if (Array.isArray(bps)) {
            for (var i = 0; i < bps.length; i++) {
                var bp = bps[i];
                if (bp && typeof bp === 'object') {
                    var bx = typeof bp.x === 'number' ? bp.x : 0.0;
                    var by = typeof bp.y === 'number' ? bp.y : 0.0;
                    @org.eclipse.elk.graph.util.ElkGraphUtil::createBendPoint(Lorg/eclipse/elk/graph/ElkEdgeSection;DD)(section, bx, by);
                }
            }
        }
        return true;
    }-*/;

    // -------------------------------------------------------------------------
    // Transfer Layout Back to Input JS Object (Zero Wrapper Allocations)
    // -------------------------------------------------------------------------

    public void transferLayout(final ElkNode root) {
        transferNodesAndPorts(root, null, 0.0, 0.0, ShapeCoords.PARENT, EdgeCoords.CONTAINER);
        transferEdgesAndLabels(root);
    }

    private void transferNodesAndPorts(final ElkNode node, final ElkNode parent,
            final double parentGx, final double parentGy,
            final ShapeCoords parentScm, final EdgeCoords parentEcm) {

        ShapeCoords scm = node.hasProperty(CoreOptions.JSON_SHAPE_COORDS)
                ? node.getProperty(CoreOptions.JSON_SHAPE_COORDS) : ShapeCoords.INHERIT;
        if (scm == null || scm == ShapeCoords.INHERIT) {
            scm = parent != null ? parentScm : ShapeCoords.PARENT;
        }

        EdgeCoords ecm = node.hasProperty(CoreOptions.JSON_EDGE_COORDS)
                ? node.getProperty(CoreOptions.JSON_EDGE_COORDS) : EdgeCoords.INHERIT;
        if (ecm == null || ecm == EdgeCoords.INHERIT) {
            ecm = parent != null ? parentEcm : EdgeCoords.CONTAINER;
        }

        final double nx = node.getX();
        final double ny = node.getY();
        final double gx = nx + parentGx;
        final double gy = ny + parentGy;
        setGlobalAndModes(node, gx, gy, scm, ecm);

        final JavaScriptObject jsNode = getAttachedJs(node);
        if (jsNode != null) {
            final double outX = (parent != null && parentScm == ShapeCoords.ROOT) ? gx : nx;
            final double outY = (parent != null && parentScm == ShapeCoords.ROOT) ? gy : ny;
            writeShapeCoords(jsNode, outX, outY, node.getWidth(), node.getHeight());
        }

        final EList<ElkPort> ports = node.getPorts();
        final int portCount = ports.size();
        for (int i = 0; i < portCount; i++) {
            ElkPort port = ports.get(i);
            ShapeCoords pScm = port.hasProperty(CoreOptions.JSON_SHAPE_COORDS)
                    ? port.getProperty(CoreOptions.JSON_SHAPE_COORDS) : ShapeCoords.INHERIT;
            if (pScm == null || pScm == ShapeCoords.INHERIT) {
                pScm = scm;
            }
            final double px = port.getX();
            final double py = port.getY();
            final double pgx = px + gx;
            final double pgy = py + gy;
            setGlobalAndModes(port, pgx, pgy, pScm, ecm);

            JavaScriptObject jsPort = getAttachedJs(port);
            if (jsPort != null) {
                double outPx = (scm == ShapeCoords.ROOT) ? pgx : px;
                double outPy = (scm == ShapeCoords.ROOT) ? pgy : py;
                writeShapeCoords(jsPort, outPx, outPy, port.getWidth(), port.getHeight());
            }
        }

        final EList<ElkNode> children = node.getChildren();
        final int childCount = children.size();
        for (int i = 0; i < childCount; i++) {
            transferNodesAndPorts(children.get(i), node, gx, gy, scm, ecm);
        }
    }

    private void transferEdgesAndLabels(final ElkNode node) {
        final ShapeCoords nodeScm = getScm(node);
        final double nodeGx = getGx(node);
        final double nodeGy = getGy(node);

        // Node labels
        transferShapeLabels(node.getLabels(), nodeScm, nodeGx, nodeGy);

        // Port labels
        final EList<ElkPort> ports = node.getPorts();
        for (int i = 0, n = ports.size(); i < n; i++) {
            ElkPort port = ports.get(i);
            if (!port.getLabels().isEmpty()) {
                transferShapeLabels(port.getLabels(), getScm(port), getGx(port), getGy(port));
            }
        }

        // Contained edges & their labels
        final EList<ElkEdge> edges = node.getContainedEdges();
        for (int i = 0, n = edges.size(); i < n; i++) {
            transferSingleEdge(edges.get(i), node, nodeGx, nodeGy);
        }

        // Recurse into child nodes
        final EList<ElkNode> children = node.getChildren();
        for (int i = 0, n = children.size(); i < n; i++) {
            transferEdgesAndLabels(children.get(i));
        }
    }

    private void transferShapeLabels(final EList<ElkLabel> labels, final ShapeCoords parentScm,
            final double parentGx, final double parentGy) {
        final int n = labels.size();
        if (n == 0) {
            return;
        }
        final double dx = (parentScm == ShapeCoords.ROOT) ? parentGx : 0.0;
        final double dy = (parentScm == ShapeCoords.ROOT) ? parentGy : 0.0;
        for (int i = 0; i < n; i++) {
            ElkLabel label = labels.get(i);
            JavaScriptObject jsLabel = getAttachedJs(label);
            if (jsLabel != null) {
                writeShapeCoords(jsLabel, label.getX() + dx, label.getY() + dy,
                        label.getWidth(), label.getHeight());
            }
        }
    }

    private void transferSingleEdge(final ElkEdge edge, final ElkNode containingNode,
            final double containingGx, final double containingGy) {
        final JavaScriptObject jsEdge = getAttachedJs(edge);
        if (jsEdge == null) {
            return;
        }
        final ElkNode origParent = getAttachedOrigParent(edge);
        final EdgeCoords origParentEcm = origParent != null ? getEcm(origParent) : EdgeCoords.CONTAINER;

        double offX = 0.0;
        double offY = 0.0;
        if (origParentEcm == EdgeCoords.ROOT) {
            offX = containingGx;
            offY = containingGy;
        } else if (origParentEcm == EdgeCoords.PARENT && origParent != null) {
            offX = containingGx - getGx(origParent);
            offY = containingGy - getGy(origParent);
        }

        final EList<ElkEdgeSection> elkSections = edge.getSections();
        final int secCount = elkSections.size();
        if (secCount > 0) {
            final String edgeIdPrefix = edge.getIdentifier() + "_s";
            final JsArray<JavaScriptObject> jsSections = createJsArray();
            for (int i = 0; i < secCount; i++) {
                ElkEdgeSection elkSec = elkSections.get(i);
                JavaScriptObject jsSec = getAttachedJs(elkSec);
                if (jsSec == null) {
                    jsSec = createSectionJsObject(edgeIdPrefix + i);
                    attachJs(elkSec, jsSec, edgeIdPrefix + i);
                }

                writeSectionPoints(jsSec,
                        elkSec.getStartX() + offX, elkSec.getStartY() + offY,
                        elkSec.getEndX() + offX, elkSec.getEndY() + offY);

                final EList<ElkBendPoint> bps = elkSec.getBendPoints();
                final int bpCount = bps.size();
                if (bpCount > 0) {
                    JsArray<JavaScriptObject> jsBps = createJsArray();
                    for (int j = 0; j < bpCount; j++) {
                        ElkBendPoint bp = bps.get(j);
                        pushPoint(jsBps, bp.getX() + offX, bp.getY() + offY);
                    }
                    setJsProp(jsSec, "bendPoints", jsBps);
                } else {
                    deleteJsProp(jsSec, "bendPoints");
                }

                if (elkSec.getIncomingShape() != null) {
                    setJsRawProp(jsSec, "incomingShape", getAttachedRawId(elkSec.getIncomingShape()));
                }
                if (elkSec.getOutgoingShape() != null) {
                    setJsRawProp(jsSec, "outgoingShape", getAttachedRawId(elkSec.getOutgoingShape()));
                }
                if (!elkSec.getIncomingSections().isEmpty()) {
                    JsArray<JavaScriptObject> incArr = createJsArray();
                    for (ElkEdgeSection s : elkSec.getIncomingSections()) {
                        pushRaw(incArr, getAttachedRawId(s));
                    }
                    setJsProp(jsSec, "incomingSections", incArr);
                }
                if (!elkSec.getOutgoingSections().isEmpty()) {
                    JsArray<JavaScriptObject> outArr = createJsArray();
                    for (ElkEdgeSection s : elkSec.getOutgoingSections()) {
                        pushRaw(outArr, getAttachedRawId(s));
                    }
                    setJsProp(jsSec, "outgoingSections", outArr);
                }

                pushJsObj(jsSections, jsSec);
            }
            setJsProp(jsEdge, "sections", jsSections);
        }

        if (edge.hasProperty(CoreOptions.JUNCTION_POINTS)) {
            KVectorChain jps = edge.getProperty(CoreOptions.JUNCTION_POINTS);
            if (jps != null && !jps.isEmpty()) {
                JsArray<JavaScriptObject> jsJps = createJsArray();
                for (KVector jp : jps) {
                    pushPoint(jsJps, jp.x + offX, jp.y + offY);
                }
                setJsProp(jsEdge, "junctionPoints", jsJps);
            }
        }

        if (origParentEcm == EdgeCoords.CONTAINER) {
            setJsStringProp(jsEdge, "container", containingNode.getIdentifier());
        }

        // Edge labels
        final EList<ElkLabel> edgeLabels = edge.getLabels();
        for (int i = 0, n = edgeLabels.size(); i < n; i++) {
            ElkLabel label = edgeLabels.get(i);
            JavaScriptObject jsLabel = getAttachedJs(label);
            if (jsLabel != null) {
                writeShapeCoords(jsLabel, label.getX() + offX, label.getY() + offY,
                        label.getWidth(), label.getHeight());
            }
        }
    }

    private static native void writeShapeCoords(JavaScriptObject obj, double x, double y, double w, double h) /*-{
        obj.x = x;
        obj.y = y;
        obj.width = w;
        obj.height = h;
    }-*/;

    private static native JsArray<JavaScriptObject> createJsArray() /*-{
        return [];
    }-*/;

    private static native JavaScriptObject createSectionJsObject(String id) /*-{
        return { id: id };
    }-*/;

    private static native void writeSectionPoints(JavaScriptObject jsSec,
            double sx, double sy, double ex, double ey) /*-{
        jsSec.startPoint = { x: sx, y: sy };
        jsSec.endPoint = { x: ex, y: ey };
    }-*/;

    private static native void pushPoint(JsArray<JavaScriptObject> arr, double x, double y) /*-{
        arr.push({ x: x, y: y });
    }-*/;

    private static native void pushJsObj(JsArray<JavaScriptObject> arr, JavaScriptObject obj) /*-{
        arr.push(obj);
    }-*/;

    private static native void pushRaw(JsArray<JavaScriptObject> arr, Object val) /*-{
        arr.push(val);
    }-*/;

    private static native void setJsProp(JavaScriptObject obj, String key, Object val) /*-{
        obj[key] = val;
    }-*/;

    private static native void setJsRawProp(JavaScriptObject obj, String key, Object val) /*-{
        if (val !== undefined && val !== null) {
            obj[key] = val;
        }
    }-*/;

    private static native void setJsStringProp(JavaScriptObject obj, String key, String val) /*-{
        obj[key] = val;
    }-*/;

    private static native void deleteJsProp(JavaScriptObject obj, String key) /*-{
        if (key in obj) {
            delete obj[key];
        }
    }-*/;
}
