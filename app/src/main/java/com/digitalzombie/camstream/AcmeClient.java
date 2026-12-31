package com.digitalzombie.camstream;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Collection;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/** Small ACME (RFC 8555) client: one DNS name, DNS-01 challenge, EC P-256 keys. */
final class AcmeClient {
    static final String LETS_ENCRYPT = "https://acme-v02.api.letsencrypt.org/directory";
    static final String LETS_ENCRYPT_STAGING = "https://acme-staging-v02.api.letsencrypt.org/directory";

    interface Progress {
        void log(String message);
    }

    /** Publishes / removes the DNS-01 TXT record. */
    interface DnsSolver {
        void present(String recordName, String value) throws IOException;

        void cleanup(String recordName, String value);
    }

    static final class Result {
        final PrivateKey privateKey;
        final String chainPem;

        Result(PrivateKey privateKey, String chainPem) {
            this.privateKey = privateKey;
            this.chainPem = chainPem;
        }
    }

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final String directoryUrl;
    private final KeyPair accountKey;
    private final SSLSocketFactory sslFactory; // only set by tests
    private final Progress progress;

    private JSONObject directory;
    private String nonce;
    private String accountUrl;

    AcmeClient(String directoryUrl, KeyPair accountKey, SSLSocketFactory sslFactory, Progress progress) {
        this.directoryUrl = directoryUrl;
        this.accountKey = accountKey;
        this.sslFactory = sslFactory;
        this.progress = progress;
    }

    static KeyPair newEcKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    // ------------------------------------------------------------------ main flow

    Result obtain(String domain, String email, DnsSolver dns, int propagationSeconds) throws Exception {
        progress.log("Contacting ACME server");
        directory = new JSONObject(new String(http("GET", directoryUrl, null, null).body, StandardCharsets.UTF_8));
        registerAccount(email);

        progress.log("Creating order for " + domain);
        JSONObject orderReq = new JSONObject().put("identifiers",
                new JSONArray().put(new JSONObject().put("type", "dns").put("value", domain)));
        Response created = signedPost(directory.getString("newOrder"), orderReq.toString(), false);
        String orderUrl = created.header("Location");
        JSONObject order = created.json();

        JSONArray authzs = order.getJSONArray("authorizations");
        for (int i = 0; i < authzs.length(); i++) {
            solveAuthorization(authzs.getString(i), domain, dns, propagationSeconds);
        }

        progress.log("Generating certificate key and signing request");
        KeyPair certKey = newEcKeyPair();
        byte[] csr = Asn1.buildCsr(domain, certKey.getPublic(), certKey.getPrivate());
        JSONObject fin = signedPost(order.getString("finalize"),
                new JSONObject().put("csr", B64.encodeToString(csr)).toString(), false).json();

        String certUrl = fin.optString("certificate", "");
        String status = fin.optString("status", "");
        for (int i = 0; i < 40 && certUrl.isEmpty(); i++) {
            if (status.equals("invalid")) throw new IOException("Order became invalid: " + fin);
            sleep(3000);
            fin = signedPost(orderUrl, "", false).json();
            status = fin.optString("status", "");
            certUrl = fin.optString("certificate", "");
        }
        if (certUrl.isEmpty()) throw new IOException("Certificate was not issued in time");

        progress.log("Downloading certificate");
        Response cert = signedPost(certUrl, "", false, "application/pem-certificate-chain");
        String pem = new String(cert.body, StandardCharsets.UTF_8);
        validatePem(pem);
        return new Result(certKey.getPrivate(), pem);
    }

    private void registerAccount(String email) throws Exception {
        progress.log("Registering ACME account");
        JSONObject req = new JSONObject().put("termsOfServiceAgreed", true);
        if (email != null && !email.trim().isEmpty()) {
            req.put("contact", new JSONArray().put("mailto:" + email.trim()));
        }
        Response r = signedPost(directory.getString("newAccount"), req.toString(), true);
        accountUrl = r.header("Location");
        if (accountUrl == null) throw new IOException("ACME server did not return an account URL");
    }

    private void solveAuthorization(String url, String domain, DnsSolver dns, int propagationSeconds)
            throws Exception {
        JSONObject authz = signedPost(url, "", false).json();
        if (authz.optString("status").equals("valid")) return;

        JSONObject challenge = null;
        JSONArray chs = authz.getJSONArray("challenges");
        for (int i = 0; i < chs.length(); i++) {
            if (chs.getJSONObject(i).getString("type").equals("dns-01")) challenge = chs.getJSONObject(i);
        }
        if (challenge == null) throw new IOException("ACME server offered no dns-01 challenge");

        String keyAuthorization = challenge.getString("token") + "." + thumbprint();
        String value = B64.encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(keyAuthorization.getBytes(StandardCharsets.US_ASCII)));
        String recordName = "_acme-challenge." + domain;

        progress.log("Publishing DNS TXT record " + recordName);
        dns.present(recordName, value);
        try {
            progress.log("Waiting " + propagationSeconds + " s for DNS propagation");
            sleep(propagationSeconds * 1000L);
            progress.log("Asking the ACME server to validate");
            signedPost(challenge.getString("url"), "{}", false);

            for (int i = 0; i < 60; i++) {
                sleep(i == 0 ? 1000 : 3000);
                JSONObject a = signedPost(url, "", false).json();
                String status = a.optString("status");
                if (status.equals("valid")) return;
                if (status.equals("invalid")) {
                    JSONArray cs = a.optJSONArray("challenges");
                    String detail = "";
                    for (int k = 0; cs != null && k < cs.length(); k++) {
                        JSONObject err = cs.getJSONObject(k).optJSONObject("error");
                        if (err != null) detail = err.optString("detail", err.toString());
                    }
                    throw new IOException("Domain validation failed: " + detail);
                }
            }
            throw new IOException("Domain validation timed out");
        } finally {
            progress.log("Removing DNS TXT record");
            dns.cleanup(recordName, value);
        }
    }

    // ------------------------------------------------------------------ JWS

    private JSONObject jwk() throws JSONException {
        ECPublicKey pub = (ECPublicKey) accountKey.getPublic();
        return new JSONObject()
                .put("crv", "P-256")
                .put("kty", "EC")
                .put("x", B64.encodeToString(unsigned32(pub.getW().getAffineX())))
                .put("y", B64.encodeToString(unsigned32(pub.getW().getAffineY())));
    }

    /** RFC 7638 thumbprint (members in lexicographic order, no whitespace). */
    String thumbprint() throws Exception {
        ECPublicKey pub = (ECPublicKey) accountKey.getPublic();
        String json = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\""
                + B64.encodeToString(unsigned32(pub.getW().getAffineX())) + "\",\"y\":\""
                + B64.encodeToString(unsigned32(pub.getW().getAffineY())) + "\"}";
        return B64.encodeToString(MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] unsigned32(BigInteger v) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[32];
        if (b.length > 32) System.arraycopy(b, b.length - 32, out, 0, 32); // drop the sign byte
        else System.arraycopy(b, 0, out, 32 - b.length, b.length);
        return out;
    }

    /** Converts a DER ECDSA signature to the fixed-size R||S form JWS requires. */
    static byte[] derToRawEcdsa(byte[] der) {
        int pos = 2;
        if ((der[1] & 0x80) != 0) pos += der[1] & 0x7F;
        int rLen = der[pos + 1] & 0xFF;
        byte[] r = new byte[rLen];
        System.arraycopy(der, pos + 2, r, 0, rLen);
        pos += 2 + rLen;
        int sLen = der[pos + 1] & 0xFF;
        byte[] s = new byte[sLen];
        System.arraycopy(der, pos + 2, s, 0, sLen);
        byte[] out = new byte[64];
        System.arraycopy(unsigned32(new BigInteger(1, r)), 0, out, 0, 32);
        System.arraycopy(unsigned32(new BigInteger(1, s)), 0, out, 32, 32);
        return out;
    }

    private Response signedPost(String url, String payload, boolean useJwk) throws Exception {
        return signedPost(url, payload, useJwk, null);
    }

    private Response signedPost(String url, String payload, boolean useJwk, String accept) throws Exception {
        for (int attempt = 0; ; attempt++) {
            if (nonce == null) fetchNonce();
            JSONObject prot = new JSONObject().put("alg", "ES256").put("nonce", nonce).put("url", url);
            if (useJwk) prot.put("jwk", jwk());
            else prot.put("kid", accountUrl);
            String p64 = B64.encodeToString(prot.toString().getBytes(StandardCharsets.UTF_8));
            String pl64 = B64.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(accountKey.getPrivate());
            sig.update((p64 + "." + pl64).getBytes(StandardCharsets.US_ASCII));
            String body = new JSONObject().put("protected", p64).put("payload", pl64)
                    .put("signature", B64.encodeToString(derToRawEcdsa(sig.sign()))).toString();

            nonce = null;
            Response r = http("POST", url, body.getBytes(StandardCharsets.UTF_8), accept);
            if (r.code >= 200 && r.code < 300) return r;
            String type = "";
            String detail = new String(r.body, StandardCharsets.UTF_8);
            try {
                JSONObject err = new JSONObject(detail);
                type = err.optString("type");
                detail = err.optString("detail", detail);
            } catch (JSONException ignored) {
            }
            if (type.endsWith(":badNonce") && attempt < 3) continue; // a fresh nonce came with the error response
            throw new IOException("ACME error " + r.code + ": " + detail);
        }
    }

    private void fetchNonce() throws IOException, JSONException {
        Response r = http("HEAD", directory.getString("newNonce"), null, null);
        if (nonce == null) throw new IOException("ACME server did not provide a nonce (HTTP " + r.code + ")");
    }

    // ------------------------------------------------------------------ HTTP

    private static final class Response {
        final int code;
        final byte[] body;
        final HttpURLConnection conn;
        final java.util.Map<String, String> headers = new java.util.HashMap<>();

        Response(int code, byte[] body, HttpURLConnection conn) {
            this.code = code;
            this.body = body;
            this.conn = conn;
        }

        String header(String name) {
            return headers.get(name.toLowerCase(java.util.Locale.ROOT));
        }

        JSONObject json() throws JSONException {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        }
    }

    private Response http(String method, String url, byte[] body, String accept) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (sslFactory != null && c instanceof HttpsURLConnection) {
            ((HttpsURLConnection) c).setSSLSocketFactory(sslFactory);
        }
        try {
            c.setConnectTimeout(20000);
            c.setReadTimeout(40000);
            c.setRequestMethod(method);
            c.setRequestProperty("User-Agent", "AndroidCamStream/1.0");
            if (accept != null) c.setRequestProperty("Accept", accept);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/jose+json");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body);
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            byte[] data = new byte[0];
            if (in != null) {
                try (InputStream i = in) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = i.read(buf)) > 0) bo.write(buf, 0, n);
                    data = bo.toByteArray();
                }
            }
            Response r = new Response(code, data, c);
            for (String h : new String[]{"Location", "Replay-Nonce"}) {
                String v = c.getHeaderField(h);
                if (v != null) r.headers.put(h.toLowerCase(java.util.Locale.ROOT), v);
            }
            if (r.header("Replay-Nonce") != null) nonce = r.header("Replay-Nonce");
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static void validatePem(String pem) throws Exception {
        Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        if (certs.isEmpty()) throw new IOException("ACME server returned no certificate");
    }

    private static void sleep(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }
}
