/*******************************************************************************
 * Copyright (c) 2017, 2025 Kiel University and others.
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
package org.eclipse.elk.alg.common.polyomino.structures;

/**
 * 32-bit native V8 SMI flat int[] TwoBitGrid (16 2-bit cells per int word).
 * Eliminates 100% of GWT 64-bit software LongLib struct allocations and try/catch deoptimizations.
 */
public class TwoBitGrid implements IThreeValueGrid {

    static final int EMPTY = 0;
    static final int BLOCKED = 1;
    static final int WEAKLY_BLOCKED = 2;

    /** Flat 1D array of 32-bit words: 16 cells (2 bits each) per word. */
    int[] words;
    int wordsPerRow;
    int xSize;
    int ySize;

    TwoBitGrid() {
        this(0, 0);
    }

    public TwoBitGrid(final int width, final int height) {
        reinitialize(width, height);
    }

    @Override
    public int getWidth() {
        return xSize;
    }

    @Override
    public int getHeight() {
        return ySize;
    }

    final int cellUnchecked(final int x, final int y) {
        return (words[y * wordsPerRow + (x >> 4)] >>> ((x & 15) << 1)) & 3;
    }

    private void checkBounds(final int x, final int y) {
        if (x < 0 || y < 0 || x >= xSize || y >= ySize) {
            throw new IndexOutOfBoundsException("Grid is only of size " + xSize + "*" + ySize
                    + ". Requested point (" + x + ", " + y + ") is out of bounds.");
        }
    }

    @Override
    public boolean isEmpty(final int x, final int y) throws IndexOutOfBoundsException {
        checkBounds(x, y);
        return cellUnchecked(x, y) == EMPTY;
    }

    @Override
    public boolean isBlocked(final int x, final int y) throws IndexOutOfBoundsException {
        checkBounds(x, y);
        return cellUnchecked(x, y) == BLOCKED;
    }

    @Override
    public boolean isWeaklyBlocked(final int x, final int y) throws IndexOutOfBoundsException {
        checkBounds(x, y);
        return cellUnchecked(x, y) == WEAKLY_BLOCKED;
    }

    @Override
    public boolean inBounds(final int x, final int y) {
        return x >= 0 && y >= 0 && x < xSize && y < ySize;
    }

    @Override
    public void reinitialize(final int width, final int height) {
        xSize = width;
        ySize = height;
        wordsPerRow = (width + 15) >> 4;
        words = new int[height * wordsPerRow];
    }

    final void setCellUnchecked(final int x, final int y, final int state) {
        int idx = y * wordsPerRow + (x >> 4);
        int shift = (x & 15) << 1;
        words[idx] = (words[idx] & ~(3 << shift)) | (state << shift);
    }

    @Override
    public void setEmpty(final int x, final int y) throws IndexOutOfBoundsException {
        checkBounds(x, y);
        setCellUnchecked(x, y, EMPTY);
    }

    @Override
    public void setBlocked(final int x, final int y) throws IndexOutOfBoundsException {
        checkBounds(x, y);
        setCellUnchecked(x, y, BLOCKED);
    }

    @Override
    public void setWeaklyBlocked(final int x, final int y) throws IndexOutOfBoundsException {
        checkBounds(x, y);
        setCellUnchecked(x, y, WEAKLY_BLOCKED);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(" ");
        int count = 0;
        for (int x = 0; x < xSize; x++) {
            sb.append(count);
            count = (count > 8) ? 0 : (count + 1);
        }
        sb.append('\n');
        count = 0;
        for (int y = 0; y < ySize; y++) {
            sb.append(count);
            count = (count > 8) ? 0 : (count + 1);
            for (int x = 0; x < xSize; x++) {
                int item = cellUnchecked(x, y);
                sb.append(item == EMPTY ? '_' : (item == BLOCKED ? 'X' : '0'));
            }
            if (y < ySize - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }
}
