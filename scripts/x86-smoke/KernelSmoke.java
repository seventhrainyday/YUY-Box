package com.yuybox.smoke;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

/** Self-instrumentation on a disposable AVD. The helper ships no YUY classes or native code. */
public final class KernelSmoke extends Instrumentation {
    private String target;
    private String engine;

    @Override public void onCreate(Bundle args) {
        target = "debug".equals(args.getString("type")) ? "com.yuybox.app.debug" : "com.yuybox.app";
        engine = args.getString("engine");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            // The host verified this exact installed APK against the signed split before launch.
            Context app = getTargetContext().createPackageContext(target,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            String name;
            switch (engine) {
                case "sing-box": name = "io.nekohasekai.libbox.Libbox"; break;
                case "mihomo": name = "com.yuybox.app.engine.mihomo.MihomoNative"; break;
                case "xray": name = "com.yuybox.app.engine.xray.XrayNative"; break;
                default: throw new IllegalArgumentException(engine);
            }
            Class<?> bridge = Class.forName(name, true, app.getClassLoader());
            Object instance = "sing-box".equals(engine) ? null : bridge.getField("INSTANCE").get(null);
            // Direct JNI/gomobile call. Factory getters can return a fallback when a library failed.
            String version = (String) bridge.getMethod("version").invoke(instance);
            result.putString("runtime", "api=" + Build.VERSION.SDK_INT + " abi=" + Build.SUPPORTED_ABIS[0]
                    + " bits=" + (Process.is64Bit() ? 64 : 32) + " engine=" + engine + " version=" + version);
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("failure", Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
