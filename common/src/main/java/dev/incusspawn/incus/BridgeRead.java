package dev.incusspawn.incus;

import java.util.Optional;

/**
 * The bridge's address, read at most once for one flow: {@code isx shell}'s preparation and a
 * branch each ask it in the proxy's health check, the subnet conflict check, resolv.conf and the
 * branch's configuration, and each of those used to read the bridge itself. Read when first asked,
 * so a flow that needs none of them (an airgapped one) reads nothing; a failed read is kept and
 * thrown again to every asker, as each of their own reads would have failed.
 */
public final class BridgeRead {

    private final IncusClient incus;
    private Optional<BridgeAddress> address;
    private RuntimeException failure;

    private BridgeRead(IncusClient incus) {
        this.incus = incus;
    }

    /** A read of {@code incus}'s bridge, made when first asked. */
    public static BridgeRead of(IncusClient incus) {
        return new BridgeRead(incus);
    }

    /** {@link BridgeAddress#read}, made once. */
    public synchronized Optional<BridgeAddress> address() {
        if (address == null && failure == null) {
            try {
                address = BridgeAddress.read(incus);
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
        return address;
    }

    /** {@link BridgeAddress#require}, from the one read. */
    public BridgeAddress require() {
        return address().orElseThrow(() ->
                new IncusException("Bridge " + BridgeAddress.BRIDGE + " has no ipv4.address configured"));
    }
}
