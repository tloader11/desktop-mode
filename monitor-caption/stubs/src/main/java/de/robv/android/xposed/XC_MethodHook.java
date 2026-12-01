// SPDX-License-Identifier: Apache-2.0
package de.robv.android.xposed;

import java.lang.reflect.Member;

/** Stub: provided by the Xposed framework at runtime. */
public abstract class XC_MethodHook {
    public XC_MethodHook() {
    }

    public XC_MethodHook(int priority) {
    }

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;

        public Object getResult() {
            throw new UnsupportedOperationException("stub");
        }

        public void setResult(Object result) {
            throw new UnsupportedOperationException("stub");
        }

        public Throwable getThrowable() {
            throw new UnsupportedOperationException("stub");
        }

        public boolean hasThrowable() {
            throw new UnsupportedOperationException("stub");
        }
    }

    public class Unhook {
        public void unhook() {
            throw new UnsupportedOperationException("stub");
        }
    }
}
