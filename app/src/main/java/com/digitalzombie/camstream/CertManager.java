package com.digitalzombie.camstream;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** Obtains (Let's Encrypt via DNS-01 on All-Inkl KAS) and stores the HTTPS certificate. */
final class CertManager {
    private static final String TAG = "CertManager";
    private static final long RENEW_BEFORE_MS = 30L * 24 * 3600 * 1000;
    private static final char[] KEY_PASSWORD = "camstream".toCharArray(); // in-memory keystore only

    interface Listener {
        void onCertificateChanged();
    }

    static final class Info {
        String subject;
        String issuer;
        Date notBefore;
        Date notAfter;
        List<String> names = new ArrayList<>();
    }

    private static volatile boolean busy;
    private static volatile Listener listener;
    private static final LinkedList<String> LOG = new LinkedList<>();

    private CertManager() {}

    static void setListener(Listener l) {
        listener = l;
    }

    static boolean isBusy() {
        return busy;
    }

    static synchronized List<String> logLines() {
        return new ArrayList<>(LOG);
    }

    private static synchronized void log(String m) {
        Log.i(TAG, m);
        LOG.add(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + m);
        while (LOG.size() > 100) LOG.removeFirst();
    }

    private static File dir(Context c) {
        File d = new File(c.getApplicationContext().createDeviceProtectedStorageContext().getFilesDir(), "cert");
        d.mkdirs();
        return d;
    }

    // ------------------------------------------------------------------ stored certificate

    private static X509Certificate[] loadChain(Context c) {
        File f = new File(dir(c), "chain.pem");
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
            X509Certificate[] out = new X509Certificate[certs.size()];
            int i = 0;
            for (Certificate cert : certs) out[i++] = (X509Certificate) cert;
            return out.length == 0 ? null : out;
        } catch (Exception e) {
            Log.w(TAG, "stored certificate unreadable", e);
            return null;
        }
    }

    private static PrivateKey loadKey(File f) throws Exception {
        byte[] der;
        try (FileInputStream in = new FileInputStream(f)) {
            der = new byte[(int) f.length()];
            int off = 0;
            while (off < der.length) {
                int n = in.read(der, off, der.length - off);
                if (n < 0) break;
                off += n;
            }
        }
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    /** Details of the installed certificate, or null if there is none. */
    static Info info(Context c) {
        X509Certificate[] chain = loadChain(c);
        if (chain == null) return null;
        X509Certificate leaf = chain[0];
        Info i = new Info();
        i.subject = leaf.getSubjectX500Principal().getName();
        i.issuer = leaf.getIssuerX500Principal().getName();
        i.notBefore = leaf.getNotBefore();
        i.notAfter = leaf.getNotAfter();
        try {
            Collection<List<?>> sans = leaf.getSubjectAlternativeNames();
            if (sans != null) for (List<?> s : sans) if (((Integer) s.get(0)) == 2) i.names.add(String.valueOf(s.get(1)));
        } catch (Exception ignored) {
        }
        return i;
    }

    /** A certificate that is within its validity period, matches the configured domain, and has its key. */
    static boolean hasUsableCertificate(Context c) {
        Info i = info(c);
        if (i == null || !new File(dir(c), "server.key").isFile()) return false;
        Date now = new Date();
        if (now.before(i.notBefore) || now.after(i.notAfter)) return false;
        String domain = AppPrefs.certDomain(c).trim();
        return domain.isEmpty() || containsIgnoreCase(i.names, domain);
    }

    static boolean needsRenewal(Context c) {
        Info i = info(c);
        if (i == null) return true;
        String domain = AppPrefs.certDomain(c).trim();
        if (!domain.isEmpty() && !containsIgnoreCase(i.names, domain)) return true;
        return i.notAfter.getTime() - System.currentTimeMillis() < RENEW_BEFORE_MS;
    }

    private static boolean containsIgnoreCase(List<String> l, String v) {
        for (String s : l) if (s.equalsIgnoreCase(v)) return true;
        return false;
    }

    static SSLContext sslContext(Context c) throws Exception {
        X509Certificate[] chain = loadChain(c);
        if (chain == null) throw new IOException("No certificate installed");
        PrivateKey key = loadKey(new File(dir(c), "server.key"));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("camstream", key, KEY_PASSWORD, chain);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, KEY_PASSWORD);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    // ------------------------------------------------------------------ obtaining

    /** Requests a new certificate in the background (also used for renewals). */
    static void requestAsync(final Context context, final Runnable onDone) {
        final Context c = context.getApplicationContext();
        synchronized (CertManager.class) {
            if (busy) return;
            busy = true;
            LOG.clear();
        }
        Thread t = new Thread(() -> {
            try {
                obtain(c);
            } finally {
                busy = false;
                if (onDone != null) onDone.run();
            }
        }, "cert-request");
        t.setDaemon(true);
        t.start();
    }

    private static void obtain(Context c) {
        try {
            final String domain = AppPrefs.certDomain(c).trim().toLowerCase(Locale.ROOT);
            String user = AppPrefs.kasUser(c);
            String pass = AppPrefs.kasPassword(c);
            if (domain.isEmpty() || !domain.matches("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")) {
                throw new IllegalArgumentException("Enter the domain name for the certificate");
            }
            if (user.isEmpty()) throw new IllegalArgumentException("Enter the KAS login");
            if (pass.isEmpty()) {
                throw new IllegalArgumentException(AppPrefs.hasKasPassword(c)
                        ? "The saved KAS password cannot be decrypted right now (is the phone still locked after a reboot?)"
                        : "Enter the KAS password");
            }

            boolean staging = AppPrefs.acmeStaging(c);
            log("Requesting a " + (staging ? "STAGING (untrusted) " : "") + "certificate for " + domain);
            final KasClient kas = new KasClient(KasClient.DEFAULT_ENDPOINT, user, pass, null);
            AcmeClient acme = new AcmeClient(staging ? AcmeClient.LETS_ENCRYPT_STAGING : AcmeClient.LETS_ENCRYPT,
                    accountKey(c), null, CertManager::log);
            AcmeClient.Result r = acme.obtain(domain, AppPrefs.acmeEmail(c), new AcmeClient.DnsSolver() {
                @Override
                public void present(String recordName, String value) throws IOException {
                    kas.presentTxt(recordName, value);
                }

                @Override
                public void cleanup(String recordName, String value) {
                    kas.cleanupTxt(recordName, value);
                }
            }, AppPrefs.dnsWaitSeconds(c));

            writeAtomically(new File(dir(c), "server.key"), r.privateKey.getEncoded());
            writeAtomically(new File(dir(c), "chain.pem"), r.chainPem.getBytes(StandardCharsets.US_ASCII));
            Info i = info(c);
            String msg = "Certificate installed, valid until " + (i == null ? "?" : i.notAfter);
            if (AppPrefs.kasForgetPassword(c)) {
                AppPrefs.setKasPassword(c, ""); // only after success, so a failed attempt can be retried
                msg += ". The KAS password was deleted as requested - enter it again to renew";
            }
            log(msg);
            AppPrefs.setCertLastResult(c, msg);
            Listener l = listener;
            if (l != null) l.onCertificateChanged();
        } catch (Throwable t) {
            String msg = "Failed: " + (t.getMessage() == null ? t.toString() : t.getMessage());
            Log.w(TAG, msg, t);
            log(msg);
            AppPrefs.setCertLastResult(c, msg);
        }
    }

    private static KeyPair accountKey(Context c) throws Exception {
        File priv = new File(dir(c), "account.key");
        File pub = new File(dir(c), "account.pub");
        if (priv.isFile() && pub.isFile()) {
            try {
                KeyFactory kf = KeyFactory.getInstance("EC");
                PublicKey pk = kf.generatePublic(new X509EncodedKeySpec(readAll(pub)));
                return new KeyPair(pk, loadKey(priv));
            } catch (Exception e) {
                Log.w(TAG, "account key unreadable, creating a new one", e);
            }
        }
        KeyPair kp = AcmeClient.newEcKeyPair();
        writeAtomically(priv, kp.getPrivate().getEncoded());
        writeAtomically(pub, kp.getPublic().getEncoded());
        return kp;
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            return b;
        }
    }

    private static void writeAtomically(File target, byte[] data) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(data);
            o.getFD().sync();
        }
        if (!tmp.renameTo(target)) throw new IOException("Cannot write " + target);
    }

    /** Parsing helper for tests. */
    static X509Certificate[] parseChain(String pem) throws Exception {
        Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        return certs.toArray(new X509Certificate[0]);
    }
}
