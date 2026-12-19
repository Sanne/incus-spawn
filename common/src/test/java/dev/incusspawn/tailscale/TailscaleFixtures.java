package dev.incusspawn.tailscale;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;

import static dev.incusspawn.DerEncoder.*;

/** tailscaled's answers, as its LocalAPI words them. */
final class TailscaleFixtures {

    static final String HOST = "host.tail1234.ts.net";
    static final long OWNER = 42;

    private TailscaleFixtures() {}

    /** The host's status: {@code Running}, owned by user 42, HTTPS on unless {@code https} is false. */
    static String status(String backendState, long owner, String tags, boolean https) {
        return """
                {"Version":"1.99.0","BackendState":"%s",
                 "TailscaleIPs":["100.101.102.103","fd7a:115c:a1e0::1"],
                 "Self":{"ID":"nSELF","NodeID":11,"HostName":"host","DNSName":"%s.","UserID":%d,%s
                         "TailscaleIPs":["100.101.102.103","fd7a:115c:a1e0::1"]},
                 "User":{"42":{"ID":42,"LoginName":"owner@example.com","DisplayName":"Owner"}},
                 "CertDomains":%s}
                """.formatted(backendState, HOST, owner, tags == null ? "" : "\"Tags\":[\"" + tags + "\"],",
                https ? "[\"" + HOST + "\"]" : "null");
    }

    static String status() {
        return status("Running", OWNER, null, true);
    }

    /** A whois answer for a node. */
    static String whois(String stableId, long nodeId, long user, long sharer, String tag) {
        return """
                {"Node":{"ID":%d,"StableID":"%s","Name":"phone.tail1234.ts.net.","User":%d,%s%s
                         "Addresses":["100.64.0.2/32"]},
                 "UserProfile":{"ID":%d,"LoginName":"someone@example.com"},
                 "CapMap":null}
                """.formatted(nodeId, stableId, user, sharer == 0 ? "" : "\"Sharer\":" + sharer + ",",
                tag == null ? "" : "\"Tags\":[\"" + tag + "\"],", user);
    }

    /**
     * What {@code cert/<domain>?type=pair} answers: an {@code EC PRIVATE KEY} on P-384, as tailscaled
     * writes it, then a certificate for the name valid from {@code notBefore} to {@code notAfter}.
     */
    static String pemPair(Date notBefore, Date notAfter) throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp384r1"));
        var keys = generator.generateKeyPair();
        var subject = derDistinguishedName(HOST);
        var tbs = derSequence(concat(
                derExplicit(0, derInteger(BigInteger.valueOf(2))),
                derInteger(new BigInteger(64, new SecureRandom())),
                sha384WithEcdsaAid(),
                subject,
                derSequence(concat(derUtcTime(notBefore), derUtcTime(notAfter))),
                subject,
                keys.getPublic().getEncoded()));
        var signature = Signature.getInstance("SHA384withECDSA");
        signature.initSign(keys.getPrivate());
        signature.update(tbs);
        var cert = derSequence(concat(tbs, sha384WithEcdsaAid(), derBitString(signature.sign())));
        return toPem("EC PRIVATE KEY", sec1((ECPrivateKey) keys.getPrivate())) + toPem("CERTIFICATE", cert);
    }

    static String pemPair() throws Exception {
        var now = System.currentTimeMillis();
        return pemPair(new Date(now - 86_400_000L), new Date(now + 89L * 86_400_000L));
    }

    // RFC 5915's ECPrivateKey with its curve in [0], as Go's x509.MarshalECPrivateKey writes it.
    private static byte[] sec1(ECPrivateKey key) {
        var secp384r1 = new byte[]{0x06, 0x05, 0x2b, (byte) 0x81, 0x04, 0x00, 0x22};
        var s = key.getS().toByteArray();
        if (s[0] == 0) s = java.util.Arrays.copyOfRange(s, 1, s.length);
        var padded = new byte[48];
        System.arraycopy(s, 0, padded, 48 - s.length, s.length);
        return derSequence(concat(derInteger(BigInteger.ONE), derOctetString(padded), derExplicit(0, secp384r1)));
    }
}
