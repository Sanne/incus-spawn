package dev.incusspawn.incus;

import java.util.Optional;

/**
 * The bridge's address, read at most once for one flow: {@code isx shell}'s preparation and a
 * branch each ask it in the proxy's health check, the subnet conflict check, resolv.conf and the
 * branch's configuration, and each of those used to read the bridge itself. Read when first asked,
 * so a flow that needs none of them (an airgapped one) reads nothing. Only a successful read is
 * kept: a failed one is thrown to its asker and the next asker reads again, so a transient failure
 * that an early step absorbs (the health check, the subnet check) does not fail a later step, such
 * as a branch's configuration after its copy, whose own read would have succeeded.
 */
public final class BridgeRead {

    private final IncusClient incus;
    private Optional<BridgeAddress> address;

    private BridgeRead(IncusClient incus) {
        this.incus = incus;
    }

    /** A read of {@code incus}'s bridge, made when first asked. */
    public static BridgeRead of(IncusClient incus) {
        return new BridgeRead(incus);
    }

    /** {@link BridgeAddress#read}, made once it has succeeded; a failure is read again by the next asker. */
    public synchronized Optional<BridgeAddress> address() {
        if (address == null) address = BridgeAddress.read(incus);
        return address;
    }

    /** {@link BridgeAddress#require}, from the one read. */
    public BridgeAddress require() {
        return address().orElseThrow(() ->
                new IncusException("Bridge " + BridgeAddress.BRIDGE + " has no ipv4.address configured"));
    }
}
