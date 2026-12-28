package dev.incusspawn.lifecycle;

import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A branch copied from another branch must not start with its source's address: Incus accepts
 * the conflicting copy, and the proxy would map the address to whichever instance it lists last.
 */
@ExtendWith(TempHome.class)
class BranchOfABranchTest {

    private static InstanceLifecycle.BranchSettings settings(String parent) {
        return new InstanceLifecycle.BranchSettings(
                null, "8GiB", "20GiB", NetworkMode.FULL, parent, Map.of(), false);
    }

    @Test
    void theCopyCarriesNoAddressUntilItClaimsItsOwn() {
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of());
        var incus = daemon.client();
        InstanceLifecycle.configureBranch(incus, InstanceName.of("dev-1"), settings("tpl"));
        assertEquals("10.166.11.2", daemon.instance("dev-1").path("devices").path("eth0")
                .path("ipv4.address").asText());
        // Readable by systemd-networkd whether or not the template shipped the file
        assertEquals("0644", daemon.pushedMode("dev-1", "/etc/systemd/network/10-eth0.network"));

        daemon.clearRequests();
        incus.copy("dev-1", "dev-2");
        // The source read planCopy already made, the pools, the POST and its wait: nothing more
        var requests = daemon.requests();
        assertEquals(4, requests.size(), () -> String.join("\n", requests));
        assertEquals(List.of("GET /1.0/instances/dev-1", "GET /1.0/storage-pools?recursion=1",
                "POST /1.0/instances"), requests.subList(0, 3));

        var copy = daemon.instance("dev-2");
        var nic = copy.path("devices").path("eth0");
        assertEquals("nic", nic.path("type").asText(), "the NIC itself is kept");
        assertEquals("true", nic.path("security.ipv4_filtering").asText());
        assertFalse(nic.has("ipv4.address"), "the copy took its source's address");
        assertFalse(copy.path("config").has(Metadata.STATIC_IP),
                "the proxy would identify the source's traffic as the copy's");
        assertFalse(copy.path("config").has(Metadata.STATIC_GATEWAY));
        assertEquals("10.166.11.2", daemon.instance("dev-1").path("config")
                .path(Metadata.STATIC_IP).asText(), "the source keeps its own");

        InstanceLifecycle.configureBranch(incus, InstanceName.of("dev-2"), settings("dev-1"));
        assertEquals("10.166.11.3", daemon.instance("dev-2").path("config")
                .path(Metadata.STATIC_IP).asText());
    }

    @Test
    void aTemplateCopySendsNoDevices() {
        var daemon = new FakeIncusDaemon().container("tpl", Map.of());
        daemon.client().copy("tpl", "dev-1");
        var copy = daemon.instance("dev-1");
        assertEquals(0, copy.path("devices").size(), "the profile's NIC stays the profile's");
        assertEquals("nic", copy.path("expanded_devices").path("eth0").path("type").asText());
    }

    /** A branch of {@code dev-1} named {@code dev-2}, given {@code inbox}, or none when null; what it warned of. */
    private static List<String> branchWithInbox(FakeIncusDaemon daemon, Path inbox) {
        var out = new RecordingOutput();
        try (var ignored = BuildOutput.bind(out)) {
            daemon.client().copy("dev-1", "dev-2");
            InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of("dev-2"), new InstanceLifecycle.BranchSettings(
                    null, "8GiB", "20GiB", NetworkMode.FULL, "dev-1", Map.of(), Map.of(), false, Map.of(), true,
                    new BranchDevices(false, inbox, path -> false)));
        }
        return out.warnings();
    }

    private static FakeIncusDaemon withInbox(Path source) {
        return new FakeIncusDaemon().container("dev-1", Map.of()).device("dev-1", InstanceLifecycle.INBOX_DEVICE,
                Map.of("type", "disk", "source", HostResourceSetup.translateForVm(source.toString()),
                        "path", InstanceLifecycle.INBOX_PATH, "readonly", "true"));
    }

    /** A person named the directory for the source alone, so its branch says it is left out (#3858). */
    @Test
    void theSourcesInboxIsNotTheBranchs() {
        var dir = Path.of(System.getProperty("user.home"), "private");
        var daemon = withInbox(dir);

        var warnings = branchWithInbox(daemon, null);

        assertFalse(daemon.instance("dev-2").path("devices").has(InstanceLifecycle.INBOX_DEVICE),
                "the branch reads the directory its source was given");
        assertTrue(daemon.instance("dev-1").path("devices").has(InstanceLifecycle.INBOX_DEVICE), "the source keeps it");
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains(dir.toString()), warnings::toString);
        assertTrue(warnings.getFirst().contains("--inbox"), warnings::toString);
    }

    /** Or the branch's first start after the directory is back would mount it (#3858). */
    @Test
    void theSourcesMissingInboxIsNotRememberedByTheBranch() {
        var dir = Path.of(System.getProperty("user.home"), "private");
        var daemon = new FakeIncusDaemon().container("dev-1",
                Map.of(Metadata.INBOX_SOURCE, HostResourceSetup.translateForVm(dir.toString())));

        var warnings = branchWithInbox(daemon, null);

        assertFalse(daemon.instance("dev-2").path("config").has(Metadata.INBOX_SOURCE));
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains(dir.toString()), warnings::toString);
    }

    @Test
    void aBranchGivenAnInboxHasItsOwnAlone() throws IOException {
        var home = Path.of(System.getProperty("user.home"));
        var own = Files.createDirectories(home.resolve("own"));
        var daemon = withInbox(home.resolve("private"));

        assertEquals(List.of(), branchWithInbox(daemon, own));

        assertEquals(HostResourceSetup.translateForVm(own.toString()),
                daemon.instance("dev-2").path("devices").path(InstanceLifecycle.INBOX_DEVICE).path("source").asText());
    }

    /** A mistyped {@code --inbox} must not leave the source's directory in its place (#3858). */
    @Test
    void anInboxThatIsNoDirectoryDoesNotLeaveTheSourcesInItsPlace() {
        var home = Path.of(System.getProperty("user.home"));
        var daemon = withInbox(home.resolve("private"));

        var warnings = branchWithInbox(daemon, home.resolve("missing"));

        assertFalse(daemon.instance("dev-2").path("devices").has(InstanceLifecycle.INBOX_DEVICE));
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains("is not a directory"), warnings::toString);
    }
}
