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
package org.eclipse.elk.js.linker;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gwt.core.ext.LinkerContext;
import com.google.gwt.core.ext.TreeLogger;
import com.google.gwt.core.ext.UnableToCompleteException;
import com.google.gwt.core.ext.linker.AbstractLinker;
import com.google.gwt.core.ext.linker.ArtifactSet;
import com.google.gwt.core.ext.linker.CompilationResult;
import com.google.gwt.core.ext.linker.LinkerOrder;
import com.google.gwt.dev.util.DefaultTextOutput;

/**
 * Custom GWT linker producing a self-contained CommonJS / WebWorker / Node worker_threads module,
 * with link-time V8 hot-path optimizations applied to GWT runtime helpers.
 */
@LinkerOrder(LinkerOrder.Order.PRIMARY)
public class NodeJsModuleLinker extends AbstractLinker {

    private static final Pattern FN_SIX_ARGS = Pattern.compile(
            "^function\\s+([A-Za-z0-9_$]+)\\s*\\(\\s*"
            + "[A-Za-z0-9_$]+\\s*,\\s*[A-Za-z0-9_$]+\\s*,\\s*"
            + "[A-Za-z0-9_$]+\\s*,\\s*[A-Za-z0-9_$]+\\s*,\\s*"
            + "[A-Za-z0-9_$]+\\s*,\\s*[A-Za-z0-9_$]+\\s*\\)\\s*\\{"
    );

    /**
     * Replaces GWT's com.google.gwt.lang.Array.copy (which allocates temporary slice/splice arrays
     * and invokes Array.prototype.splice.apply on every System.arraycopy / ArrayList operation)
     * with an allocation-free inline loop.
     */
    private static String optimizeGwtRuntimeJs(final String js) {
        final int spliceIdx = js.indexOf("Array.prototype.splice.apply(");
        if (spliceIdx < 0) {
            return js;
        }
        final int fnStart = js.lastIndexOf("function ", spliceIdx);
        if (fnStart < 0 || spliceIdx - fnStart > 1200) {
            return js;
        }
        final String headerProbe = js.substring(fnStart, Math.min(js.length(), fnStart + 200));
        final Matcher m = FN_SIX_ARGS.matcher(headerProbe);
        if (!m.find()) {
            return js;
        }
        final String fnName = m.group(1);
        final int openBrace = fnStart + m.end() - 1;
        int depth = 0;
        int fnEnd = -1;
        for (int i = openBrace, len = js.length(); i < len; i++) {
            char ch = js.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    fnEnd = i + 1;
                    break;
                }
            }
        }
        if (fnEnd <= spliceIdx) {
            return js;
        }
        final String fastCopy =
                "function " + fnName + "(s,so,d,do0,n,ov){"
                + "if(n<=0)return;"
                + "var i;"
                + "if(ov){"
                + "if(s===d&&so<do0){for(i=n-1;i>=0;--i)d[do0+i]=s[so+i];}"
                + "else{for(i=0;i<n;++i)d[do0+i]=s[so+i];}"
                + "}else{"
                + "if(s===d){s=s.slice(so,so+n);so=0;}"
                + "var oldLen=d.length;"
                + "for(i=oldLen-1;i>=do0;--i)d[i+n]=d[i];"
                + "for(i=0;i<n;++i)d[do0+i]=s[so+i];"
                + "}}";
        return js.substring(0, fnStart) + fastCopy + js.substring(fnEnd);
    }

    @Override
    public ArtifactSet link(final TreeLogger logger, final LinkerContext context,
            final ArtifactSet artifacts) throws UnableToCompleteException {

        ArtifactSet toReturn = new ArtifactSet(artifacts);
        DefaultTextOutput out = new DefaultTextOutput(true);

        Set<CompilationResult> results = artifacts.find(CompilationResult.class);
        CompilationResult result = results.iterator().next();
        String[] javaScript = result.getJavaScript();

        out.print("'use strict';");
        out.newline();
        out.print("var $wnd = (typeof globalThis !== 'undefined') ? globalThis"
                + " : (typeof self !== 'undefined' ? self"
                + " : (typeof window !== 'undefined' ? window"
                + " : (typeof global !== 'undefined' ? global : {})));");
        out.newline();
        out.print("var $moduleName, $moduleBase;");
        out.newline();
        if (context.isOutputCompact()) {
            out.print("var g, i, o;");
        } else {
            out.print("var _xblockexpression;");
        }
        out.newline();

        out.print(optimizeGwtRuntimeJs(javaScript[0]));
        out.newline();

        out.print("gwtOnLoad(null, '" + context.getModuleName() + "', null);");
        out.newline();

        String filename = context.getModuleName() + "-worker.js";
        toReturn.add(emitString(logger, out.toString(), filename));

        return toReturn;
    }

    @Override
    public String getDescription() {
        return "A linker that generates optimized javascript code usable as a CommonJS or Worker module.";
    }
}
