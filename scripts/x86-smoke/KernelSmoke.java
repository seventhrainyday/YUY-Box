package com.yuybox.smoke;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Self-instrumentation on a disposable AVD. The helper ships no YUY classes or native code. */
public final class KernelSmoke extends Instrumentation {
    private String target;
    private String engine;
    private String executable;

    @Override public void onCreate(Bundle args) {
        target = "debug".equals(args.getString("type")) ? "com.yuybox.app.debug" : "com.yuybox.app";
        engine = args.getString("engine");
        executable = args.getString("executable");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            // The host verified this exact installed APK against the signed split before launch.
            Context app = getTargetContext().createPackageContext(target,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            if (executable != null) {
                result.putString("rootRuntime", nativeVersion(app));
                finish(Activity.RESULT_OK, result);
                return;
            }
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

    private String nativeVersion(Context app) throws Exception {
        String argument, version, expression;
        int expectedExit = 0;
        switch (executable) {
            case "libyuyroot.so":
                argument = "version"; version = "1.14.12";
                expression = "(?m)^sing-box version 1[.]14[.]12(?:\\s|$)"; break;
            case "libyuyroot_mihomo.so":
                argument = "-v"; version = "1.19.36";
                expression = "(?m)^Mihomo Meta v1[.]19[.]36(?:\\s|$)"; break;
            case "libyuyroot_xray.so":
                argument = "version"; version = "26.12.22";
                expression = "(?m)^Xray 26[.]12[.]22(?:\\s|$)"; break;
            case "libyuyroot_bridge.so":
                argument = "--version"; version = "2.18.0";
                expression = "(?m)^Version: 2[.]18[.]0(?:\\s|$)";
                expectedExit = 255; break; // Upstream --version deliberately returns -1.
            case "libyuyroot_bpf.so":
                argument = "--version"; version = "1";
                expression = "(?m)^YUY-Box root-bpf 1$"; break;
            default: throw new IllegalArgumentException("Unknown root executable");
        }
        File binary = new File(app.getApplicationInfo().nativeLibraryDir, executable);
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(binary)) {
            byte[] buffer = new byte[16384]; int count;
            while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
        }
        java.lang.Process process = new ProcessBuilder(binary.getAbsolutePath(), argument).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) throw new IllegalStateException("Root executable timed out");
            byte[] output = new byte[16384];
            int count = process.getInputStream().read(output);
            String text = count < 0 ? "" : new String(output, 0, count, StandardCharsets.UTF_8);
            if (process.exitValue() != expectedExit || !Pattern.compile(expression).matcher(text).find())
                throw new IllegalStateException("Root executable version check failed: " + executable);
        } finally { process.destroy(); }
        StringBuilder digest = new StringBuilder();
        for (byte value : hash.digest()) digest.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return "ROOT_NATIVE_LOADED abi=" + Build.SUPPORTED_ABIS[0] + " executable=" + executable
                + " sha256=" + digest + " version=" + version;
    }
}
