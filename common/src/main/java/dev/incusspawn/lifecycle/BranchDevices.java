package dev.incusspawn.lifecycle;

import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceUpdate;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

/**
 * The devices a branch is given before its first start, planned into the one write of
 * {@link InstanceLifecycle#configureBranch} (#3375): its template's host resources and zmx
 * sessions, KVM passthrough and the {@code --inbox} directory. Each was a settings write of its
 * own after that one, about 10 ms each on the interactive path.
 *
 * @param fromBuild      whether the template's host resources and zmx device are attached, as
 *                       its build and the copy's read record them
 * @param inbox          the {@code --inbox} directory, or null for none, its source's included
 * @param hostPathExists which host paths exist, for KVM passthrough
 * @param zmxDirs        where the zmx device's directory and links go; null for the host's own
 */
public record BranchDevices(boolean fromBuild, Path inbox, Predicate<String> hostPathExists,
                            ZmxSocketForward.HostDirs zmxDirs) {

    public BranchDevices(boolean fromBuild, Path inbox, Predicate<String> hostPathExists) {
        this(fromBuild, inbox, hostPathExists, null);
    }

    /** No devices: what a caller that adds none of them asks for. */
    public static final BranchDevices NONE = new BranchDevices(false, null, path -> false);

    /**
     * Add to {@code update} the devices of the branch {@code instance} reads, the write's own
     * read. Nothing is reported or written on the host's side but the zmx directory, made private
     * when missing: a write retried after a conflict plans again from its new read.
     *
     * @param kvm whether KVM passthrough is asked for
     * @return what to report and link once the write is made, in order
     */
    List<Runnable> plan(InstanceName name, JqValue instance, boolean kvm, InstanceUpdate update) {
        var after = new ArrayList<Runnable>();
        var machineType = IncusClient.machineType(instance);
        if (fromBuild) {
            var hostResources = HostResourceSetup.deserialize(
                    instance.path("config").path(Metadata.HOST_RESOURCES).asText(""));
            if (!hostResources.isEmpty()) {
                var reports = HostResourceSetup.planForInstance(name, hostResources, machineType, instance, update);
                after.add(() -> BuildOutput.step("Applying host resources."));
                after.addAll(reports);
            }
            var buildSource = instance.path("config").path(Metadata.BUILD_SOURCE).asText("");
            var zmx = zmxDirs == null ? ZmxSocketForward.planIfShared(name, machineType, buildSource, update)
                    : ZmxSocketForward.planIfShared(name, machineType, buildSource, zmxDirs, update);
            if (zmx != null) after.add(zmx);
        }
        if (kvm) {
            var whyNot = KvmPassthrough.addKvm(update, hostPathExists);
            after.add(whyNot == null
                    ? () -> BuildOutput.step("Enabling KVM passthrough.")
                    : () -> whyNot.warn(BuildOutput.bound(), "Continuing without KVM, so VMs inside this instance will not start."));
        }
        var dropped = dropSourcesInbox(name, instance, update);
        if (inbox != null) after.add(planInbox(update));
        else if (dropped != null) after.add(dropped);
        return after;
    }

    /**
     * Take off the copy the inbox its source was given, and the remembered source of one that was
     * missing ({@link Metadata#INBOX_SOURCE}), which a later start would mount (#3858): a person
     * named that directory for the source alone. Contributes nothing when there is neither, so
     * such a branch costs no device rewrite.
     *
     * @return what says so, for a branch that is given no inbox of its own; null when there was none
     */
    private static Runnable dropSourcesInbox(InstanceName name, JqValue instance, InstanceUpdate update) {
        var remembered = instance.path("config").path(Metadata.INBOX_SOURCE).asText("");
        if (!remembered.isEmpty()) update.unset(Metadata.INBOX_SOURCE);
        var mounted = IncusClient.deviceSource(instance, InstanceLifecycle.INBOX_DEVICE);
        if (!mounted.isEmpty()) update.removeDevice(InstanceLifecycle.INBOX_DEVICE);
        var source = mounted.isEmpty() ? remembered : mounted;
        if (source.isEmpty()) return null;
        var hostPath = HostResourceSetup.hostPathOfDeviceSource(source);
        var shown = hostPath == null ? line(source) : line(hostPath);
        // A warning, not a note: the TUI's log keeps it once the shell has drawn over the terminal
        return () -> BuildOutput.warn(format("The inbox %s of the source instance is not mounted in %s.", shown, name),
                "A branch gets an inbox only when you choose one (--inbox, or the branch dialog's Inbox box).");
    }

    /**
     * The inbox, before start (#828): on a VM a device present at start gets its own PCIe root
     * port instead of one of the 8 spare hotplug slots. It is plain device config, so it is there
     * however the instance is later started (#852).
     */
    private Runnable planInbox(InstanceUpdate update) {
        if (!Files.isDirectory(inbox)) {
            return () -> BuildOutput.warn(format("The inbox %s is not a directory, so it is not mounted.", line(inbox)));
        }
        var source = inbox.toAbsolutePath();
        update.replaceDevice(InstanceLifecycle.INBOX_DEVICE, InstanceLifecycle.INBOX_SHARE, Map.of(
                "type", "disk",
                "source", HostResourceSetup.translateForVm(source.toString()),
                "path", InstanceLifecycle.INBOX_PATH,
                "readonly", "true"));
        return () -> BuildOutput.step(format("Mounting inbox: %s.", line(source)));
    }
}
