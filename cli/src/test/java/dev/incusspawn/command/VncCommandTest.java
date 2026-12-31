package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@Timeout(10)
class VncCommandTest {
    private static final byte[] VERSION = "RFB 003.008\n".getBytes(StandardCharsets.US_ASCII);
    private static final InstanceName BOX = InstanceName.of("box");

    @Test
    void generatedPasswordOnlyGoesToClipboardOnLowercaseC() {
        var password = VncPassword.choose(new ScriptedPrompts(), false);
        assertEquals(8, password.length());
        assertTrue(password.chars().allMatch(c -> c < 128 && Character.isLetterOrDigit(c)));
        var copies = new java.util.ArrayList<String>();
        var output = RecordingOutput.during(() -> {
            VncPassword.shortcut('x', password, copies::add);
            VncPassword.shortcut('c', password, copies::add);
            VncPassword.shortcut('c', password, ignored -> false);
        });
        assertEquals(1, copies.size());
        assertTrue(password.equals(copies.getFirst()));
        assertEquals(1, output.events(RecordingOutput.Kind.WARN).size());
        assertFalse(output.lines().toString().contains(password));
    }

    @Test
    void explicitPasswordIsHiddenValidatedAndConfirmedWithoutTruncation() {
        var prompts = new ScriptedPrompts().secret("123456789").secret("1234567!")
                .secret("Abcd1234").secret("Abcd5678").secret("New12345").secret("New12345");
        var output = RecordingOutput.during(() -> {
            assertEquals("New12345", VncPassword.choose(prompts, true));
            assertNull(VncPassword.choose(new ScriptedPrompts(), true));
        });
        assertEquals(3, output.events(RecordingOutput.Kind.WARN).size());
        assertFalse(output.lines().toString().contains("New12345"));
    }

    @Test
    @ExtendWith(IsolatedHome.class)
    void restoresProofsAfterAnIncusRestartOnlyForManagedInstances() {
        var daemon = new FakeIncusDaemon().servesExecs()
                .instance("box", "container", "Running", Map.of(Metadata.PARENT, "tpl-dev",
                        Metadata.INSTANCE_SECRET_BOOT, "2026-11-02T19:04:00Z proofs-v4:"))
                .lastUsedAt("box", "2026-11-03T16:33:00Z")
                .instance("other", "container", "Running", Map.of());
        var incus = spy(daemon.client());
        var delivered = new ArrayList<String>();
        doAnswer(call -> {
            Map<String, String> env = call.getArgument(1);
            if (env.containsKey(InstanceSecret.DELIVERY_ENV)) delivered.add(call.getArgument(0));
            return new IncusClient.ExecResult(0, "", "");
        }).when(incus).shellExecWithin(any(String.class), anyMap(), any(java.time.Duration.class),
                anyInt(), any(String[].class));
        RecordingOutput.during(() -> {
            assertNotNull(VncCommand.prepare(incus, BOX));
            assertNull(VncCommand.prepare(incus, InstanceName.of("other")));
        });
        assertEquals(List.of("box"), delivered);
    }

    @Test
    void onlyReadsStatusAndRefusesStoppedOrUnmanagedInstances() {
        var incus = mock(IncusClient.class);
        var config = JqObject.builder(1).put(Metadata.PARENT, "template").build();
        when(incus.instanceMetadataOrThrow("box")).thenReturn(null,
                JqObject.builder(2).put("status", "Stopped").put("config", config).build(),
                JqObject.builder(1).put("status", "Running").build(),
                JqObject.builder(2).put("status", "Running").put("config", config).build());
        RecordingOutput.during(() -> {
            assertNull(VncCommand.running(incus, BOX));
            assertNull(VncCommand.running(incus, BOX));
            assertNull(VncCommand.running(incus, BOX));
            assertNotNull(VncCommand.running(incus, BOX));
        });
        verify(incus, times(4)).instanceMetadataOrThrow("box");
        verifyNoMoreInteractions(incus);
    }

    @Test
    void reconnectsOnLoopbackWithFreshUnprivilegedExecAndBinaryStreams() throws IOException {
        var incus = mock(IncusClient.class);
        when(incus.execBidirectional(eq("box"), eq(1000), eq(1000), eq("/home/agentuser"),
                eq(new String[]{"nc", "127.0.0.1", "5900"}), any(), any(), any()))
                .thenAnswer(call -> {
                    InputStream in = call.getArgument(5);
                    OutputStream out = call.getArgument(6);
                    OutputStream err = call.getArgument(7);
                    err.write("\033[2Jprivate".getBytes(StandardCharsets.UTF_8));
                    for (byte b : VERSION) out.write(b);
                    assertArrayEquals(VERSION, in.readNBytes(12));
                    out.write(new byte[]{1, 2, -1, 0});
                    assertArrayEquals(new byte[]{2, 0, -1}, in.readNBytes(3));
                    return 0;
                });
        try (var listener = VncCommand.listen()) {
            assertEquals("127.0.0.1", listener.getInetAddress().getHostAddress());
            for (int i = 0; i < 2; i++) {
                try (var client = new Socket(listener.getInetAddress(), listener.getLocalPort());
                     var peer = listener.accept()) {
                    client.setSoTimeout(2000);
                    client.getOutputStream().write(VERSION);
                    client.getOutputStream().write(new byte[]{2, 0, -1});
                    var events = RecordingOutput.during(() -> VncCommand.relay(incus, BOX, peer));
                    assertTrue(events.events().isEmpty());
                    assertArrayEquals(VERSION, client.getInputStream().readNBytes(12));
                    assertArrayEquals(new byte[]{1, 2, -1, 0}, client.getInputStream().readNBytes(4));
                }
            }
        }
    }

    private static final byte[] SCREEN_SHARING = "RFB 003.003\n".getBytes(StandardCharsets.US_ASCII);

    @Test
    void clipboardNeverReachesTheGuestAndKeyboardEventsStillDo() throws IOException {
        for (byte[] version : new byte[][]{VERSION, SCREEN_SHARING}) {
            try (var listener = VncCommand.listen();
                 var client = new Socket(listener.getInetAddress(), listener.getLocalPort());
                 var peer = listener.accept()) {
                var gate = new VncHandshake(peer);
                var input = gate.fromViewer();
                var viewer = new java.io.DataOutputStream(client.getOutputStream());
                gate.write(VERSION);
                viewer.write(version);
                assertArrayEquals(version, input.readNBytes(12));
                if (version == VERSION) {
                    gate.write(new byte[]{1, 2});
                    viewer.write(2);
                    assertEquals(2, input.read());
                } else {
                    gate.write(new byte[]{0, 0, 0, 2});
                }
                byte[] response = new byte[16];
                response[0] = 6;
                viewer.write(response);
                assertArrayEquals(response, input.readNBytes(16));
                viewer.write(1); // ClientInit
                var key = new byte[]{4, 1, 0, 0, 0, 0, 0, 6};
                for (int length : new int[]{0, 4, -4}) {
                    viewer.write(new byte[]{6, 0, 0, 0});
                    viewer.writeInt(length);
                    if (length != 0) viewer.writeBytes("test");
                }
                viewer.write(key);
                viewer.write(77); // unknown framing: disconnect, never guess where to resume
                assertEquals(1, input.read());
                assertArrayEquals(key, input.readNBytes(key.length));
                assertThrows(IOException.class, input::read);
                assertTrue(peer.isClosed());
            }
        }
    }

    @Test
    void failedFrameWriteClosesTheViewerButDrainsTheRestOfTheFrame() throws IOException {
        try (var listener = VncCommand.listen();
             var client = new Socket(listener.getInetAddress(), listener.getLocalPort());
             var peer = listener.accept()) {
            var gate = new VncHandshake(peer);
            var input = gate.fromViewer();
            gate.write(VERSION);
            client.getOutputStream().write(VERSION);
            assertArrayEquals(VERSION, input.readNBytes(12));
            gate.write(new byte[]{1, 2});
            client.getOutputStream().write(2);
            assertEquals(2, input.read());
            peer.shutdownOutput(); // deterministically fail the next frame write
            gate.write(new byte[8192]);
            assertTrue(peer.isClosed());
            gate.write(new byte[8192]);
        }
    }

    @Test
    void screenSharingRepliesWith33AndSendsNoSelectionByte() throws IOException {
        try (var listener = VncCommand.listen();
             var client = new Socket(listener.getInetAddress(), listener.getLocalPort());
             var peer = listener.accept()) {
            client.setSoTimeout(2000);
            var gate = new VncHandshake(peer);
            var input = gate.fromViewer();
            gate.write(VERSION);
            assertArrayEquals(VERSION, client.getInputStream().readNBytes(12));
            client.getOutputStream().write(SCREEN_SHARING);
            assertArrayEquals(SCREEN_SHARING, input.readNBytes(12));
            gate.write(new byte[]{0, 0});
            assertFalse(gate.ready());
            gate.write(new byte[]{0, 2, 42});
            assertArrayEquals(new byte[]{0, 0, 0, 2, 42}, client.getInputStream().readNBytes(5));
            client.getOutputStream().write(99);
            assertEquals(99, input.read());
            assertTrue(gate.ready());
        }
    }

    @Test
    void screenSharingRejectsNoneAndEveryOtherFraming() throws IOException {
        try (var listener = VncCommand.listen()) {
            for (var invalid : new byte[][]{{0, 0, 0, 1}, {0, 0, 0, 19}, {1, 2}, {0, 0, 1, 2}}) {
                try (var client = new Socket(listener.getInetAddress(), listener.getLocalPort());
                     var peer = listener.accept()) {
                    client.setSoTimeout(2000);
                    var gate = new VncHandshake(peer);
                    var input = gate.fromViewer();
                    gate.write(VERSION);
                    assertArrayEquals(VERSION, client.getInputStream().readNBytes(12));
                    client.getOutputStream().write(SCREEN_SHARING);
                    assertArrayEquals(SCREEN_SHARING, input.readNBytes(12));
                    assertThrows(IOException.class, () -> gate.write(invalid));
                    assertEquals(-1, client.getInputStream().read());
                    assertFalse(gate.ready());
                }
            }
        }
    }

    @Test
    void viewerCannotChooseNoAuthentication() throws IOException {
        try (var listener = VncCommand.listen();
             var client = new Socket(listener.getInetAddress(), listener.getLocalPort());
             var peer = listener.accept()) {
            var gate = new VncHandshake(peer);
            var input = gate.fromViewer();
            gate.write(VERSION);
            client.getOutputStream().write(VERSION);
            assertArrayEquals(VERSION, input.readNBytes(12));
            gate.write(new byte[]{1, 2});
            client.getOutputStream().write(1);
            assertEquals(-1, input.read());
            assertFalse(gate.ready());
        }
    }

    @Test
    void rejectsOtherProtocolsAndOffersIncludingNone() throws IOException {
        try (var listener = VncCommand.listen()) {
            for (var invalid : new byte[][]{{'H'}, {1, 1}, {2, 2, 1}, {1, 19}}) {
                try (var client = new Socket(listener.getInetAddress(), listener.getLocalPort());
                     var peer = listener.accept()) {
                    client.setSoTimeout(2000);
                    var gate = new VncHandshake(peer);
                    if (invalid.length > 1) {
                        gate.write(VERSION);
                        assertArrayEquals(VERSION, client.getInputStream().readNBytes(12));
                        client.getOutputStream().write(VERSION);
                        assertArrayEquals(VERSION, gate.fromViewer().readNBytes(12));
                    }
                    assertThrows(IOException.class, () -> gate.write(invalid));
                    assertEquals(-1, client.getInputStream().read());
                    assertFalse(gate.ready());
                }
            }
        }
    }
}
