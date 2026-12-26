package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx workshop review --discard} and {@code isx clean pool}'s workshop instances (#3339): a
 * session ends with its instance, an instance is destroyed only while it holds that session, and
 * an instance whose session is gone is the one the pool clean offers.
 */
@ExtendWith(IsolatedHome.class)
class WorkshopDiscardTest {

    @TempDir
    Path tmp;

    StagingStore store;
    final String session = Metadata.newWorkshopSession();
    final String instance = "workshop-" + session.substring(0, 8);

    @BeforeEach
    void setUp() throws Exception {
        store = new StagingStore(tmp.resolve("staging"));
        store.createSession(session, ReadTier.BUILTIN, instance, "tpl-agent", null);
    }

    int discard(FakeIncusDaemon daemon, String requested, boolean answer, List<String> asked) throws Exception {
        try (var bound = BuildOutput.bind(new RecordingOutput())) {
            return WorkshopDiscard.discard(store, daemon.client(), requested, question -> {
                asked.add(question);
                return answer;
            });
        }
    }

    @Test
    void aDiscardEndsTheSessionAndDestroysItsInstance() throws Exception {
        var daemon = new FakeIncusDaemon().container(instance, Map.of(Metadata.WORKSHOP_SESSION, session));
        var asked = new ArrayList<String>();

        assertEquals(0, discard(daemon, null, true, asked));

        assertTrue(asked.getFirst().contains("destroy its instance " + instance), asked.toString());
        assertNull(daemon.instance(instance));
        assertTrue(store.listSessions().isEmpty());
    }

    @Test
    void declinedNothingGoes() throws Exception {
        var daemon = new FakeIncusDaemon().container(instance, Map.of(Metadata.WORKSHOP_SESSION, session));

        assertEquals(0, discard(daemon, session, false, new ArrayList<>()));

        assertNotNull(daemon.instance(instance));
        assertEquals(List.of(session), store.listSessions());
    }

    @Test
    void anInstanceHoldingAnotherSessionIsLeftAlone() throws Exception {
        var daemon = new FakeIncusDaemon().container(instance, Map.of(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession()));
        var asked = new ArrayList<String>();

        assertEquals(0, discard(daemon, session, true, asked));

        assertFalse(asked.getFirst().contains("destroy"), asked.toString());
        assertNotNull(daemon.instance(instance), "the name now belongs to another workshop");
        assertTrue(store.listSessions().isEmpty());
    }

    /** The yes named the workshop's instance, not the one that took its name while the question was open. */
    @Test
    void anInstanceThatTookTheNameWhileAskedIsLeftAlone() throws Exception {
        var daemon = new FakeIncusDaemon().container(instance, Map.of(Metadata.WORKSHOP_SESSION, session));

        try (var bound = BuildOutput.bind(new RecordingOutput())) {
            assertEquals(1, WorkshopDiscard.discard(store, daemon.client(), session, question -> {
                daemon.container(instance, Map.of(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession()));
                return true;
            }));
        }

        assertNotNull(daemon.instance(instance));
        assertEquals(List.of(session), store.listSessions());
    }

    @Test
    void anUnknownSessionIsAnError() throws Exception {
        assertEquals(1, discard(new FakeIncusDaemon(), Metadata.newWorkshopSession(), true, new ArrayList<>()));
        assertEquals(1, discard(new FakeIncusDaemon(), "../../etc", true, new ArrayList<>()));
    }

    @Test
    void thePoolCleanNamesTheInstancesWhoseWorkshopEndedAndDestroysNone() throws Exception {
        var gone = Metadata.newWorkshopSession();
        var daemon = new FakeIncusDaemon()
                .container(instance, Map.of(Metadata.WORKSHOP_SESSION, session))
                .container("workshop-" + gone.substring(0, 8), Map.of(Metadata.WORKSHOP_SESSION, gone))
                .container("backup", Map.of(Metadata.WORKSHOP_SESSION, gone))
                .container("dev", Map.of());

        var recorded = RecordingOutput.during(() -> assertEquals(CleanCommand.Pool.Found.LEFT,
                CleanCommand.Pool.nameAbandonedWorkshops(daemon.client().listJsonConfig(), store)));

        var steps = recorded.events(RecordingOutput.Kind.STEP).toString();
        assertTrue(steps.contains("workshop-" + gone.substring(0, 8)) && steps.contains("backup"), steps);
        assertFalse(steps.contains(instance) || steps.contains("dev"), steps);
    }

    @Test
    void withoutAStagingDirectoryThePoolCleanTakesNoWorkshopInstance() {
        // As under another home, through sudo: every session would look gone
        var daemon = new FakeIncusDaemon().container("workshop-kept", Map.of(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession()));

        assertEquals(List.of(), CleanCommand.abandonedWorkshops(daemon.client().listJsonConfig(),
                new StagingStore(tmp.resolve("elsewhere"))));
    }
}
