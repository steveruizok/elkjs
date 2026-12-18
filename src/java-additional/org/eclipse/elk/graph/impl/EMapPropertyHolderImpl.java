/**
 * Copyright (c) 2016 Kiel University and others.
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
 */
package org.eclipse.elk.graph.impl;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import com.google.gwt.core.client.JavaScriptObject;

import org.eclipse.elk.graph.EMapPropertyHolder;
import org.eclipse.elk.graph.ElkGraphPackage;
import org.eclipse.elk.graph.properties.IProperty;
import org.eclipse.elk.graph.properties.IPropertyHolder;
import org.eclipse.elk.graph.properties.IPropertyValueProxy;
import org.eclipse.elk.graph.properties.Property;
import org.eclipse.emf.common.notify.NotificationChain;
import org.eclipse.emf.common.util.EMap;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.impl.MinimalEObjectImpl;
import org.eclipse.emf.ecore.util.EcoreEMap;
import org.eclipse.emf.ecore.util.InternalEList;

/**
 * High-performance JS-backed EMapPropertyHolderImpl for elkjs.
 * Stores properties in a null-prototype JS dictionary by property ID and
 * lazily materializes the heavy EMF EcoreEMap only if getProperties() or
 * reflective EMF APIs (eGet/eSet) are explicitly invoked.
 */
public abstract class EMapPropertyHolderImpl extends MinimalEObjectImpl.Container implements EMapPropertyHolder {

    protected EMap<IProperty<?>, Object> properties;

    /** Fast JS maps used until EMF getProperties() is explicitly requested. */
    private JavaScriptObject jsValues;
    private JavaScriptObject jsKeys;
    private int jsCount;
    private transient Map<IProperty<?>, Object> fastMapView;

    protected EMapPropertyHolderImpl() {
        super();
    }

    @Override
    protected EClass eStaticClass() {
        return ElkGraphPackage.Literals.EMAP_PROPERTY_HOLDER;
    }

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

    private static native void jsFlushToEMap(JavaScriptObject keys, JavaScriptObject vals,
            EMap<IProperty<?>, Object> emap) /*-{
        for (var k in vals) {
            @org.eclipse.elk.graph.impl.EMapPropertyHolderImpl::putInEMap(*)(emap, keys[k], vals[k]);
        }
    }-*/;

    private static void putInEMap(final EMap<IProperty<?>, Object> emap,
            final IProperty<?> key, final Object val) {
        emap.put(key, val);
    }

    private static native void jsResolveAllAndCollect(JavaScriptObject keys, JavaScriptObject vals,
            ArrayList<Map.Entry<IProperty<?>, Object>> list) /*-{
        for (var k in vals) {
            var prop = keys[k];
            var val = vals[k];
            val = @org.eclipse.elk.graph.impl.EMapPropertyHolderImpl::resolveIfProxy(*)(prop, val, vals, k);
            if (list != null) {
                @org.eclipse.elk.graph.impl.EMapPropertyHolderImpl::addEntry(*)(list, prop, val);
            }
        }
    }-*/;

    private static Object resolveIfProxy(final IProperty<?> prop, final Object val,
            final JavaScriptObject vals, final String id) {
        if (val instanceof IPropertyValueProxy && prop != null) {
            Object resolved = ((IPropertyValueProxy) val).resolveValue(prop);
            if (resolved != null) {
                jsUpdateVal(vals, id, resolved);
                return resolved;
            }
        }
        return val;
    }

    private static native void jsUpdateVal(JavaScriptObject vals, String id, Object val) /*-{
        vals[id] = val;
    }-*/;

    private static void addEntry(final ArrayList<Map.Entry<IProperty<?>, Object>> list,
            final IProperty<?> key, final Object val) {
        list.add(new AbstractMap.SimpleImmutableEntry<IProperty<?>, Object>(key, val));
    }

    @Override
    public EMap<IProperty<?>, Object> getProperties() {
        if (properties == null) {
            properties = new EcoreEMap<IProperty<?>, Object>(
                    ElkGraphPackage.Literals.ELK_PROPERTY_TO_VALUE_MAP_ENTRY,
                    ElkPropertyToValueMapEntryImpl.class,
                    this,
                    ElkGraphPackage.EMAP_PROPERTY_HOLDER__PROPERTIES);
            if (jsValues != null && jsCount > 0) {
                jsFlushToEMap(jsKeys, jsValues, properties);
            }
            jsValues = null;
            jsKeys = null;
            jsCount = 0;
            fastMapView = null;
        }
        return properties;
    }

    @Override
    public <T> IPropertyHolder setProperty(final IProperty<? super T> property, final T value) {
        if (property == null) {
            return this;
        }
        if (properties != null) {
            if (value == null) {
                properties.removeKey(property);
            } else {
                properties.put(property, value);
            }
            return this;
        }
        final String id = property.getId();
        if (value == null) {
            if (jsValues != null && jsHas(jsValues, id)) {
                jsRemove(jsKeys, jsValues, id);
                jsCount--;
            }
        } else {
            if (jsValues == null) {
                jsValues = createJsMap();
                jsKeys = createJsMap();
            }
            jsCount += jsPut(jsKeys, jsValues, id, property, value);
        }
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getProperty(final IProperty<T> property) {
        if (properties != null) {
            Object value = properties.get(property);
            if (value instanceof IPropertyValueProxy) {
                value = ((IPropertyValueProxy) value).resolveValue(property);
                if (value != null) {
                    properties.put(property, value);
                    return (T) value;
                }
            } else if (value != null) {
                return (T) value;
            }
        } else if (jsValues != null) {
            String id = property.getId();
            Object value = jsGet(jsValues, id);
            if (value != null) {
                if (value instanceof IPropertyValueProxy) {
                    value = ((IPropertyValueProxy) value).resolveValue(property);
                    if (value != null) {
                        jsPut(jsKeys, jsValues, id, property, value);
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
        if (property == null) {
            return false;
        }
        if (properties != null) {
            return properties.containsKey(property);
        }
        return jsValues != null && jsHas(jsValues, property.getId());
    }

    @Override
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public IPropertyHolder copyProperties(final IPropertyHolder source) {
        if (source == null) {
            return this;
        }
        final Map<IProperty<?>, Object> otherMap = source.getAllProperties();
        if (otherMap.isEmpty()) {
            return this;
        }
        for (Map.Entry<IProperty<?>, Object> entry : otherMap.entrySet()) {
            IProperty prop = entry.getKey();
            Object val = entry.getValue();
            if (prop != null && val != null) {
                setProperty(prop, val);
            }
        }
        return this;
    }

    @Override
    public Map<IProperty<?>, Object> getAllProperties() {
        if (properties != null) {
            for (Map.Entry<IProperty<?>, Object> entry : properties) {
                if (entry.getValue() instanceof IPropertyValueProxy && entry.getKey() != null) {
                    IPropertyValueProxy proxy = (IPropertyValueProxy) entry.getValue();
                    Object value = proxy.resolveValue(entry.getKey());
                    if (value != null) {
                        entry.setValue(value);
                    }
                }
            }
            return properties.map();
        }
        if (jsCount == 0 || jsValues == null) {
            return Collections.emptyMap();
        }
        jsResolveAllAndCollect(jsKeys, jsValues, null);
        if (fastMapView == null) {
            fastMapView = new AbstractMap<IProperty<?>, Object>() {
                @Override
                public int size() {
                    return jsCount;
                }

                @Override
                public boolean isEmpty() {
                    return jsCount == 0;
                }

                @Override
                public boolean containsKey(final Object key) {
                    return jsValues != null && (key instanceof IProperty<?>)
                            && jsHas(jsValues, ((IProperty<?>) key).getId());
                }

                @Override
                public Object get(final Object key) {
                    if (jsValues == null || !(key instanceof IProperty<?>)) {
                        return null;
                    }
                    return jsGet(jsValues, ((IProperty<?>) key).getId());
                }

                @Override
                public Set<Map.Entry<IProperty<?>, Object>> entrySet() {
                    return new AbstractSet<Map.Entry<IProperty<?>, Object>>() {
                        @Override
                        public Iterator<Map.Entry<IProperty<?>, Object>> iterator() {
                            if (jsCount == 0 || jsValues == null) {
                                return Collections.<Map.Entry<IProperty<?>, Object>>emptyList().iterator();
                            }
                            ArrayList<Map.Entry<IProperty<?>, Object>> list =
                                    new ArrayList<Map.Entry<IProperty<?>, Object>>(jsCount);
                            jsResolveAllAndCollect(jsKeys, jsValues, list);
                            return list.iterator();
                        }

                        @Override
                        public int size() {
                            return jsCount;
                        }
                    };
                }
            };
        }
        return fastMapView;
    }

    @Override
    public NotificationChain eInverseRemove(final InternalEObject otherEnd, final int featureID,
            final NotificationChain msgs) {
        switch (featureID) {
            case ElkGraphPackage.EMAP_PROPERTY_HOLDER__PROPERTIES:
                return ((InternalEList<?>) getProperties()).basicRemove(otherEnd, msgs);
        }
        return super.eInverseRemove(otherEnd, featureID, msgs);
    }

    @Override
    public Object eGet(final int featureID, final boolean resolve, final boolean coreType) {
        switch (featureID) {
            case ElkGraphPackage.EMAP_PROPERTY_HOLDER__PROPERTIES:
                if (coreType) {
                    return getProperties();
                } else {
                    return getProperties().map();
                }
        }
        return super.eGet(featureID, resolve, coreType);
    }

    @Override
    public void eSet(final int featureID, final Object newValue) {
        switch (featureID) {
            case ElkGraphPackage.EMAP_PROPERTY_HOLDER__PROPERTIES:
                ((EStructuralFeature.Setting) getProperties()).set(newValue);
                return;
        }
        super.eSet(featureID, newValue);
    }

    @Override
    public void eUnset(final int featureID) {
        switch (featureID) {
            case ElkGraphPackage.EMAP_PROPERTY_HOLDER__PROPERTIES:
                if (properties != null) {
                    properties.clear();
                } else {
                    jsValues = null;
                    jsKeys = null;
                    jsCount = 0;
                }
                return;
        }
        super.eUnset(featureID);
    }

    @Override
    public boolean eIsSet(final int featureID) {
        switch (featureID) {
            case ElkGraphPackage.EMAP_PROPERTY_HOLDER__PROPERTIES:
                if (properties != null) {
                    return !properties.isEmpty();
                }
                return jsCount > 0;
        }
        return super.eIsSet(featureID);
    }
}
