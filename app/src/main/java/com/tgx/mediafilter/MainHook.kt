package com.tgx.mediafilter

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookLoadPackage {
    companion object {
        private const val TARGET_PACKAGE = "org.thunderdog.challegram"
        private const val SELF_PACKAGE = "com.tgx.mediafilter"
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            SELF_PACKAGE -> {
                runCatching {
                    XposedHelpers.findAndHookMethod(
                        "$SELF_PACKAGE.SettingsActivity",
                        lpparam.classLoader,
                        "isModuleActive",
                        XC_MethodReplacement.returnConstant(true)
                    )
                }
            }
            TARGET_PACKAGE -> {
                XposedBridge.log("${TdApiCompat.TAG} Loaded in $TARGET_PACKAGE (${lpparam.processName})")
                TdlibFilterHook.appContextProvider = { MediaFilterUiHook.applicationContext }
                TdlibFilterHook.install(lpparam.classLoader)
                MediaFilterUiHook.install(lpparam.classLoader)
            }
        }
    }
}
