/*******************************************************************************
 * Copyright (c) 2009, 2017 Kiel University and others.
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
package org.eclipse.elk.graph.properties;

import java.io.Serializable;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import com.google.gwt.core.client.JavaScriptObject;

/**
 * High-performance JavaScript-backed implementation of {@link IPropertyHolder}.
 * Uses a null-prototype JS dictionary keyed directly by property ID string,
 * eliminating GWT java.util.HashMap bucket chains, SimpleEntry allocations,
 * String.hashCode() recomputation, and empty-map allocations on getProperty().
 */
public class MapPropertyHolder implements IPropertyHolder, Serializable {

    private static final long serialVersionUID = 4507851447415709893L;

    /** Native JS Object.create(null): propertyId -> value */
    private JavaScriptObject jsValues;
    /** Native JS Object.create(null): propertyId -> IProperty<?> */
    private JavaScriptObject jsKeys;
    /** Count of stored entries */
    private int count;
    /** Lazy java.util.Map view for getAllProperties() */
    private transient Map<IProperty<?>, Object> mapView;

    private static native JavaScriptObject createJsMap() /*-{
        return Object.create(null);
    }-*/;

    private static native Object jsGet(JavaScriptObject map, String id) /*-{
        var v = map[id];
        return v === undefined ? null : v;
    }-*/;

    private static native boolean jsHas(JavaScriptObject map, String id) /*-{
        return id in map;
    }-*/;

    private static native int jsPut(JavaScriptObject keys, JavaScriptObject vals,
            String id, IProperty<?> prop, Object val) /*-{
        var added = (id in vals) ? 0 : 1;
        keys[id] = prop;
        vals[id] = val;
        return added;
    }-*/;

    private static native Object jsRemove(JavaScriptObject keys, JavaScriptObject vals, String id) /*-{
        if (id in vals) {
            var old = vals[id];
            delete keys[id];
            delete vals[id];
            return old;
        }
        return null;
    }-*/;

    private native void jsCopyFrom(JavaScriptObject srcKeys, JavaScriptObject srcVals) /*-{
        var dstKeys = this.@org.eclipse.elk.graph.properties.MapPropertyHolder::jsKeys;
        var dstVals = this.@org.eclipse.elk.graph.properties.MapPropertyHolder::jsValues;
        var added = 0;
        for (var k in srcVals) {
            if (!(k in dstVals)) {
                added++;
            }
            dstKeys[k] = srcKeys[k];
            dstVals[k] = srcVals[k];
        }
        this.@org.eclipse.elk.graph.properties.MapPropertyHolder::count += added;
    }-*/;

    private static native void jsCollectEntries(JavaScriptObject keys, JavaScriptObject vals,
            ArrayList<Map.Entry<IProperty<?>, Object>> list) /*-{
        for (var k in vals) {
            @org.eclipse.elk.graph.properties.MapPropertyHolder::addEntry(*)(list, keys[k], vals[k]);
        }
    }-*/;

    private static void addEntry(final ArrayList<Map.Entry<IProperty<?>, Object>> list,
            final IProperty<?> key, final Object val) {
        list.add(new AbstractMap.SimpleImmutableEntry<IProperty<?>, Object>(key, val));
    }

    @Override
    public <T> MapPropertyHolder setProperty(final IProperty<? super T> property, final T value) {
        if (property == null) {
            return this;
        }
        final String id = property.getId();
        if (value == null) {
            if (jsValues != null && jsHas(jsValues, id)) {
                jsRemove(jsKeys, jsValues, id);
                count--;
            }
        } else {
            if (jsValues == null) {
                jsValues = createJsMap();
                jsKeys = createJsMap();
            }
            count += jsPut(jsKeys, jsValues, id, property, value);
        }
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getProperty(final IProperty<T> property) {
        if (jsValues != null) {
            Object value = jsGet(jsValues, property.getId());
            if (value != null) {
                if (value instanceof IPropertyValueProxy) {
                    value = ((IPropertyValueProxy) value).resolveValue(property);
                    if (value != null) {
                        jsPut(jsKeys, jsValues, property.getId(), property, value);
                        return (T) value;
                    }
                } else {
                    return (T) value;
                }
            }
        }

        T defaultValue = property.getDefault();
        if (property instanceof Property<?>) {
            if (((Property<T>) property).isCloneableDefault() && defaultValue != null) {
                setProperty(property, defaultValue);
            }
        } else if (defaultValue instanceof Cloneable) {
            setProperty(property, defaultValue);
        }
        return defaultValue;
    }

    @Override
    public boolean hasProperty(final IProperty<?> property) {
        return jsValues != null && property != null && jsHas(jsValues, property.getId());
    }

    @Override
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public MapPropertyHolder copyProperties(final IPropertyHolder other) {
        if (other == null) {
            return this;
        }
        if (other instanceof MapPropertyHolder) {
            MapPropertyHolder otherHolder = (MapPropertyHolder) other;
            if (otherHolder.count > 0) {
                if (this.jsValues == null) {
                    this.jsValues = createJsMap();
                    this.jsKeys = createJsMap();
                }
                jsCopyFrom(otherHolder.jsKeys, otherHolder.jsValues);
            }
            return this;
        }

        final Map<IProperty<?>, Object> otherMap = other.getAllProperties();
        if (!otherMap.isEmpty()) {
            if (this.jsValues == null) {
                this.jsValues = createJsMap();
                this.jsKeys = createJsMap();
            }
            for (Map.Entry<IProperty<?>, Object> entry : otherMap.entrySet()) {
                IProperty prop = entry.getKey();
                Object val = entry.getValue();
                if (prop != null && val != null) {
                    count += jsPut(jsKeys, jsValues, prop.getId(), prop, val);
                }
            }
        }
        return this;
    }

    @Override
    public Map<IProperty<?>, Object> getAllProperties() {
        if (count == 0 && mapView == null) {
            return Collections.emptyMap();
        }
        if (mapView == null) {
            mapView = new JsBackedMapView();
        }
        return mapView;
    }

    private final class JsBackedMapView extends AbstractMap<IProperty<?>, Object> {
        @Override
        public int size() {
            return count;
        }

        @Override
        public boolean isEmpty() {
            return count == 0;
        }

        @Override
        public boolean containsKey(final Object key) {
            if (jsValues == null || !(key instanceof IProperty<?>)) {
                return false;
            }
            return jsHas(jsValues, ((IProperty<?>) key).getId());
        }

        @Override
        public Object get(final Object key) {
            if (jsValues == null || !(key instanceof IProperty<?>)) {
                return null;
            }
            return jsGet(jsValues, ((IProperty<?>) key).getId());
        }

        @Override
        public Object put(final IProperty<?> key, final Object value) {
            if (key == null) {
                return null;
            }
            String id = key.getId();
            Object old = jsValues != null ? jsGet(jsValues, id) : null;
            if (value == null) {
                if (jsValues != null && jsHas(jsValues, id)) {
                    jsRemove(jsKeys, jsValues, id);
                    count--;
                }
            } else {
                if (jsValues == null) {
                    jsValues = createJsMap();
                    jsKeys = createJsMap();
                }
                count += jsPut(jsKeys, jsValues, id, key, value);
            }
            return old;
        }

        @Override
        public Object remove(final Object key) {
            if (jsValues == null || !(key instanceof IProperty<?>)) {
                return null;
            }
            String id = ((IProperty<?>) key).getId();
            if (jsHas(jsValues, id)) {
                Object old = jsRemove(jsKeys, jsValues, id);
                count--;
                return old;
            }
            return null;
        }

        @Override
        public void clear() {
            jsValues = null;
            jsKeys = null;
            count = 0;
        }

        @Override
        public Set<Map.Entry<IProperty<?>, Object>> entrySet() {
            return new AbstractSet<Map.Entry<IProperty<?>, Object>>() {
                @Override
                public Iterator<Map.Entry<IProperty<?>, Object>> iterator() {
                    if (count == 0 || jsValues == null) {
                        return Collections.<Map.Entry<IProperty<?>, Object>>emptyList().iterator();
                    }
                    ArrayList<Map.Entry<IProperty<?>, Object>> list =
                            new ArrayList<Map.Entry<IProperty<?>, Object>>(count);
                    jsCollectEntries(jsKeys, jsValues, list);
                    return list.iterator();
                }

                @Override
                public int size() {
                    return count;
                }
            };
        }
    }
}
