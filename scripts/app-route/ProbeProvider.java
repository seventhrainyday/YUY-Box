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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Collections;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

/** Installed twice on the disposable emulator with different package names and Linux UIDs. */
public final class ProbeProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    // Generate a real ClientHello before opening the TUN socket. The loopback peer
    // checks the SOCKS destination and replies with the challenge, not a TLS server flight.
    private static byte[] clientHello(String challenge) throws GeneralSecurityException, IOException {
        String host = challenge + ".example.org";
        SSLEngine engine = SSLContext.getDefault().createSSLEngine(host, 443);
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setServerNames(Collections.singletonList(new SNIHostName(host)));
        engine.setSSLParameters(parameters);
        engine.beginHandshake();
        ByteBuffer hello = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        engine.wrap(ByteBuffer.allocate(0), hello);
        if (hello.position() < 6 || hello.get(0) != 22 || hello.get(5) != 1) {
            throw new IOException("Missing TLS ClientHello");
        }
        byte[] bytes = new byte[hello.position()];
        hello.flip();
        hello.get(bytes);
        return bytes;
    }

    @Override public Bundle call(String method, String argument, Bundle extras) {
        if (!"com.yuybox.app.debug".equals(getCallingPackage()) || !"probe".equals(method)) {
            throw new SecurityException();
        }
        Bundle result = new Bundle();
        result.putInt("uid", Process.myUid());
        String challenge = extras.getString("challenge");
        boolean sni = extras.getBoolean("sni");
        String phase = "prepare";
        try (Socket socket = new Socket()) {
            byte[] payload = sni ? clientHello(challenge) : (challenge + "\n").getBytes(StandardCharsets.US_ASCII);
            phase = "connect";
            // The emulator's fixed alias for the runner's loopback. No public network involved.
            socket.connect(new InetSocketAddress("10.0.2.2", sni ? 443 : Integer.parseInt(argument)), 5000);
            socket.setSoTimeout(5000);
            phase = "write";
            socket.getOutputStream().write(payload);
            phase = "read";
            BufferedReader response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            result.putString("reply", response.readLine());
        } catch (IOException | GeneralSecurityException blocked) {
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
