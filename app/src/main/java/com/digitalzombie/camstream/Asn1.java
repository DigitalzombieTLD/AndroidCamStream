package com.digitalzombie.camstream;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;

/** Just enough DER encoding to build a PKCS#10 certificate signing request with an EC key. */
final class Asn1 {
    private Asn1() {}

    static byte[] tlv(int tag, byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) len += p.length;
        ByteArrayOutputStream o = new ByteArrayOutputStream(len + 6);
        o.write(tag);
        if (len < 128) {
            o.write(len);
        } else if (len < 256) {
            o.write(0x81);
            o.write(len);
        } else {
            o.write(0x82);
            o.write(len >> 8);
            o.write(len & 0xFF);
        }
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    static byte[] sequence(byte[]... parts) {
        return tlv(0x30, parts);
    }

    static byte[] set(byte[]... parts) {
        return tlv(0x31, parts);
    }

    static byte[] oid(int... arcs) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            int n = 1;
            for (int t = v >> 7; t > 0; t >>= 7) n++;
            for (int k = n - 1; k >= 0; k--) {
                int b = (v >> (7 * k)) & 0x7F;
                o.write(k > 0 ? b | 0x80 : b);
            }
        }
        return tlv(0x06, o.toByteArray());
    }

    static byte[] utf8(String s) {
        return tlv(0x0C, s.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] integer(int v) {
        return tlv(0x02, new byte[]{(byte) v});
    }

    static byte[] octetString(byte[] d) {
        return tlv(0x04, d);
    }

    static byte[] bitString(byte[] d) {
        byte[] withPad = new byte[d.length + 1];
        System.arraycopy(d, 0, withPad, 1, d.length);
        return tlv(0x03, withPad);
    }

    /** PKCS#10 CSR for {@code domain} (CN + subjectAltName), signed with ECDSA/SHA-256. */
    static byte[] buildCsr(String domain, PublicKey publicKey, PrivateKey privateKey) throws Exception {
        byte[] name = sequence(set(sequence(oid(2, 5, 4, 3), utf8(domain))));
        byte[] san = sequence(tlv(0x82, domain.getBytes(StandardCharsets.US_ASCII))); // dNSName
        byte[] extensions = sequence(sequence(oid(2, 5, 29, 17), octetString(san)));
        byte[] extensionRequest = sequence(oid(1, 2, 840, 113549, 1, 9, 14), set(extensions));
        byte[] attributes = tlv(0xA0, extensionRequest);
        byte[] info = sequence(integer(0), name, publicKey.getEncoded(), attributes);

        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(privateKey);
        sig.update(info);
        byte[] signature = sig.sign();

        byte[] algorithm = sequence(oid(1, 2, 840, 10045, 4, 3, 2));
        return sequence(info, algorithm, bitString(signature));
    }
}
