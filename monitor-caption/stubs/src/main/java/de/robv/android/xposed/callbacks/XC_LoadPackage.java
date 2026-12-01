// SPDX-License-Identifier: Apache-2.0
package de.robv.android.xposed.callbacks;

/** Stub: provided by the Xposed framework at runtime. */
public abstract class XC_LoadPackage extends XCallback {
    public static final class LoadPackageParam extends XCallback.Param {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        public boolean isFirstApplication;
    }
}
