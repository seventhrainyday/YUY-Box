package com.yuybox.probe;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Installed twice on the disposable emulator with different package names and Linux UIDs. */
public final class ProbeProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String argument, Bundle extras) {
        if (!"com.yuybox.app.debug".equals(getCallingPackage()) || !"probe".equals(method)) {
            throw new SecurityException();
        }
        Bundle result = new Bundle();
        result.putInt("uid", Process.myUid());
        String challenge = extras.getString("challenge");
        String phase = "connect";
        try (Socket socket = new Socket()) {
            // The emulator's fixed alias for the runner's loopback. No public network involved.
            socket.connect(new InetSocketAddress("10.0.2.2", Integer.parseInt(argument)), 5000);
            socket.setSoTimeout(5000);
            phase = "write";
            socket.getOutputStream().write((challenge + "\n").getBytes(StandardCharsets.US_ASCII));
            phase = "read";
            BufferedReader response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            result.putString("reply", response.readLine());
        } catch (IOException blocked) {
            result.putString("error", phase + " " + blocked.getClass().getSimpleName());
        }
        return result;
    }

    @Override public Cursor query(Uri uri, String[] cols, String where, String[] args, String order) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
}
