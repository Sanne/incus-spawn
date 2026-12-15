package dev.incusspawn;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.graal.BakedHostStateFeature;
import dev.incusspawn.graal.PlatformRoleFeature;
import dev.incusspawn.graal.ReachabilityGuardFeature;
import dev.incusspawn.tool.ToolDefLoader;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    private static final String RESOURCE_INCLUDES_PROPERTY = "quarkus.native.resources.includes";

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
        var placeholders = placeholders(LISTS);
        assertFalse(placeholders.isEmpty(), "No placeholders read from " + LISTS);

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
                List.of("native.optimization", "native.march.args", "svm.target.name.args", "macos.plist.args",
                        "macos.min.args", "native.pgo.args"),
                Path.of("../proxy/src/main/resources-filtered/application.properties"),
                List.of("native.optimization", "native.march.args", "svm.target.name.args", "macos.min.args",
                        "native.pgo.args", "proxy.native.heap.args"));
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

    /**
     * Every pom property the given lists splice in, read from the lists themselves so a new one is
     * checked without being named here, with every property a placeholder's value splices in in turn.
     */
    private static Set<String> placeholders(Collection<Path> lists) throws IOException {
        var placeholders = new TreeSet<String>();
        for (var list : lists) {
            var names = PLACEHOLDER.matcher(rawValue(list));
            while (names.find()) {
                placeholders.add(names.group(1));
            }
        }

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
        return placeholders;
    }

    /**
     * Classes whose static initializer reads a class-path resource, and the resources it reads. A
     * module whose {@code quarkus.native.resources.includes} does not carry the resource may not defer
     * the class; what that would break is in design/native-image.md "Build-time initialization must
     * not capture host paths".
     */
    private static final Map<String, List<String>> READS_RESOURCES_IN_THE_BUILDER = Map.of(
            "dev.incusspawn.config.ModelIds", List.of("models.yaml"),
            "dev.incusspawn.BuildInfo", List.of("build.properties", "git.properties"),
            "dev.incusspawn.tool.ToolDefLoader", ToolDefLoader.BUILTIN_TOOLS.stream().map(f -> ToolDefLoader.RESOURCE_DIR + f).toList(),
            "dev.incusspawn.config.ImageDef$Builtins",
                    ImageDef.BUILTIN_FILES.stream().map(f -> ImageDef.RESOURCE_DIR + f).toList(),
            "dev.incusspawn.command.GuestProvisioning", List.of("isx-trust"));

    private static final Path CLI_DECLARATION = Path.of("src/main/resources-filtered/application.properties");
    private static final Path PROXY_DECLARATION = Path.of("../proxy/src/main/resources-filtered/application.properties");

    /** Which modules' builds a pom's placeholder values reach. */
    private static final Map<Path, List<Path>> POM_MODULES = Map.of(
            Path.of("../pom.xml"), List.of(CLI_DECLARATION, PROXY_DECLARATION),
            Path.of("pom.xml"), List.of(CLI_DECLARATION),
            Path.of("../proxy/pom.xml"), List.of(PROXY_DECLARATION));

    @Test
    void everyPomIsMappedToTheModulesItReaches() {
        assertEquals(Set.copyOf(POMS), POM_MODULES.keySet());
    }

    /** The map names classes that exist, so a rename cannot leave an entry that guards nothing. */
    @Test
    void everyClassThatReadsAResourceInTheBuilderExists() throws ClassNotFoundException {
        for (var className : READS_RESOURCES_IN_THE_BUILDER.keySet()) {
            Class.forName(className, false, NativeImageInitializationTest.class.getClassLoader());
            assertFalse(READS_RESOURCES_IN_THE_BUILDER.get(className).isEmpty(), className + " lists no resource");
        }
    }

    @Test
    void aClassThatReadsAResourceInTheBuilderIsDeferredOnlyWithTheResourceIncluded() throws IOException {
        for (var path : List.of(CLI_DECLARATION, PROXY_DECLARATION)) {
            var problems = resourceProblems(splitArguments(rawValue(path)), resourceIncludes(path),
                    READS_RESOURCES_IN_THE_BUILDER);
            assertTrue(problems.isEmpty(), path + ": " + String.join("\n", problems));
        }
    }

    /** A placeholder a module's list splices in joins that list, so it may not defer such a class either. */
    @Test
    void aPlaceholderDefersAClassThatReadsAResourceOnlyWithTheResourceIncluded() throws IOException {
        var reaching = new HashMap<Path, List<String>>();
        for (var pom : POM_MODULES.entrySet()) {
            var text = Files.readString(pom.getKey());
            for (var declaration : pom.getValue()) {
                for (var placeholder : placeholders(List.of(declaration))) {
                    var values = Pattern.compile("<" + Pattern.quote(placeholder) + ">([^<]*)</").matcher(text);
                    while (values.find()) {
                        var arguments = new ArrayList<>(splitArguments(rawValue(declaration)));
                        arguments.addAll(splitArguments(values.group(1)));
                        var problems = resourceProblems(arguments, resourceIncludes(declaration),
                                READS_RESOURCES_IN_THE_BUILDER);
                        assertTrue(problems.isEmpty(), placeholder + " in " + pom.getKey() + ", for " + declaration
                                + ": " + String.join("\n", problems));
                        reaching.computeIfAbsent(declaration, d -> new ArrayList<>())
                                .addAll(splitArguments(values.group(1)));
                    }
                }
            }
        }
        // One placeholder may defer a class and another exclude its resource, so they are checked together too.
        for (var declaration : reaching.entrySet()) {
            var arguments = new ArrayList<>(splitArguments(rawValue(declaration.getKey())));
            arguments.addAll(declaration.getValue());
            var problems = resourceProblems(arguments, resourceIncludes(declaration.getKey()),
                    READS_RESOURCES_IN_THE_BUILDER);
            assertTrue(problems.isEmpty(), "the placeholders together, for " + declaration.getKey()
                    + ": " + String.join("\n", problems));
        }
    }

    @Test
    void aDeferredClassWhoseResourceIsNotIncludedIsReported() {
        var reads = Map.of("dev.incusspawn.config.ModelIds", List.of("models.yaml"));
        var notDeferred = List.of("--initialize-at-run-time=dev.incusspawn.Environment");
        assertEquals(List.of(), resourceProblems(notDeferred, List.of(), reads));

        for (var name : List.of("dev.incusspawn.config.ModelIds", "dev.incusspawn.config", "dev.incusspawn")) {
            var deferred = List.of("--initialize-at-run-time=dev.incusspawn.Environment" + SEP + name);
            assertEquals(1, resourceProblems(deferred, List.of("images/*.yaml"), reads).size(), name);
            assertEquals(List.of(), resourceProblems(deferred, List.of("images/*.yaml", "models.yaml"), reads), name);
            assertEquals(List.of(), resourceProblems(deferred, List.of("*.yaml"), reads), name);

            var excluding = new ArrayList<>(deferred);
            excluding.add("-H:ExcludeResources=native/windows-.*");
            assertEquals(List.of(), resourceProblems(excluding, List.of("models.yaml"), reads), name);
            excluding.add("-H:ExcludeResources=models\\\\.ya?ml");
            assertEquals(1, resourceProblems(excluding, List.of("models.yaml"), reads).size(), name);
        }
    }

    /** The proxy includes no resources and loads tools at run time, so deferring ToolDefLoader there is reported. */
    @Test
    void theProxyDeferringToolDefLoaderIsReported() throws IOException {
        var arguments = new ArrayList<>(splitArguments(rawValue(PROXY_DECLARATION)));
        arguments.add("--initialize-at-run-time=dev.incusspawn.tool.ToolDefLoader");
        var problems = resourceProblems(arguments, resourceIncludes(PROXY_DECLARATION), READS_RESOURCES_IN_THE_BUILDER);
        assertFalse(problems.isEmpty(), "deferring ToolDefLoader in the proxy passed the guard");
        assertEquals(1, problems.size(), String.join("\n", problems));
        assertTrue(problems.getFirst().startsWith("dev.incusspawn.tool.ToolDefLoader "), problems.getFirst());

        var cli = new ArrayList<>(splitArguments(rawValue(CLI_DECLARATION)));
        cli.add("--initialize-at-run-time=dev.incusspawn.tool.ToolDefLoader");
        assertEquals(List.of(), resourceProblems(cli, resourceIncludes(CLI_DECLARATION), READS_RESOURCES_IN_THE_BUILDER),
                "the CLI includes tools/*.yaml");
    }

    @Test
    void aWrappedIncludesListIsReadWhole() throws IOException {
        var file = Files.createTempFile("application", ".properties");
        try {
            Files.writeString(file, "quarkus.native.resources.includes=models.yaml,\\\n    tools/*.yaml\nother=x\n");
            assertEquals(List.of("models.yaml", "tools/*.yaml"), resourceIncludes(file));
        } finally {
            Files.delete(file);
        }
    }

    private static final String EXCLUDE_RESOURCES = "-H:ExcludeResources=";

    /**
     * A class of {@code reads} that an {@code --initialize-at-run-time} name covers, with a resource
     * no glob of {@code includes} matches or an {@code -H:ExcludeResources} pattern drops.
     */
    static List<String> resourceProblems(List<String> arguments, List<String> includes, Map<String, List<String>> reads) {
        var problems = new ArrayList<String>();
        var runTime = names(arguments, "--initialize-at-run-time");
        var matchers = includes.stream().map(glob -> FileSystems.getDefault().getPathMatcher("glob:" + glob)).toList();
        // regex at run time: -H:ExcludeResources takes a pattern, and it drops what it matches even when an include matched it.
        var excluded = arguments.stream().filter(a -> a.startsWith(EXCLUDE_RESOURCES))
                .map(a -> Pattern.compile(propertiesUnescaped(a.substring(EXCLUDE_RESOURCES.length())))).toList();
        for (var entry : reads.entrySet()) {
            var className = entry.getKey();
            if (runTime.stream().noneMatch(name -> covers(name, className))) continue;
            var missing = entry.getValue().stream()
                    .filter(resource -> matchers.stream().noneMatch(m -> m.matches(Path.of(resource)))
                            || excluded.stream().anyMatch(e -> e.matcher(resource).matches()))
                    .toList();
            if (!missing.isEmpty()) {
                problems.add(className + " is initialized at run time, but " + String.join(", ", missing)
                        + " is not in quarkus.native.resources.includes, or an " + EXCLUDE_RESOURCES
                        + " pattern drops it, so the binary cannot read it."
                        + " Add it there, or initialize " + className + " at build time.");
            }
        }
        return problems;
    }

    /**
     * An argument as the builder receives it: the list is read raw from the properties file, a pom's
     * placeholder value included once Maven filters it in, so a backslash escapes the next character.
     */
    private static String propertiesUnescaped(String raw) {
        var value = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            var c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) c = raw.charAt(++i);
            value.append(c);
        }
        return value.toString();
    }

    /**
     * A pom property overrides {@code application.properties}, so a pom that set its own includes
     * would leave the resource guard checking a list its builds do not use.
     */
    @Test
    void noPomSetsTheResourceIncludes() throws IOException {
        for (var pom : POMS) {
            assertFalse(Pattern.compile("<" + Pattern.quote(RESOURCE_INCLUDES_PROPERTY) + "[\\s/>]")
                            .matcher(Files.readString(pom)).find(),
                    pom + " defines " + RESOURCE_INCLUDES_PROPERTY + ", shadowing the list in application.properties"
                            + " that the resource guard checks. Change the list in application.properties instead.");
        }
    }

    /**
     * The resource guard reads only the plain includes key and {@code -H:ExcludeResources}: an excludes
     * glob would drop a resource it counts as included, and a profiled key ({@code %prod.}) would
     * replace the list a native build uses.
     */
    @Test
    void nothingNarrowsOrReplacesTheIncludesTheGuardReads() throws IOException {
        var excludes = "quarkus.native.resources.excludes";
        for (var pom : POMS) {
            assertFalse(Pattern.compile("<" + Pattern.quote(excludes) + "[\\s/>]").matcher(Files.readString(pom)).find(),
                    pom + " sets " + excludes + ", which the resource guard does not read.");
        }
        for (var declaration : List.of(CLI_DECLARATION, PROXY_DECLARATION)) {
            for (var line : Files.readAllLines(declaration).stream().map(String::stripLeading).toList()) {
                assertFalse(line.startsWith(excludes), declaration + " sets " + excludes
                        + ", which the resource guard does not read.");
                assertFalse(line.startsWith("%") && (line.contains("." + RESOURCE_INCLUDES_PROPERTY)
                                || line.contains("." + BUILD_ARGS_PROPERTY) || line.contains("." + excludes)),
                        declaration + " sets a profiled key the guard does not read: " + line);
            }
        }
    }

    /** The globs of a module's {@code quarkus.native.resources.includes}, joined across continuation lines; none when it sets none. */
    private static List<String> resourceIncludes(Path declaration) throws IOException {
        var value = propertyValue(declaration, RESOURCE_INCLUDES_PROPERTY);
        if (value.isBlank()) return List.of();
        return List.of(value.split(",")).stream().map(String::strip).filter(g -> !g.isEmpty()).toList();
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

    /**
     * The rest of {@code line} after {@code key} and its separator, or null when the line sets another
     * key. As in {@link java.util.Properties}, the key may be indented and ends at {@code =},
     * {@code :} or whitespace, and the separator is optional whitespace around at most one {@code =}
     * or {@code :}.
     */
    static String valueAfterKey(String line, String key) {
        var text = stripBlanks(line);
        if (!text.startsWith(key) || text.length() == key.length()) return text.equals(key) ? "" : null;
        var next = text.charAt(key.length());
        if (next != '=' && next != ':' && !isBlank(next)) return null;
        var rest = stripBlanks(text.substring(key.length()));
        if (!rest.isEmpty() && (rest.charAt(0) == '=' || rest.charAt(0) == ':')) rest = stripBlanks(rest.substring(1));
        return rest;
    }

    /** Whitespace as {@link java.util.Properties} reads it: space, tab and form feed alone. */
    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t' || c == '\f';
    }

    private static String stripBlanks(String text) {
        int start = 0;
        while (start < text.length() && isBlank(text.charAt(start))) start++;
        return text.substring(start);
    }

    /** Whether a line continues on the next, as in {@link java.util.Properties}: it ends in an odd number of backslashes. */
    static boolean continues(String line) {
        int backslashes = 0;
        for (int j = line.length() - 1; j >= 0 && line.charAt(j) == '\\'; j--) backslashes++;
        return backslashes % 2 == 1;
    }

    @Test
    void aKeyIsReadWithAnySeparatorPropertiesAccepts() {
        var key = "quarkus.native.resources.includes";
        for (var line : List.of(key + "=a", key + " = a", "  " + key + ":a", key + " a", key + "\t:  a")) {
            assertEquals("a", valueAfterKey(line, key), line);
        }
        assertEquals("", valueAfterKey(key, key));
        assertNull(valueAfterKey(key + "-append=a", key));
        assertNull(valueAfterKey("other=a", key));
        assertTrue(continues("a\\"));
        assertFalse(continues("a\\\\"));
    }

    /** The {@code additional-build-args} value, joined across continuation lines. */
    private static String rawValue(Path declaration) throws IOException {
        assertTrue(Files.exists(declaration), "Expected to find " + declaration.toAbsolutePath()
                + " — tests run from the module directory");
        var value = propertyValue(declaration, BUILD_ARGS_PROPERTY);
        assertFalse(value.isEmpty(), "No " + BUILD_ARGS_PROPERTY + "= entry in " + declaration);
        return value;
    }

    /**
     * A property's value, joined across continuation lines; empty when the file does not set it.
     * A key set twice takes its last value, as {@link java.util.Properties} does.
     */
    private static String propertyValue(Path declaration, String key) throws IOException {
        var value = new StringBuilder();
        var lines = Files.readAllLines(declaration);
        boolean continuesAnother = false;
        for (int i = 0; i < lines.size(); i++) {
            var raw = lines.get(i);
            if (continuesAnother) {                                   // part of another key's value
                continuesAnother = continues(raw);
                continue;
            }
            var line = valueAfterKey(raw, key);
            if (line == null) {
                var text = stripBlanks(raw);
                continuesAnother = !text.startsWith("#") && !text.startsWith("!") && continues(raw);
                continue;
            }
            value.setLength(0);
            while (true) {
                boolean continued = continues(line);                 // properties line continuation
                value.append(continued ? line.substring(0, line.length() - 1) : line);
                if (!continued || ++i >= lines.size()) break;
                line = stripBlanks(lines.get(i));
            }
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
