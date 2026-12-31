package com.digitalzombie.camstream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Date;
import java.util.Map;
import java.util.zip.ZipInputStream;

public class TimelapseAndHttpTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static void write(File f, int bytes) throws Exception {
        f.getParentFile().mkdirs();
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(new byte[bytes]);
        }
    }

    @Test
    public void storeListsSizesRenamesAndDeletes() throws Exception {
        TimelapseStore store = new TimelapseStore(tmp.newFolder("tl"));
        File s = store.createSession(new Date(0));
        write(new File(s, "frames/IMG_000001.jpg"), 100);
        write(new File(s, "frames/IMG_000002.jpg"), 50);
        write(new File(s, TimelapseStore.VIDEO_FILE), 400);

        JSONObject entry = store.list("").getJSONObject(0);
        assertEquals(2, entry.getInt("frames"));
        assertEquals(150, entry.getLong("imageBytes"));
        assertEquals(400, entry.getLong("videoBytes"));

        String renamed = store.rename(s.getName(), "Garden bloom 2026!");
        assertEquals("Garden_bloom_2026", renamed);
        assertTrue(new File(store.root(), "Garden_bloom_2026/frames/IMG_000001.jpg").isFile());

        File other = store.createSession(new Date(5000));
        try {
            store.rename(other.getName(), "Garden_bloom_2026");
            fail("collision must be rejected");
        } catch (java.io.IOException expected) {
            // ok
        }
        try {
            store.rename(other.getName(), "!!!");
            fail("empty name must be rejected");
        } catch (IllegalArgumentException expected) {
            // ok
        }

        assertTrue(store.delete("Garden_bloom_2026"));
        assertFalse(new File(store.root(), "Garden_bloom_2026").exists());
        assertFalse(store.delete("../etc"));
    }

    @Test
    public void zipContainsAllFrames() throws Exception {
        TimelapseStore store = new TimelapseStore(tmp.newFolder("tl2"));
        File s = store.createSession(new Date(0));
        write(new File(s, "frames/IMG_000001.jpg"), 10);
        write(new File(s, "frames/IMG_000002.jpg"), 10);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        store.writeZip(s.getName(), out);
        int entries = 0;
        try (ZipInputStream in = new ZipInputStream(new java.io.ByteArrayInputStream(out.toByteArray()))) {
            while (in.getNextEntry() != null) entries++;
        }
        assertEquals(2, entries);
    }

    @Test
    public void sessionNamesAreValidatedAgainstTraversal() {
        assertTrue(TimelapseStore.validName("20261231_120000"));
        assertFalse(TimelapseStore.validName("../x"));
        assertFalse(TimelapseStore.validName("a/b"));
        assertFalse(TimelapseStore.validName(""));
    }

    @Test
    public void timelapseTextAndTimeOverlaysAreIndependent() throws Exception {
        TimelapseConfig c = new TimelapseConfig();
        c.merge(new JSONObject().put("overlay", true).put("overlayText", "Garden").put("timeOverlay", false));
        assertEquals("Garden", c.customText());
        assertEquals("", c.timeTextFor(new Date(0)));

        c.merge(new JSONObject().put("overlay", false).put("timeOverlay", true).put("timeFormat", "date")
                .put("timePos", "tr").put("timeColor", "#FF0000"));
        assertEquals("", c.customText());
        assertEquals("1970-01-01", c.timeTextFor(new Date(0)).substring(0, 10));
        assertEquals("tr", c.timeStyle().pos);
        assertEquals("bl", c.overlayStyle().pos); // the text overlay keeps its own position
        assertEquals("#FF0000", c.timeStyle().color);
        assertEquals("#FFFFFF", c.overlayStyle().color);
    }

    @Test(expected = IllegalArgumentException.class)
    public void timelapseNeedsImagesOrVideo() throws Exception {
        new TimelapseConfig().merge(new JSONObject().put("images", false).put("video", false));
    }

    @Test
    public void queryStringsAreDecoded() {
        Map<String, String> q = HttpServer.parseQuery("text=Garage%20Cam+1&timelapse=%C3%9Cber&empty=");
        assertEquals("Garage Cam 1", q.get("text"));
        assertEquals("\u00DCber", q.get("timelapse"));
        assertEquals("", q.get("empty"));
        assertFalse(q.containsKey("stream"));
    }

    @Test
    public void mjpegSequenceNumbersSurviveReset() throws Exception {
        JpegHub hub = new JpegHub();
        hub.publish(new byte[]{1});
        hub.publish(new byte[]{2});
        long seen = hub.awaitNext(0, 100).seq;
        hub.reset();
        hub.publish(new byte[]{3});
        // a client that saw `seen` before the reset must still receive the next frame
        assertTrue(hub.awaitNext(seen, 100) != null);
    }

    @Test
    public void streamTitleIsSanitised() throws Exception {
        StreamSettings s = new StreamSettings();
        s.merge(new JSONObject().put("title", "  Garage\nCam  "));
        assertEquals("Garage Cam", s.title);
        s.merge(new JSONObject().put("title", "   "));
        assertEquals("CamStream", s.title);
    }

    @Test
    public void kasResponsesAreParsed() throws Exception {
        String xml = "<?xml version=\"1.0\"?><SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" "
                + "xmlns:SOAP-ENC=\"http://schemas.xmlsoap.org/soap/encoding/\" xmlns:ns2=\"http://xml.apache.org/xml-soap\">"
                + "<SOAP-ENV:Body><ns1:KasApiResponse xmlns:ns1=\"urn:xmethodsKasApi\"><return xsi:type=\"ns2:Map\">"
                + "<item><key xsi:type=\"xsd:string\">Response</key><value xsi:type=\"ns2:Map\">"
                + "<item><key>ReturnString</key><value xsi:type=\"xsd:string\">TRUE</value></item>"
                + "<item><key>ReturnInfo</key><value xsi:type=\"SOAP-ENC:Array\">"
                + "<item xsi:type=\"ns2:Map\"><item><key>domain_name</key><value xsi:type=\"xsd:string\">example.com</value></item></item>"
                + "</value></item></value></item></return></ns1:KasApiResponse></SOAP-ENV:Body></SOAP-ENV:Envelope>";
        Map<String, Object> r = KasClient.parse(xml.getBytes("UTF-8"));
        assertEquals("TRUE", r.get("ReturnString"));
        java.util.List<?> info = (java.util.List<?>) r.get("ReturnInfo");
        assertEquals(1, info.size());
        assertEquals("example.com", ((Map<?, ?>) info.get(0)).get("domain_name"));
    }

    @Test
    public void kasFaultsBecomeExceptions() {
        String xml = "<Envelope xmlns=\"http://schemas.xmlsoap.org/soap/envelope/\"><Body><Fault><faultstring>flood_protection</faultstring>"
                + "<detail>1.5</detail></Fault></Body></Envelope>";
        try {
            KasClient.parse(xml.getBytes());
            fail("fault expected");
        } catch (KasClient.KasApiException e) {
            assertEquals("flood_protection", e.code);
            assertEquals("1.5", e.detail);
        }
    }

    @Test
    public void kasRecordNames() {
        assertEquals("_acme-challenge.cam1", KasClient.recordName("_acme-challenge.cam1.example.com", "example.com"));
        assertEquals("_acme-challenge", KasClient.recordName("_acme-challenge.example.com.", "example.com"));
        assertEquals("", KasClient.recordName("example.com", "example.com"));
    }
}
