package com.digitalzombie.camstream;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

final class UrlCaller {
    private UrlCaller() {}

    /** Calls the URL; returns "HTTP 200" style status or an error text. Never throws. */
    static String call(String url, String method, String jsonBody) {
        HttpURLConnection c = null;
        try {
            if (!(url.startsWith("http://") || url.startsWith("https://"))) return "invalid URL";
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "AndroidCamStream/1.0");
            if (method.equals("POST")) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                c.setRequestMethod("GET");
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                byte[] buf = new byte[1024];
                long deadline = System.currentTimeMillis() + 10_000; // a server that trickles data must not hold us
                int total = 0;
                int n;
                while (System.currentTimeMillis() < deadline && total < 64 * 1024 && (n = in.read(buf)) > 0) total += n;
                in.close();
            }
            return "HTTP " + code;
        } catch (Exception e) {
            return "failed: " + e.getMessage();
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
