package dev.incusspawn;

import dev.incusspawn.graal.BakedHostStateFeature;
import dev.incusspawn.graal.PlatformRoleFeature;
import dev.incusspawn.graal.ReachabilityGuardFeature;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the native-image build arguments, declared once per module in its
 * {@code application.properties}.
 * <p>
 * {@link RuntimeConstants} and {@link RuntimeServices} resolve host paths in their static
 * initializers and are only correct because {@code --initialize-at-run-time} defers them past image
 * build; {@link BakedHostStateFeature} is what catches it when that slips. Dropping either from one
 * declaration yields a binary with the build machine's home directory baked in (that is how
 * {@code /root/.cache/incus-spawn/downloads} once shipped). This test fails in {@code mvn test};
 * the guards themselves only run during a native build.
 */
class NativeImageInitializationTest {

    private static final String BUILD_ARGS_PROPERTY = "quarkus.native.additional-build-args";

    /** Classes in {@code common} whose static initializers must not run at image-build time. */
    private static final List<Class<?>> COMMON_DEFERRED = List.of(Environment.class, RuntimeConstants.class);

    /** Same, for the CLI, which adds its own eagerly-initialized service registry. */
    private static final List<Class<?>> CLI_DEFERRED =
            List.of(Environment.class, RuntimeConstants.class, RuntimeServices.class);

    private static final List<Path> POMS = List.of(Path.of("../pom.xml"), Path.of("pom.xml"), Path.of("../proxy/pom.xml"));

    /** Each module's one argument list, declared in its {@code resources-filtered/application.properties}. */
    private static final List<Path> LISTS = List.of(Path.of("src/main/resources-filtered/application.properties"),
            Path.of("../proxy/src/main/resources-filtered/application.properties"));

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

    private static final List<Class<?>> GUARDS =
            List.of(ReachabilityGuardFeature.class, BakedHostStateFeature.class, PlatformRoleFeature.class);

    /** Fails the native build when the JDK's object reader becomes reachable (design/native-image.md). */
    private static final String DESERIALIZATION_GATE =
            "-H:AbortOnMethodReachable=java.io.ObjectInputStream.readObject0";

    @Test
    void everyDeclarationDefersTheRightClassesRunsBothGuardsAndKeepsTheEnvironmentSanitized() throws IOException {
        var declarations = Map.of(
                Path.of("src/main/resources-filtered/application.properties"), CLI_DEFERRED,
                Path.of("../proxy/src/main/resources-filtered/application.properties"), COMMON_DEFERRED);

        for (var declaration : declarations.entrySet()) {
            var path = declaration.getKey();
            var arguments = splitArguments(rawValue(path));

            var problems = initializationProblems(arguments, declaration.getValue());
            assertTrue(problems.isEmpty(), path + ": " + String.join("\n", problems));

            var features = argument(arguments, "--features=", path);
            for (var guard : GUARDS) {
                assertTrue(features.contains(guard.getName()),
                        guard.getName() + " must be registered via --features in " + path
                                + ", otherwise that binary is built unguarded. Found: " + features);
            }

            // Java deserialization is not compiled into either binary (#458). The gate is a method,
            // not the type: GraalVM 25 makes ObjectInputStream type-reachable in every image.
            assertTrue(arguments.contains(DESERIALIZATION_GATE),
                    DESERIALIZATION_GATE + " must be in " + path + ", otherwise a new path to Java"
                            + " deserialization compiles in without failing the build. Found: " + arguments);

            // native-image hands the builder a sanitized environment (HOME, LANG, PATH, PWD), which
            // is what keeps a build-time getenv() from baking a CI token into a public binary;
            // -E<name> is the only way to widen it.
            for (var argument : arguments) {
                assertFalse(argument.startsWith("-E"), argument + " in " + path + " passes a builder"
                        + " environment variable through to image-build time, where a build-time"
                        + " initializer can bake its value into the binary. Read it at run time instead.");
            }
        }
    }

    /**
     * A pom property overrides {@code application.properties}, so a profile redefining the list would
     * give its platform a copy that no build on the other platform exercises. The {@code macos-native}
     * profile had one, and it drifted: macOS release builds kept {@code -R:MaxRAM=128m} after Linux
     * moved to 512m (#489). A platform's own arguments join the one list through a placeholder a
     * profile sets, and those values get the checks the list does.
     */
    @Test
    void noPomRedefinesTheListAndPlatformArgumentsJoinIt() throws IOException {
        // Every pom property a list splices in, read from the lists themselves, so a new one is checked
        // without being named here.
        var placeholders = new TreeSet<String>();
        for (var list : LISTS) {
            var names = PLACEHOLDER.matcher(rawValue(list));
            while (names.find()) {
                placeholders.add(names.group(1));
            }
        }
        assertFalse(placeholders.isEmpty(), "No placeholders read from " + LISTS);

        // A placeholder's value may itself splice in another property, which reaches the list as well.
        var texts = new ArrayList<String>();
        for (var pom : POMS) {
            texts.add(Files.readString(pom));
        }
        var pending = new ArrayList<>(placeholders);
        while (!pending.isEmpty()) {
            var placeholder = pending.removeLast();
            for (var text : texts) {
                var values = Pattern.compile("<" + Pattern.quote(placeholder) + ">([^<]*)</").matcher(text);
                while (values.find()) {
                    var nested = PLACEHOLDER.matcher(values.group(1));
                    while (nested.find()) {
                        if (placeholders.add(nested.group(1))) {
                            pending.add(nested.group(1));
                        }
                    }
                }
            }
        }

        for (var pom : POMS) {
            var text = Files.readString(pom);
            assertFalse(Pattern.compile("<" + Pattern.quote(BUILD_ARGS_PROPERTY) + "[\\s/>]").matcher(text).find(),
                    pom + " defines " + BUILD_ARGS_PROPERTY + ", shadowing the list in application.properties"
                            + " for the builds it applies to. Add platform-specific arguments through a"
                            + " placeholder property the list includes instead.");

            for (var placeholder : placeholders) {
                var values = Pattern.compile("<" + Pattern.quote(placeholder) + ">([^<]*)</").matcher(text);
                while (values.find()) {
                    var arguments = splitArguments(values.group(1));
                    for (var argument : arguments) {
                        assertFalse(argument.startsWith("-E") || argument.startsWith("--initialize-at-build-time"),
                                argument + " in " + placeholder + " in " + pom + " would undo the list's"
                                        + " environment sanitizing or run-time initialization for that platform.");
                    }
                    // A value defers nothing the list needs, but it must not defer Platform for
                    // that platform's build alone.
                    assertEquals(List.of(), initializationProblems(arguments, List.of()),
                            placeholder + " in " + pom + " changes the initialization of isx's classes"
                                    + " for that platform's build alone.");
                }
            }
        }

        var required = Map.of(
                Path.of("src/main/resources-filtered/application.properties"),
                List.of("svm.target.name.args", "macos.plist.args", "macos.min.args", "native.pgo.args"),
                Path.of("../proxy/src/main/resources-filtered/application.properties"),
                List.of("svm.target.name.args", "macos.min.args", "native.pgo.args", "proxy.native.heap.args"));
        for (var module : required.entrySet()) {
            var list = rawValue(module.getKey());
            for (var placeholder : module.getValue()) {
                assertTrue(list.contains("${" + placeholder + "}"), module.getKey() + "'s argument list no"
                        + " longer includes ${" + placeholder + "}, so the builds setting it silently lose it.");
            }
        }
    }

    /**
     * The initialization lists are read as class and package names, one each. A name that only
     * starts like a deferred class does not defer it, and no build-time name may cover an isx
     * class: GraalVM would then run that initializer in the builder.
     */
    @Test
    void theInitializationListsAreReadNameByName() {
        var deferred = List.<Class<?>>of(Environment.class, RuntimeConstants.class);
        var runTime = "--initialize-at-run-time=dev.incusspawn.Environment" + SEP + "dev.incusspawn.RuntimeConstants";
        var fine = List.of(runTime + SEP + "dev.tamboui.tui",
                "--initialize-at-build-time=dev.tamboui.backend.panama.unix.PlatformConstants");
        assertEquals(List.of(), initializationProblems(fine, deferred));

        var prefixOnly = List.of("--initialize-at-run-time=dev.incusspawn.Environment" + SEP + "dev.incusspawn.RuntimeConstantsOld");
        assertEquals(1, initializationProblems(prefixOnly, deferred).size(),
                "dev.incusspawn.RuntimeConstantsOld does not defer dev.incusspawn.RuntimeConstants");

        for (var buildTime : List.of("=dev.incusspawn.RuntimeConstants", "=dev.incusspawn", "=dev",
                "=dev.tamboui.tui" + SEP + "dev.incusspawn.proxy", "")) {
            var arguments = new ArrayList<>(fine);
            arguments.add("--initialize-at-build-time" + buildTime);
            assertEquals(1, initializationProblems(arguments, deferred).size(),
                    "--initialize-at-build-time" + buildTime + " covers an isx class");
        }

        var platformDeferred = List.of(runTime + SEP + Platform.class.getName());
        assertEquals(1, initializationProblems(platformDeferred, deferred).size(),
                Platform.class.getName() + " stays initialized at build time");
    }

    /** How a list's names are separated inside one argument as the properties file's text writes it: a comma escaped by two backslashes. */
    private static final String SEP = "\\\\,";

    private static final String OWN_PACKAGE = "dev.incusspawn";

    /**
     * What is wrong with a module's initialization arguments: a class of {@code deferred} that no
     * {@code --initialize-at-run-time} name covers, {@link Platform} covered by one, or an
     * {@code --initialize-at-build-time} name that covers an isx class.
     */
    static List<String> initializationProblems(List<String> arguments, List<Class<?>> deferred) {
        var problems = new ArrayList<String>();
        var runTime = names(arguments, "--initialize-at-run-time");
        for (var clazz : deferred) {
            if (runTime.stream().noneMatch(name -> covers(name, clazz.getName()))) {
                problems.add(clazz.getName() + " must be listed in --initialize-at-run-time:"
                        + " it resolves host paths in its static initializer, which GraalVM"
                        + " would otherwise run (and constant-fold) at image build time. Found: " + runTime);
            }
        }
        // Deferred, Platform would read os.name when the binary runs, where -Dos.name sets it,
        // and PlatformRoleFeature would check a role the binary does not keep (#1800).
        if (runTime.stream().anyMatch(name -> covers(name, Platform.class.getName()))) {
            problems.add(Platform.class.getName() + " must stay initialized at build time, so its"
                    + " platform role is fixed when the image is built. Found: " + runTime);
        }
        for (var name : names(arguments, "--initialize-at-build-time")) {
            if (covers(name, OWN_PACKAGE) || name.startsWith(OWN_PACKAGE + ".")) {
                problems.add("--initialize-at-build-time names " + (name.isEmpty() ? "every class" : name)
                        + ", which covers isx's own classes and would run their static initializers in the builder."
                        + " Name a class GraalVM must initialize at build time on its own, outside " + OWN_PACKAGE + ".");
            }
        }
        return problems;
    }

    /**
     * The class and package names that every {@code option=a\\,b} argument lists, one each. An
     * option given without a value lists the empty name, which GraalVM applies to every class.
     */
    private static List<String> names(List<String> arguments, String option) {
        var names = new ArrayList<String>();
        for (var argument : arguments) {
            if (argument.equals(option)) {
                names.add("");
            } else if (argument.startsWith(option + "=")) {
                names.addAll(List.of(NAME_SEPARATOR.split(argument.substring(option.length() + 1))));
            }
        }
        return names;
    }

    private static final Pattern NAME_SEPARATOR = Pattern.compile("[\\\\,]+");

    /** Whether an initialization {@code name} applies to {@code className}: the class itself, or a package it is in; the empty name applies to every class. */
    private static boolean covers(String name, String className) {
        return name.isEmpty() || className.equals(name) || className.startsWith(name + ".");
    }

    /**
     * The declared native-image arguments, one per element. Arguments are comma-separated and a
     * literal comma inside one argument is backslash-escaped, so splitting on unescaped commas
     * isolates exactly one argument — which is why moving a class to
     * {@code --initialize-at-build-time}, or merely naming it in a comment, fails this test instead
     * of passing it.
     */
    private static List<String> splitArguments(String value) {
        value = value.replaceAll("\\s+", "");
        var arguments = new ArrayList<String>();
        var current = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            var c = value.charAt(i);
            if (c == ',' && (i == 0 || value.charAt(i - 1) != '\\')) {
                arguments.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        arguments.add(current.toString());
        return arguments;
    }

    /** The {@code additional-build-args} value, joined across continuation lines. */
    private static String rawValue(Path declaration) throws IOException {
        assertTrue(Files.exists(declaration), "Expected to find " + declaration.toAbsolutePath()
                + " — tests run from the module directory");
        var text = Files.readString(declaration);

        var entry = BUILD_ARGS_PROPERTY + "=";
        var from = text.indexOf(entry);
        assertTrue(from >= 0, "No " + entry + " entry in " + declaration);
        var value = new StringBuilder();
        for (var line : text.substring(from + entry.length()).lines().toList()) {
            boolean continued = line.endsWith("\\");           // properties line continuation
            value.append(continued ? line.substring(0, line.length() - 1) : line);
            if (!continued) break;
        }
        return value.toString();
    }

    private static String argument(List<String> arguments, String name, Path declaration) {
        return arguments.stream()
                .filter(a -> a.startsWith(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "No " + name + " argument in " + declaration + ": " + arguments));
    }
}
