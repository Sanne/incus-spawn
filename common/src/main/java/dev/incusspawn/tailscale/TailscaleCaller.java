package dev.incusspawn.tailscale;

import java.util.List;

/**
 * The node behind a calling address, as the host's Tailscale answers {@code whois}.
 *
 * @param stableId  the node's stable ID
 * @param nodeId    the node's numeric ID
 * @param userId    the user the node belongs to; for a tagged node, Tailscale's placeholder user
 * @param sharerId  the user who shared the node into this tailnet, 0 when it was not shared
 * @param userLogin that user's login name, or empty
 * @param tags      the node's ACL tags; a tagged node belongs to no person
 */
public record TailscaleCaller(String stableId, long nodeId, long userId, long sharerId,
                              String userLogin, List<String> tags) {

    public TailscaleCaller {
        stableId = stableId == null ? "" : stableId;
        userLogin = userLogin == null ? "" : userLogin;
        tags = List.copyOf(tags);
    }
}
