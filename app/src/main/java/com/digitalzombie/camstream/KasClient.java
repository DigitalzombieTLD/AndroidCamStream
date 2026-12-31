package com.digitalzombie.camstream;

import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Minimal client for the All-Inkl KAS SOAP API (DNS records only).
 * Java port of the client in https://github.com/mobilandi/certbot-dns-kas (MIT, (c) 2025 Andreas Biesel).
 */
final class KasClient {
    static final String DEFAULT_ENDPOINT = "https://kasapi.kasserver.com/soap/KasApi.php";
    private static final String SOAP_ACTION = "urn:xmethodsKasApi#KasApi";
    private static final String XSI = "http://www.w3.org/2001/XMLSchema-instance";

    static final class KasApiException extends IOException {
        final String code;
        final String detail;

        KasApiException(String code, String detail) {
            super(detail == null || detail.isEmpty() ? code : code + " (" + detail + ")");
            this.code = code;
            this.detail = detail;
        }
    }

    private final String endpoint;
    private final String user;
    private final String password;
    private final SSLSocketFactory sslFactory; // only set by tests
    private double floodDelaySeconds;
    private List<Map<String, Object>> domainsCache;

    KasClient(String endpoint, String user, String password, SSLSocketFactory sslFactory) {
        this.endpoint = endpoint;
        this.user = user;
        this.password = password;
        this.sslFactory = sslFactory;
    }

    // ------------------------------------------------------------------ high level

    List<Map<String, Object>> getDomains() throws IOException {
        if (domainsCache == null) {
            Object info = request("get_domains", new JSONObject()).get("ReturnInfo");
            domainsCache = asRecordList(info);
        }
        return domainsCache;
    }

    List<Map<String, Object>> getDnsRecords(String zone) throws IOException {
        Object info = request("get_dns_settings", params("zone_host", withDot(zone))).get("ReturnInfo");
        return asRecordList(info);
    }

    void addTxtRecord(String zone, String recordName, String recordData) throws IOException {
        JSONObject p = params("zone_host", withDot(zone));
        try {
            p.put("record_name", recordName);
            p.put("record_type", "TXT");
            p.put("record_data", recordData);
            p.put("record_aux", "0");
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
        request("add_dns_settings", p);
    }

    void deleteRecord(String recordId) throws IOException {
        request("delete_dns_settings", params("record_id", recordId));
    }

    /** The longest hosted domain that is a suffix of the FQDN (works for any TLD depth). */
    String resolveZone(String fqdn) throws IOException {
        String name = stripDot(fqdn);
        String best = null;
        for (Map<String, Object> d : getDomains()) {
            Object dn = d.get("domain_name");
            String zone = dn == null ? "" : stripDot(String.valueOf(dn));
            if (zone.isEmpty()) continue;
            if ((name.equals(zone) || name.endsWith("." + zone)) && (best == null || zone.length() > best.length())) {
                best = zone;
            }
        }
        if (best == null) throw new KasApiException("zone_not_found", "no hosted KAS domain matches '" + fqdn + "'");
        return best;
    }

    static String recordName(String fqdn, String zone) {
        String name = stripDot(fqdn);
        String z = stripDot(zone);
        if (name.equals(z)) return "";
        return name.endsWith("." + z) ? name.substring(0, name.length() - z.length() - 1) : name;
    }

    /** Creates the TXT record unless an identical one already exists; returns the record id if known. */
    String presentTxt(String fqdn, String value) throws IOException {
        String zone = resolveZone(fqdn);
        String name = recordName(fqdn, zone);
        for (Map<String, Object> r : getDnsRecords(zone)) {
            if (matches(r, name, value)) return String.valueOf(r.get("record_id"));
        }
        addTxtRecord(zone, name, value);
        for (Map<String, Object> r : getDnsRecords(zone)) {
            if (matches(r, name, value)) return String.valueOf(r.get("record_id"));
        }
        return null;
    }

    /** Deletes the TXT record created by {@link #presentTxt}. Never throws. */
    void cleanupTxt(String fqdn, String value) {
        try {
            String zone = resolveZone(fqdn);
            String name = recordName(fqdn, zone);
            for (Map<String, Object> r : getDnsRecords(zone)) {
                if (matches(r, name, value)) {
                    deleteRecord(String.valueOf(r.get("record_id")));
                    return;
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w("KasClient", "could not delete TXT record", e);
        }
    }

    private static boolean matches(Map<String, Object> r, String name, String value) {
        return name.equals(String.valueOf(r.get("record_name")))
                && "TXT".equals(String.valueOf(r.get("record_type")))
                && value.equals(String.valueOf(r.get("record_data")));
    }

    // ------------------------------------------------------------------ transport

    private static JSONObject params(String k, String v) {
        try {
            return new JSONObject().put(k, v);
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> request(String type, JSONObject params) throws IOException {
        String payload;
        try {
            payload = new JSONObject()
                    .put("KasUser", user)
                    .put("KasAuthType", "plain")
                    .put("KasAuthData", password)
                    .put("KasRequestType", type)
                    .put("KasRequestParams", params)
                    .toString();
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
        String envelope = "<?xml version='1.0' encoding='utf-8'?>"
                + "<soap-env:Envelope xmlns:soap-env=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                + "<soap-env:Body><ns0:KasApi xmlns:ns0=\"urn:xmethodsKasApi\"><Params>"
                + xmlEscape(payload) + "</Params></ns0:KasApi></soap-env:Body></soap-env:Envelope>";
        byte[] body = envelope.getBytes(StandardCharsets.UTF_8);

        int floodAttempts = 0;
        while (true) {
            if (floodDelaySeconds > 0) sleep((long) (floodDelaySeconds * 1000));
            byte[] response = post(body);
            Map<String, Object> parsed;
            try {
                parsed = parse(response);
            } catch (KasApiException e) {
                if (e.code.equals("flood_protection") && floodAttempts < 5) {
                    floodAttempts++;
                    double wait = Math.ceil(toDouble(e.detail, 1.0));
                    Log.i("KasClient", "KAS flood protection, retrying in " + wait + " s");
                    sleep((long) (wait * 1000));
                    continue;
                }
                throw e;
            }
            floodDelaySeconds = toDouble(parsed.get("KasFloodDelay"), floodDelaySeconds);
            Object rs = parsed.get("ReturnString");
            if (rs != null && !"TRUE".equals(String.valueOf(rs))) throw new KasApiException("api_error", String.valueOf(rs));
            return parsed;
        }
    }

    private byte[] post(byte[] body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(endpoint).openConnection();
        if (sslFactory != null && c instanceof HttpsURLConnection) {
            ((HttpsURLConnection) c).setSSLSocketFactory(sslFactory);
        }
        try {
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml; charset=utf-8");
            c.setRequestProperty("SOAPAction", "\"" + SOAP_ACTION + "\"");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream(); // faults come with HTTP 500
            if (in == null) throw new KasApiException("request_failed", "HTTP " + code);
            try (InputStream i = in) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = i.read(buf)) > 0) bo.write(buf, 0, n);
                return bo.toByteArray();
            }
        } catch (KasApiException e) {
            throw e;
        } catch (IOException e) {
            throw new KasApiException("request_failed", e.getMessage());
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ response parsing

    static Map<String, Object> parse(byte[] content) throws KasApiException {
        Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            try {
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception ignored) {
                // not supported by every parser implementation
            }
            doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(content));
        } catch (Exception e) {
            throw new KasApiException("invalid_response", e.getMessage());
        }
        Element root = doc.getDocumentElement();

        Element fault = findLocal(root, "Fault");
        if (fault != null) {
            String code = textOf(findLocal(fault, "faultstring"));
            String detail = textOf(findLocal(fault, "detail"));
            throw new KasApiException(code == null || code.isEmpty() ? "unknown_fault" : code, detail);
        }
        Element ret = findLocal(root, "return");
        if (ret == null) throw new KasApiException("invalid_response", "no <return> element in KAS response");
        Object parsed = parseValue(ret);
        Object response = parsed instanceof Map ? ((Map<?, ?>) parsed).get("Response") : null;
        if (!(response instanceof Map)) throw new KasApiException("invalid_response", "missing Response map");
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) response;
        return result;
    }

    private static Object parseValue(Element el) {
        String type = el.getAttributeNS(XSI, "type");
        type = type.substring(type.lastIndexOf(':') + 1);
        if (type.equals("Map")) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Element item : children(el, "item")) {
                Element key = firstChild(item, "key");
                Element val = firstChild(item, "value");
                if (key == null) continue;
                m.put(textOf(key) == null ? "" : textOf(key), val == null ? null : parseValue(val));
            }
            return m;
        }
        if (type.equals("Array")) {
            List<Object> l = new ArrayList<>();
            for (Element item : children(el, "item")) l.add(parseValue(item));
            return l;
        }
        String t = el.getTextContent();
        return t == null ? "" : t;
    }

    private static List<Element> children(Element parent, String local) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && local.equals(localName((Element) n))) out.add((Element) n);
        }
        return out;
    }

    private static Element firstChild(Element parent, String local) {
        List<Element> l = children(parent, local);
        return l.isEmpty() ? null : l.get(0);
    }

    private static Element findLocal(Element root, String local) {
        if (local.equals(localName(root))) return root;
        for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element) {
                Element found = findLocal((Element) n, local);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String localName(Element e) {
        String n = e.getLocalName();
        if (n == null) {
            n = e.getTagName();
            n = n.substring(n.lastIndexOf(':') + 1);
        }
        return n;
    }

    private static String textOf(Element e) {
        return e == null ? null : e.getTextContent();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asRecordList(Object info) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (info instanceof List) {
            for (Object o : (List<Object>) info) if (o instanceof Map) out.add((Map<String, Object>) o);
        }
        return out;
    }

    private static String xmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String withDot(String zone) {
        return stripDot(zone) + ".";
    }

    private static String stripDot(String s) {
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static double toDouble(Object v, double def) {
        try {
            return v == null ? def : Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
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
