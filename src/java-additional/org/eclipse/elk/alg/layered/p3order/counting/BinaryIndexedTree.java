/*******************************************************************************
 * Copyright (c) 2016, 2025 Kiel University and others.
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
package org.eclipse.elk.alg.layered.p3order.counting;

/**
 * Reusable zero-allocation Fenwick / Binary Indexed Tree.
 * Eliminates repeated int[] allocations across thousands of layer-pair crossing evaluations.
 */
public class BinaryIndexedTree {
    private int[] binarySums;
    private int[] numsPerIndex;
    private int size;
    private int maxNum;

    public BinaryIndexedTree(final int maxNum) {
        this.maxNum = maxNum;
        int cap = Math.max(16, maxNum);
        binarySums = new int[cap + 1];
        numsPerIndex = new int[cap];
        size = 0;
    }

    /**
     * Resets this tree for a new logical capacity {@code newMaxNum} without reallocating
     * backing arrays unless capacity needs to grow.
     */
    public void reset(final int newMaxNum) {
        if (newMaxNum > numsPerIndex.length) {
            int newCap = Math.max(newMaxNum, numsPerIndex.length * 2);
            binarySums = new int[newCap + 1];
            numsPerIndex = new int[newCap];
        } else if (size > 0) {
            final int limit = this.maxNum;
            final int[] sums = this.binarySums;
            final int[] nums = this.numsPerIndex;
            for (int i = 0; i < limit; i++) {
                nums[i] = 0;
                sums[i + 1] = 0;
            }
            sums[0] = 0;
        }
        this.maxNum = newMaxNum;
        this.size = 0;
    }

    public void add(final int index) {
        size++;
        numsPerIndex[index]++;
        int i = index + 1;
        final int limit = maxNum + 1;
        final int[] sums = binarySums;
        while (i < limit) {
            sums[i]++;
            i += i & -i;
        }
    }

    public int rank(final int index) {
        int i = index;
        int sum = 0;
        final int[] sums = binarySums;
        while (i > 0) {
            sum += sums[i];
            i -= i & -i;
        }
        return sum;
    }

    public int size() {
        return size;
    }

    public void removeAll(final int index) {
        int numEntries = numsPerIndex[index];
        if (numEntries == 0) {
            return;
        }
        numsPerIndex[index] = 0;
        size -= numEntries;
        int i = index + 1;
        final int limit = maxNum + 1;
        final int[] sums = binarySums;
        while (i < limit) {
            sums[i] -= numEntries;
            i += i & -i;
        }
    }

    public void clear() {
        if (size > 0) {
            final int limit = maxNum;
            final int[] sums = binarySums;
            final int[] nums = numsPerIndex;
            for (int i = 0; i < limit; i++) {
                nums[i] = 0;
                sums[i + 1] = 0;
            }
            sums[0] = 0;
            size = 0;
        }
    }

    public boolean isEmpty() {
        return size == 0;
    }
}
