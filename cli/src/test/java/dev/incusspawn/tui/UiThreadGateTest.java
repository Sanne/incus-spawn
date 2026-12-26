package dev.incusspawn.tui;

import dev.incusspawn.util.UiThread;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No key, tick or frame of the TUI may reach a seam that blocks, whether or not a test presses it
 * (#3657). {@link UiThread} finds only what a test runs, and #3448, #3657 and #3685 passed it on {@code main}.
 * <p>
 * It walks the calls in the compiled classes from {@code Tui.handleEvent} and {@code Tui.render} to
 * whatever calls {@link UiThread#check}, so the seams are declared there alone. A lambda counts as
 * run where it is made, unless it is handed to one of {@link #OFF}. One handed to {@link #POSTING},
 * as background work hands back its result, runs on the UI thread, so the walk starts from it too. design/terminal.md "Nothing on
 * the UI thread blocks" says what the walk cannot see.
 */
class UiThreadGateTest {

    private static final String TUI = "dev/incusspawn/tui/Tui";

    /**
     * What runs a task it is handed off the UI thread, and which of its parameters are such tasks:
     * none listed means all. A new helper of the kind is added here.
     */
    private static final Map<String, Set<Integer>> OFF = Map.ofEntries(
            Map.entry("dev/incusspawn/util/UiThread.leaving", Set.of()),
            // Blocks on purpose, and says why in place
            Map.entry("dev/incusspawn/util/UiThread.allowBlocking", Set.of()),
            Map.entry(TUI + ".readForDialog", Set.of()),
            Map.entry(TUI + ".openWhenRead", Set.of(0)),
            Map.entry(TUI + ".actWhenRead", Set.of(0)),
            // Not 'ended', which the key's own thread runs when the instance is busy
            Map.entry(TUI + ".execInBackground", Set.of(5)),
            Map.entry(TUI + ".destroyInBackground", Set.of(1, 2, 3)),
            Map.entry("dev/incusspawn/tui/InFlight.start", Set.of(1, 2)),
            Map.entry("dev/incusspawn/tui/BackgroundTaskManager.submit", Set.of()),
            Map.entry("dev/incusspawn/tui/WorkshopModal$Host.work", Set.of()),
            Map.entry("dev/incusspawn/tui/WorkshopModal.write", Set.of()),
            // Reads the config when the overview's readers first ask for it
            Map.entry(TUI + "$LazySetup.<init>", Set.of()),
            // The question of AI Help: the dialog asks on its executor
            Map.entry("dev/incusspawn/tui/HelpChatModal.<init>", Set.of(5)),
            Map.entry("java/lang/Thread$Builder$OfVirtual.start", Set.of()),
            Map.entry("java/lang/Thread$Builder$OfPlatform.start", Set.of()),
            Map.entry("java/util/concurrent/CompletableFuture.supplyAsync", Set.of()));

    /** What runs the task it is handed on the UI thread later, whichever thread hands it over. */
    private static final Set<String> POSTING = Set.of(
            // Tui.onUiThread, which runUiTasks empties
            "java/util/concurrent/ConcurrentLinkedQueue.add",
            "dev/incusspawn/tui/WorkshopModal$Host.onUi");

    /** Not followed: these answer from what is already in memory once the TUI draws. */
    private static final Set<String> KEPT = Set.of(
            // Published by the reload that read them off the UI thread
            "dev/incusspawn/tool/ToolDefLoader.load",
            // Kept from the connection the TUI made
            "dev/incusspawn/incus/IncusClient.daemonMetadata");

    @Test
    void noKeyTickOrFrameReachesASeamThatBlocks() throws Exception {
        var calls = new Calls(OFF, classesOf(Tui.class), classesOf(UiThread.class));

        var entries = new ArrayList<>(calls.posted());
        assertTrue(entries.stream().anyMatch(e -> e.startsWith(TUI + "."))
                && entries.stream().anyMatch(e -> e.startsWith("dev/incusspawn/tui/WorkshopModal.")),
                "POSTING no longer names how work is handed to the UI thread: " + entries);
        entries.addAll(List.of(TUI + ".handleEvent", TUI + ".render"));

        assertEquals(List.of(), calls.reaching(entries),
                "The UI thread would block here, and freeze the TUI while Incus is slow. Read it off the UI thread "
                        + "(.claude/rules/tui.md), or say why it may block with UiThread.allowBlocking. "
                        + "A helper that runs its task off the UI thread is added to OFF.");
    }

    @Test
    void theWalkFollowsWhatAKeyWouldRunAndNothingElse() throws Exception {
        var keys = Keys.class.getName().replace('.', '/');
        var calls = new Calls(Map.of("dev/incusspawn/util/UiThread.leaving", Set.of(), keys + ".actWhenRead", Set.of(0)),
                classesOf(Keys.class), classesOf(UiThread.class));

        for (var blocking : List.of("directly", "inALambda", "throughAField", "throughAnInterface", "actingOnARead",
                "throughAFieldBeforeARead", "throughAnyInterfaceInAField", "throughADefaultMethod")) {
            assertEquals(1, calls.reaching(List.of(keys + "." + blocking)).size(), blocking);
        }
        for (var fine : List.of("offTheThread", "readingFirst", "postingBack")) {
            assertEquals(List.of(), calls.reaching(List.of(keys + "." + fine)), fine);
        }
        assertEquals(1, calls.posted().size(), "only postingBack posts");
        assertEquals(1, calls.reaching(calls.posted()).size(), "what a background task posts runs on the UI thread");
    }

    /** What the walk must and must not find; never run. */
    @SuppressWarnings("unused")
    private static final class Keys {
        interface Action { void run(); }

        record Blocking() implements Action {
            @Override public void run() { UiThread.check("a seam", "a call"); }
        }

        interface Twice extends Action { default void twice() { UiThread.check("a seam", "a call"); } }

        /** Nothing implements it but a lambda. */
        interface Question { void ask(); }

        interface Again extends Twice { }

        private final Supplier<Boolean> swappable = () -> { new Blocking().run(); return true; };
        private final Question kept = () -> new Blocking().run();
        private final ConcurrentLinkedQueue<Runnable> onUiThread = new ConcurrentLinkedQueue<>();
        private Action action;
        private Again again;

        void directly() { new Blocking().run(); }
        void inALambda() { List.of(1).forEach(x -> new Blocking().run()); }
        void throughAField() { swappable.get(); }
        void throughAnInterface() { action.run(); }
        void throughAFieldBeforeARead(Supplier<Boolean> read) { swappable.get(); actWhenRead(read, x -> { }); }
        void throughAnyInterfaceInAField() { kept.ask(); }
        void throughADefaultMethod() { again.twice(); }
        void offTheThread() { Thread.ofVirtual().start(UiThread.leaving(() -> new Blocking().run())); }
        void readingFirst() { actWhenRead(() -> { new Blocking().run(); return 1; }, x -> { }); }
        void actingOnARead() { actWhenRead(() -> 1, x -> new Blocking().run()); }

        /** Blocks in what it posts, not itself. */
        void postingBack() {
            Thread.ofVirtual().start(UiThread.leaving(() -> onUiThread.add(() -> new Blocking().run())));
        }

        /** Runs {@code read} off the UI thread and {@code act} on it, as {@link Tui}'s does. */
        private <T> void actWhenRead(Supplier<T> read, Consumer<T> act) { }
    }

    private static Path classesOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** The calls each method of the given classes makes on the thread it runs on. */
    private static final class Calls {
        /** A call, or a lambda or method reference taken as one; {@code overridable} also reaches overrides. */
        private record Call(String owner, String signature, boolean overridable) {
            String name() { return owner + "." + signature.substring(0, signature.indexOf('(')); }
        }

        /** A lambda made, or read from {@code field}, but not handed on yet, and the interface it is made as. */
        private record Lambda(ClassDesc type, Call body, String field) {}

        private final Map<String, ClassModel> classes = new HashMap<>();
        private final Map<String, Set<String>> subtypes = new HashMap<>();
        private final Map<String, MethodModel> methods = new HashMap<>();
        private final Map<String, Set<Call>> callsOf = new HashMap<>();
        /** The lambdas each field is given, and the fields whose lambda each method runs. */
        private final Map<String, Set<Call>> lambdasIn = new HashMap<>();
        private final Map<String, Set<String>> fieldsRun = new HashMap<>();
        private final Set<Call> posted = new HashSet<>();
        private final Map<String, Set<Integer>> off;

        Calls(Map<String, Set<Integer>> off, Path... locations) throws IOException {
            this.off = off;
            for (var location : locations) {
                if (Files.isDirectory(location)) {
                    read(location);
                } else {
                    try (var jar = FileSystems.newFileSystem(location)) {
                        read(jar.getPath("/"));
                    }
                }
            }
            methods.forEach((method, model) -> callsOf.put(method, callsIn(method, model)));
            fieldsRun.forEach((method, fields) -> fields.forEach(
                    field -> callsOf.get(method).addAll(lambdasIn.getOrDefault(field, Set.of()))));
        }

        private void read(Path root) throws IOException {
            try (var files = Files.walk(root)) {
                for (var file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".class"))::iterator) {
                    var type = ClassFile.of().parse(Files.readAllBytes(file));
                    var name = type.thisClass().asInternalName();
                    classes.put(name, type);
                    type.superclass().ifPresent(s -> subtypes.computeIfAbsent(s.asInternalName(), k -> new TreeSet<>()).add(name));
                    type.interfaces().forEach(i -> subtypes.computeIfAbsent(i.asInternalName(), k -> new TreeSet<>()).add(name));
                    type.methods().forEach(m -> methods.put(
                            name + "." + m.methodName().stringValue() + m.methodType().stringValue(), m));
                }
            }
        }

        /** The lambdas and methods handed to one of {@link #POSTING}. */
        Set<String> posted() {
            var names = new TreeSet<String>();
            for (var call : posted) {
                for (var target : targets(call)) names.add(target.substring(0, target.indexOf('(')));
            }
            return names;
        }

        /** The shortest way from {@code entries} to each method that checks for the UI thread, one line each. */
        List<String> reaching(Collection<String> entries) {
            var cameFrom = new LinkedHashMap<String, String>();
            var next = new ArrayDeque<String>();
            for (var entry : entries) {
                var starts = methods.keySet().stream().filter(m -> m.startsWith(entry + "(")).toList();
                assertTrue(!starts.isEmpty(), "no method " + entry + ": the gate would hold nothing");
                for (var start : starts) if (cameFrom.putIfAbsent(start, "") == null) next.add(start);
            }
            var found = new ArrayList<String>();
            while (!next.isEmpty()) {
                var method = next.poll();
                for (var call : callsOf.get(method)) {
                    if (call.name().equals("dev/incusspawn/util/UiThread.check")) {
                        found.add(way(method, cameFrom));
                        continue;
                    }
                    if (KEPT.contains(call.name())) continue;
                    for (var target : targets(call)) {
                        if (cameFrom.putIfAbsent(target, method) == null) next.add(target);
                    }
                }
            }
            return found;
        }

        private static String way(String method, Map<String, String> cameFrom) {
            var way = new ArrayList<String>();
            for (var m = method; !m.isEmpty(); m = cameFrom.get(m)) {
                var name = m.substring(0, m.indexOf('('));
                way.addFirst(name.substring(name.lastIndexOf('/') + 1));
            }
            return String.join(" > ", way);
        }

        /** The methods {@code call} may run: the one its type has or inherits, and every override of it. */
        private Set<String> targets(Call call) {
            var targets = new TreeSet<String>();
            inherited(call.owner(), call.signature()).ifPresent(targets::add);
            if (!call.overridable() || !classes.containsKey(call.owner())) return targets;
            var below = new ArrayDeque<>(subtypes.getOrDefault(call.owner(), Set.of()));
            while (!below.isEmpty()) {
                var type = below.poll();
                inherited(type, call.signature()).ifPresent(targets::add);
                below.addAll(subtypes.getOrDefault(type, Set.of()));
            }
            return targets;
        }

        /** The method {@code type} has or inherits: from its superclasses first, else an interface's default. */
        private Optional<String> inherited(String type, String signature) {
            var interfaces = new ArrayDeque<String>();
            for (var at = type; classes.containsKey(at); ) {
                if (methods.containsKey(at + "." + signature)) return Optional.of(at + "." + signature);
                var model = classes.get(at);
                model.interfaces().forEach(i -> interfaces.add(i.asInternalName()));
                var parent = model.superclass();
                if (parent.isEmpty()) break;
                at = parent.get().asInternalName();
            }
            return interfaces.stream().flatMap(i -> inherited(i, signature).stream()).findFirst();
        }

        private Set<Call> callsIn(String name, MethodModel method) {
            var calls = new HashSet<Call>();
            var code = method.code();
            if (code.isEmpty()) return calls;
            var made = new ArrayList<Lambda>();
            for (var element : code.get()) {
                switch (element) {
                    case InvokeDynamicInstruction lambda -> {
                        for (var argument : lambda.bootstrapArgs()) {
                            if (argument instanceof DirectMethodHandleDesc body && body.lookupDescriptor().startsWith("(")) {
                                made.add(new Lambda(lambda.typeSymbol().returnType(), callOf(body), null));
                            }
                        }
                    }
                    case InvokeInstruction call -> {
                        var called = new Call(call.owner().asInternalName(),
                                call.name().stringValue() + call.type().stringValue(),
                                call.opcode() == Opcode.INVOKEVIRTUAL || call.opcode() == Opcode.INVOKEINTERFACE);
                        calls.add(called);
                        // By name, as a queue takes any Object
                        if (POSTING.contains(called.name()) && !made.isEmpty() && made.getLast().body() != null) {
                            posted.add(made.removeLast().body());
                            continue;
                        }
                        var tasks = off.get(called.name());
                        var parameters = call.typeSymbol().parameterList();
                        // The last lambda made is the last argument: one of another type was a variable
                        for (int i = parameters.size() - 1; i >= 0 && !made.isEmpty(); i--) {
                            if (!made.getLast().type().equals(parameters.get(i))) continue;
                            var lambda = made.removeLast();
                            if (tasks == null || !tasks.isEmpty() && !tasks.contains(i)) run(lambda, name, calls);
                        }
                        // Called itself, so it is no longer there for a later call to be handed
                        if (call.opcode() != Opcode.INVOKESTATIC && !made.isEmpty()
                                && made.getLast().type().equals(call.owner().asSymbol())) {
                            run(made.removeLast(), name, calls);
                        }
                    }
                    case FieldInstruction field -> {
                        var held = field.owner().asInternalName() + "." + field.name().stringValue();
                        if (field.opcode() == Opcode.GETFIELD || field.opcode() == Opcode.GETSTATIC) {
                            var read = new Lambda(field.typeSymbol(), null, held);
                            if (isFunction(field.typeSymbol())) made.add(read);
                            // Any other interface a lambda may be kept as: who runs it is not followed, so it counts as run here
                            else run(read, name, calls);
                        } else if (!made.isEmpty() && made.getLast().body() != null
                                && made.getLast().type().equals(field.typeSymbol())) {
                            lambdasIn.computeIfAbsent(held, k -> new HashSet<>()).add(made.removeLast().body());
                        }
                    }
                    // Kept in a variable: who runs it is not followed, so it counts as run here
                    case StoreInstruction _ -> {
                        made.forEach(lambda -> run(lambda, name, calls));
                        made.clear();
                    }
                    default -> { }
                }
            }
            made.forEach(lambda -> run(lambda, name, calls));
            return calls;
        }

        private void run(Lambda lambda, String method, Set<Call> calls) {
            if (lambda.field() == null) calls.add(lambda.body());
            else fieldsRun.computeIfAbsent(method, k -> new HashSet<>()).add(lambda.field());
        }

        private static boolean isFunction(ClassDesc type) {
            return type.descriptorString().startsWith("Ljava/util/function/")
                    || type.descriptorString().equals("Ljava/lang/Runnable;");
        }

        private static Call callOf(DirectMethodHandleDesc body) {
            var owner = body.owner().descriptorString();
            return new Call(owner.substring(1, owner.length() - 1), body.methodName() + body.lookupDescriptor(),
                    body.kind() == DirectMethodHandleDesc.Kind.VIRTUAL
                            || body.kind() == DirectMethodHandleDesc.Kind.INTERFACE_VIRTUAL);
        }
    }
}
