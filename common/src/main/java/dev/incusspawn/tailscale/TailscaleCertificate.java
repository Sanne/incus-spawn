package dev.incusspawn.tailscale;

import dev.incusspawn.DerEncoder;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * The host's Tailscale certificate and its key, held in memory alone: isx never writes the key to
 * disk, tailscaled keeps the cached copy, and isx asks again after a restart and before expiry.
 *
 * @param key   the private key
 * @param chain the leaf first, then its issuers as tailscaled sent them
 */
public record TailscaleCertificate(PrivateKey key, List<X509Certificate> chain) {

    // ASN.1 id-ecPublicKey (1.2.840.10045.2.1), the algorithm of a PKCS#8-wrapped EC key.
    private static final byte[] EC_PUBLIC_KEY_OID =
            {0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01};

    public TailscaleCertificate {
        chain = List.copyOf(chain);
        if (chain.isEmpty()) throw new IllegalArgumentException("no certificate");
    }

    public X509Certificate leaf() { return chain.getFirst(); }

    public Instant notAfter() { return leaf().getNotAfter().toInstant(); }

    /**
     * Whether isx should ask tailscaled again: past two thirds of the certificate's life, the point
     * at which tailscaled itself renews it.
     */
    public boolean refreshDue(Instant now) {
        var notBefore = leaf().getNotBefore().toInstant();
        var notAfter = notAfter();
        var renewAt = notBefore.plus(java.time.Duration.between(notBefore, notAfter).multipliedBy(2).dividedBy(3));
        return !now.isBefore(renewAt);
    }

    /** Hides the key: a record's own {@code toString} would print nothing secret, but say so. */
    @Override
    public String toString() {
        return "TailscaleCertificate[" + leaf().getSubjectX500Principal() + ", until " + notAfter() + "]";
    }

    /**
     * Reads what {@code cert/<domain>?type=pair} answers: the key's PEM, then the certificates'.
     * The key may be SEC1 ({@code EC PRIVATE KEY}, what tailscaled writes) or PKCS#8.
     */
    static TailscaleCertificate fromPemPair(byte[] pair) throws GeneralSecurityException {
        var text = new String(pair, StandardCharsets.US_ASCII);
        PrivateKey key = null;
        var certs = new ArrayList<X509Certificate>();
        var factory = CertificateFactory.getInstance("X.509");
        int at = 0;
        while (true) {
            int begin = text.indexOf("-----BEGIN ", at);
            if (begin < 0) break;
            int typeEnd = text.indexOf("-----", begin + 11);
            if (typeEnd < 0) throw new GeneralSecurityException("unterminated PEM header");
            var type = text.substring(begin + 11, typeEnd);
            var endMarker = "-----END " + type + "-----";
            int end = text.indexOf(endMarker, typeEnd);
            if (end < 0) throw new GeneralSecurityException("unterminated PEM block " + type);
            var der = Base64.getMimeDecoder().decode(text.substring(typeEnd + 5, end));
            at = end + endMarker.length();
            switch (type) {
                case "CERTIFICATE" -> certs.add((X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der)));
                case "EC PRIVATE KEY" -> key = onlyKey(key, KeyFactory.getInstance("EC")
                        .generatePrivate(new PKCS8EncodedKeySpec(sec1ToPkcs8(der))));
                case "PRIVATE KEY" -> key = onlyKey(key, pkcs8(der));
                default -> throw new GeneralSecurityException("unexpected PEM block " + type);
            }
        }
        if (key == null) throw new GeneralSecurityException("no private key in tailscaled's answer");
        if (certs.isEmpty()) throw new GeneralSecurityException("no certificate in tailscaled's answer");
        return new TailscaleCertificate(key, certs);
    }

    private static PrivateKey onlyKey(PrivateKey existing, PrivateKey key) throws GeneralSecurityException {
        if (existing != null) throw new GeneralSecurityException("more than one private key in tailscaled's answer");
        return key;
    }

    private static PrivateKey pkcs8(byte[] der) throws GeneralSecurityException {
        var spec = new PKCS8EncodedKeySpec(der);
        for (var algorithm : List.of("EC", "RSA", "Ed25519")) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec);
            } catch (GeneralSecurityException notThisOne) {
                // try the next
            }
        }
        throw new GeneralSecurityException("unsupported private key");
    }

    /**
     * RFC 5915's ECPrivateKey wrapped as PKCS#8, its curve taken from its own {@code [0]}
     * parameters, which Go's {@code x509.MarshalECPrivateKey} always writes.
     */
    static byte[] sec1ToPkcs8(byte[] sec1) throws GeneralSecurityException {
        var outer = new Der(sec1, 0);
        if (outer.tag != 0x30) throw new GeneralSecurityException("EC key is not a sequence");
        int at = outer.contentStart;
        byte[] curve = null;
        while (at < outer.end) {
            var field = new Der(sec1, at);
            if (field.tag == (byte) 0xa0) {
                var oid = new Der(sec1, field.contentStart);
                if (oid.tag != 0x06) throw new GeneralSecurityException("EC key's curve is not an OID");
                curve = java.util.Arrays.copyOfRange(sec1, field.contentStart, oid.end);
            }
            at = field.end;
        }
        if (curve == null) throw new GeneralSecurityException("EC key names no curve");
        var algorithm = DerEncoder.derSequence(DerEncoder.concat(EC_PUBLIC_KEY_OID, curve));
        return DerEncoder.derSequence(DerEncoder.concat(
                DerEncoder.derInteger(java.math.BigInteger.ZERO), algorithm, DerEncoder.derOctetString(sec1)));
    }

    /** One DER element's tag and bounds, definite lengths only. */
    private static final class Der {
        final byte tag;
        final int contentStart;
        final int end;

        Der(byte[] data, int at) throws GeneralSecurityException {
            if (at + 2 > data.length) throw new GeneralSecurityException("truncated DER");
            tag = data[at];
            int len = data[at + 1] & 0xff;
            int pos = at + 2;
            if (len >= 0x80) {
                int bytes = len & 0x7f;
                if (bytes == 0 || bytes > 3 || pos + bytes > data.length) throw new GeneralSecurityException("bad DER length");
                len = 0;
                for (int i = 0; i < bytes; i++) len = (len << 8) | (data[pos++] & 0xff);
            }
            contentStart = pos;
            end = pos + len;
            if (end > data.length) throw new GeneralSecurityException("truncated DER");
        }
    }
}
