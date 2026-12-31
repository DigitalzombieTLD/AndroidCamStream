package com.digitalzombie.camstream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class CoreLogicTest {
    @Test
    public void splitsNalsWithThreeAndFourByteStartCodes() {
        byte[] d = {0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 9, 9};
        List<int[]> nals = H264Util.findNals(d, 0, d.length);
        assertEquals(3, nals.size());
        assertEquals(0x67, d[nals.get(0)[0]]);
        assertEquals(3, nals.get(0)[1]);
        assertEquals(2, nals.get(1)[1]); // trailing zero before the next start code is stripped
        assertEquals(3, nals.get(2)[1]);
    }

    @Test
    public void rotatesAndMirrorsNv21() {
        // Y plane 4x2 = 0..7, one chroma row of two V/U pairs
        byte[] src = {0, 1, 2, 3, 4, 5, 6, 7, 10, 11, 20, 21};
        byte[] dst = new byte[12];

        YuvUtil.rotate(src, 4, 2, 90, false, dst);
        assertArrayEquals(new byte[]{4, 0, 5, 1, 6, 2, 7, 3, 10, 11, 20, 21}, dst);

        YuvUtil.rotate(src, 4, 2, 180, false, dst);
        assertArrayEquals(new byte[]{7, 6, 5, 4, 3, 2, 1, 0, 20, 21, 10, 11}, dst);

        YuvUtil.rotate(src, 4, 2, 0, true, dst);
        assertArrayEquals(new byte[]{3, 2, 1, 0, 7, 6, 5, 4, 20, 21, 10, 11}, dst);
    }

    @Test
    public void aacConfigFor44100Mono() {
        assertEquals("1208", AacConfig.hex(44100, 1));
    }

    @Test
    public void basicAuth() {
        Auth a = new Auth();
        assertTrue(a.check(null)); // disabled while no password is set
        a.set("admin", "secret");
        assertTrue(a.check("Basic YWRtaW46c2VjcmV0"));
        assertFalse(a.check("Basic YWRtaW46d3Jvbmc="));
        assertFalse(a.check(null));
    }
}
