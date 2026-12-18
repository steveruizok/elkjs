/*******************************************************************************
 * Copyright (c) 2009, 2015 Kiel University and others.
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

import org.eclipse.elk.graph.util.ElkReflect;

/**
 * Optimized Property implementation for elkjs:
 * - Pre-caches String hashCode at construction time (eliminates millions of 50-char string hash loops)
 * - Fast identity check in equals()
 * - Precomputes whether defaultValue implements Cloneable to avoid dynamic type-cast check on every getDefault()
 */
public class Property<T> implements IProperty<T>, Comparable<IProperty<?>> {

    /** identifier of this property. */
    private final String id;
    /** cached hash code of id. */
    private final int cachedHashCode;
    /** the default value of this property. */
    private final T defaultValue;
    /** precomputed Cloneable flag for defaultValue. */
    private final boolean cloneableDefault;
    /** the lower bound of this property. */
    private Comparable<? super T> lowerBound = NEGATIVE_INFINITY;
    /** the upper bound of this property. */
    private Comparable<? super T> upperBound = POSITIVE_INFINITY;

    public Property(final String theid) {
        this(theid, null);
    }

    public Property(final String theid, final T thedefaultValue) {
        this.id = theid;
        this.cachedHashCode = theid != null ? theid.hashCode() : 0;
        this.defaultValue = thedefaultValue;
        this.cloneableDefault = (thedefaultValue instanceof Cloneable);
    }

    public Property(final IProperty<T> other, final T thedefaultValue) {
        this(other.getId(), thedefaultValue);
    }

    public Property(final String theid, final T thedefaultValue,
            final Comparable<? super T> thelowerBound) {
        this(theid, thedefaultValue);
        if (thelowerBound != null) {
            this.lowerBound = thelowerBound;
        }
    }

    public Property(final String theid, final T thedefaultValue,
            final Comparable<? super T> thelowerBound, final Comparable<? super T> theupperBound) {
        this(theid, thedefaultValue, thelowerBound);
        if (theupperBound != null) {
            this.upperBound = theupperBound;
        }
    }

    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }
        if (obj instanceof Property<?>) {
            Property<?> other = (Property<?>) obj;
            return this.cachedHashCode == other.cachedHashCode && this.id.equals(other.id);
        }
        if (obj instanceof IProperty<?>) {
            return this.id.equals(((IProperty<?>) obj).getId());
        }
        return false;
    }

    @Override
    public int hashCode() {
        return cachedHashCode;
    }

    @Override
    public String toString() {
        return id;
    }

    @SuppressWarnings("unchecked")
    @Override
    public T getDefault() {
        if (cloneableDefault) {
            Object clone = ElkReflect.clone(defaultValue);
            if (clone == null) {
                throw new IllegalStateException(
                        "Couldn't clone property '" + id + "'. Make sure its type is registered with the "
                                + ElkReflect.class.getSimpleName() + " utility class.");
            }
            return (T) clone;
        }
        return defaultValue;
    }

    public boolean isCloneableDefault() {
        return cloneableDefault;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public Comparable<? super T> getLowerBound() {
        return lowerBound;
    }

    @Override
    public Comparable<? super T> getUpperBound() {
        return upperBound;
    }

    @Override
    public int compareTo(final IProperty<?> other) {
        return id.compareTo(other.getId());
    }

    public static final Comparable<Object> NEGATIVE_INFINITY = new Comparable<Object>() {
        public int compareTo(final Object other) {
            return -1;
        }
        public String toString() {
            return "-\u221e";
        }
    };

    public static final Comparable<Object> POSITIVE_INFINITY = new Comparable<Object>() {
        public int compareTo(final Object other) {
            return 1;
        }
        public String toString() {
            return "+\u221e";
        }
    };
}
