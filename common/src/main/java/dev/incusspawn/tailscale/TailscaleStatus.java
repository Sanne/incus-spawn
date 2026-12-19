package dev.incusspawn.tailscale;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.List;

/**
 * What the host's Tailscale says about this computer's own node.
 *
 * <p>Both address families are kept: the MagicDNS name resolves to both, so a listener on IPv4
 * alone refuses a client that tries IPv6 first.
 *
 * @param running      the backend is {@code Running} on a tailnet
 * @param addresses    the node's Tailscale addresses, IPv4 and IPv6
 * @param dnsName      the node's MagicDNS name without its trailing dot, or empty
 * @param selfStableId the node's stable ID, which a caller's must differ from
 * @param selfNodeId   the node's numeric ID, which a caller's must differ from
 * @param ownerUserId  the user who owns the node, 0 when none does
 * @param ownerLogin   that user's login name, or empty
 * @param tagged       the node carries ACL tags, so it is owned by its tags and by no user
 * @param certDomains  the names the tailnet will issue a certificate for; empty while HTTPS is off
 */
public record TailscaleStatus(boolean running, List<InetAddress> addresses, String dnsName,
                              String selfStableId, long selfNodeId, long ownerUserId,
                              String ownerLogin, boolean tagged, List<String> certDomains) {

    public TailscaleStatus {
        addresses = List.copyOf(addresses);
        certDomains = List.copyOf(certDomains);
        dnsName = dnsName == null ? "" : dnsName;
        selfStableId = selfStableId == null ? "" : selfStableId;
        ownerLogin = ownerLogin == null ? "" : ownerLogin;
    }

    /** The node's IPv4 addresses. */
    public List<InetAddress> ipv4() {
        return addresses.stream().filter(a -> a instanceof Inet4Address).toList();
    }

    /** The node's IPv6 addresses. */
    public List<InetAddress> ipv6() {
        return addresses.stream().filter(a -> a instanceof Inet6Address).toList();
    }

    /** A user owns the node: it is not tagged, and it names a user. */
    public boolean ownedByUser() {
        return !tagged && ownerUserId != 0;
    }

    /** The tailnet will issue a certificate for this node's own name. */
    public boolean httpsEnabled() {
        return !dnsName.isEmpty() && certDomains.contains(dnsName);
    }
}
