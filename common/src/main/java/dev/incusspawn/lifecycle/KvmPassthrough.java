package dev.incusspawn.lifecycle;

import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.InstanceUpdate;
import dev.incusspawn.incus.Metadata;

import java.util.List;
import java.util.function.Predicate;

public final class KvmPassthrough {

    private static final List<String> DEVICES = List.of("kvm", "vhost-vsock");

    private KvmPassthrough() {}

    private static final HostShare KVM = HostShare.withAny("a node to run VMs with, which holds nothing of the host's or another instance's");

    /** Apart from {@link #KVM}: vsock addresses (CIDs) are the whole host's, so this node does reach past the instance. */
    private static final HostShare VHOST_VSOCK = HostShare.withAny("not a safe share: a VM run with it can"
            + " connect to the host's vsock listeners and take a CID another VM would use, so BranchFlow.defaultsFor gives an"
            + " untrusted source's branch KVM only when a person asks for it (#3859)");

    /**
     * Add the host's KVM to {@code update}, the branch's one write (#3375).
     *
     * @return why it could not, for the caller to warn of as one warning with what it does
     *         instead (#1690); null when it could
     */
    static Unavailable addKvm(InstanceUpdate update, Predicate<String> exists) {
        var problem = kvmProblem(exists);
        if (problem != null) return problem;
        update.replaceDevice("kvm", KVM, java.util.Map.of(
                        "type", "unix-char",
                        "source", "/dev/kvm",
                        "path", "/dev/kvm"))
                .config(Metadata.KVM_ENABLED, "true");
        if (exists.test("/dev/vhost-vsock")) {
            update.replaceDevice("vhost-vsock", VHOST_VSOCK, java.util.Map.of(
                    "type", "unix-char",
                    "source", "/dev/vhost-vsock",
                    "path", "/dev/vhost-vsock"));
        } else {
            update.removeDevice("vhost-vsock");
        }
        return null;
    }

    /** Why KVM cannot be passed through on a host where {@code exists} says which paths exist, or null when it can. */
    static Unavailable kvmProblem(Predicate<String> exists) {
        if (exists.test("/dev/kvm")) return null;
        var onAVm = exists.test("/sys/hypervisor") || exists.test("/proc/xen");
        // Two lines each, short enough for a terminal, the command on its own
        return onAVm
                ? new Unavailable("/dev/kvm not found on the host.",
                        "This host appears to be a VM: enable nested virtualization on the hypervisor,",
                        "then verify /dev/kvm is present before using --kvm.")
                : new Unavailable("/dev/kvm not found on the host.",
                        "Ensure your CPU supports hardware virtualization (VT-x/AMD-V) and load the kvm module:",
                        "sudo modprobe kvm_intel  (or kvm_amd)");
    }

    /**
     * Add to {@code update} the removal of KVM passthrough an instance inherited, given its
     * current state. Contributes nothing when there is none, so an instance without KVM devices
     * costs no device rewrite.
     */
    public static void removeKvm(JqValue instance, InstanceUpdate update) {
        for (var device : DEVICES) {
            if (instance.path("devices").has(device)) update.removeDevice(device);
        }
        if (instance.path("config").has(Metadata.KVM_ENABLED)) update.unset(Metadata.KVM_ENABLED);
    }
}
