package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(TempHome.class)
class InstanceLifecycleNetworkFixTest {

    @Test
    void fixStaticIpIfNeeded_noStaticIp_returnsFalse() {
        var incus = mock(IncusClient.class);
        when(incus.configGet("test", Metadata.STATIC_IP)).thenReturn("");

        assertFalse(InstanceNetwork.fixStaticIpIfNeeded(incus, InstanceName.of("test")));
        verify(incus, never()).deviceConfigSet(any(), any(), any(), any());
    }

    @Test
    void fixStaticIpIfNeeded_ipOnCurrentSubnet_returnsFalse() {
        var incus = mock(IncusClient.class);
        when(incus.configGet("test", Metadata.STATIC_IP)).thenReturn("172.20.0.5");
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.20.0.1/24");

        assertFalse(InstanceNetwork.fixStaticIpIfNeeded(incus, InstanceName.of("test")));
        verify(incus, never()).deviceConfigSet(any(), any(), any(), any());
    }

    @Test
    void fixStaticIpIfNeeded_ipOnStaleSubnet_reallocates() {
        var incus = mock(IncusClient.class);
        when(incus.configGet("test", Metadata.STATIC_IP)).thenReturn("172.20.0.5");
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.21.0.1/24");

        // StaticIpAllocator.claim needs these
        when(incus.listJsonConfig()).thenReturn(io.hyperfoil.tools.jjq.value.JqValues.parse("[]"));
        when(incus.findNicDeviceName("test", "incusbr0")).thenReturn("eth0");
        when(incus.configGet("test", Metadata.PROXY_GATEWAY)).thenReturn("");
        when(incus.machineType("test")).thenReturn(MachineType.CONTAINER);

        assertTrue(InstanceNetwork.fixStaticIpIfNeeded(incus, InstanceName.of("test")));

        verify(incus).deviceConfigSet(eq("test"), eq("eth0"), eq("ipv4.address"),
                argThat(ip -> ip.startsWith("172.21.0.")));
        verify(incus).configSetAll(eq("test"), argThat(map ->
                map.containsKey(Metadata.STATIC_IP)
                && map.get(Metadata.STATIC_IP).startsWith("172.21.0.")
                && map.containsKey(Metadata.STATIC_GATEWAY)
                && !map.containsKey(Metadata.PROXY_GATEWAY)));
    }

    @Test
    void anAddressAnotherIsxMovedSinceTheListingIsNotMovedAgain() {
        // The shell's listing still shows the old address, but another isx repaired it while this
        // flow waited for the proxy: the repair reads it again and takes no second address
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.21.0.1/24");
        when(incus.configGet("test", Metadata.STATIC_IP)).thenReturn("172.21.0.7");

        assertFalse(InstanceNetwork.fixStaticIpIfNeeded(incus, InstanceName.of("test"), "172.20.0.5",
                dev.incusspawn.incus.BridgeRead.of(incus), dev.incusspawn.util.BuildOutput.bound(), MachineType.CONTAINER));
        verify(incus, never()).deviceConfigSet(any(), any(), any(), any());
        verify(incus, never()).configSetAll(any(), any());
    }

    @Test
    void anAddressOnTheBridgeByTheListingIsNotReadAgain() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.21.0.1/24");

        assertFalse(InstanceNetwork.fixStaticIpIfNeeded(incus, InstanceName.of("test"), "172.21.0.5",
                dev.incusspawn.incus.BridgeRead.of(incus), dev.incusspawn.util.BuildOutput.bound(), MachineType.CONTAINER));
        verify(incus, never()).configGet(any(), any());
    }

    @Test
    void fixStaticIpIfNeeded_proxyOnly_updatesProxyGateway() {
        var incus = mock(IncusClient.class);
        when(incus.configGet("test", Metadata.STATIC_IP)).thenReturn("172.20.0.5");
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.21.0.1/24");
        when(incus.listJsonConfig()).thenReturn(io.hyperfoil.tools.jjq.value.JqValues.parse("[]"));
        when(incus.findNicDeviceName("test", "incusbr0")).thenReturn("eth0");
        when(incus.configGet("test", Metadata.PROXY_GATEWAY)).thenReturn("172.20.0.1");
        when(incus.machineType("test")).thenReturn(MachineType.CONTAINER);

        assertTrue(InstanceNetwork.fixStaticIpIfNeeded(incus, InstanceName.of("test")));

        verify(incus).configSetAll(eq("test"), argThat(map ->
                map.containsKey(Metadata.PROXY_GATEWAY)
                && "172.21.0.1".equals(map.get(Metadata.PROXY_GATEWAY))));
        // The host ACL that enforces proxy-only allows the gateway by address, so it moves too (#1137)
        verify(incus).putNetworkAcl(eq(ProxyOnlyAcl.NAME), anyString(), argThat(rules -> !rules.isEmpty()
                && rules.stream().allMatch(rule -> "172.21.0.1".equals(rule.get("destination")))));
    }

    @Test
    void fixStaticIpIfNeeded_vm_skipsFilePush() throws Exception {
        var incus = mock(IncusClient.class);
        when(incus.configGet("test", Metadata.STATIC_IP)).thenReturn("172.20.0.5");
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.21.0.1/24");
        when(incus.listJsonConfig()).thenReturn(io.hyperfoil.tools.jjq.value.JqValues.parse("[]"));
        when(incus.findNicDeviceName("test", "incusbr0")).thenReturn("eth0");
        when(incus.configGet("test", Metadata.PROXY_GATEWAY)).thenReturn("");
        when(incus.machineType("test")).thenReturn(MachineType.VM);

        assertTrue(InstanceNetwork.fixStaticIpIfNeeded(incus, InstanceName.of("test")));

        verify(incus, never()).filePushContent(any(), eq("test"), any(), any(), any(), any());
        // ...so the file is pushed once the VM runs (#997)
        verify(incus).configSetAll(eq("test"), argThat(map ->
                "true".equals(map.get(Metadata.NETWORK_PUSH_PENDING))));
    }

    @Test
    void findStaleSubnetInstances_detectsStaleIps() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.21.0.1/24");
        when(incus.listJsonConfig()).thenReturn(io.hyperfoil.tools.jjq.value.JqValues.parse("""
                [{"name": "good", "config": {"%1$s": "172.21.0.5"}},
                 {"name": "stale", "config": {"%1$s": "172.20.0.5"}},
                 {"name": "airgap", "config": {}}]
                """.formatted(Metadata.STATIC_IP)));

        var stale = InstanceNetwork.findStaleSubnetInstances(incus);
        assertEquals(List.of("stale"), stale);
    }

    @Test
    void migrateAllInstancesToNewSubnet_handlesFailureGracefully() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.21.0.1/24");
        // One listing names every stale instance: no read per instance
        when(incus.listJsonConfig()).thenReturn(io.hyperfoil.tools.jjq.value.JqValues.parse("""
                [{"name":"fail-instance","config":{"%1$s":"172.20.0.2"}},
                 {"name":"ok-instance","config":{"%1$s":"172.21.0.3"}},
                 {"name":"stale-instance","config":{"%1$s":"172.20.0.4"}}]
                """.formatted(Metadata.STATIC_IP)));
        when(incus.findNicDeviceName("fail-instance", "incusbr0"))
                .thenThrow(new RuntimeException("no NIC"));
        when(incus.findNicDeviceName("stale-instance", "incusbr0")).thenReturn("eth0");
        when(incus.configGet("stale-instance", Metadata.PROXY_GATEWAY)).thenReturn("");
        when(incus.machineType("stale-instance")).thenReturn(MachineType.CONTAINER);

        assertEquals(1, InstanceNetwork.migrateAllInstancesToNewSubnet(incus),
                "a failure on one instance must not stop the others");
        verify(incus).deviceConfigSet("stale-instance", "eth0", "ipv4.address", "172.21.0.2");
        verify(incus, never()).configGet(anyString(), eq(Metadata.STATIC_IP));
        verify(incus, never()).deviceConfigSet(eq("ok-instance"), any(), any(), any());
    }
}
