package dev.incusspawn.command;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import dev.incusspawn.config.Drivers;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.HostRoutes;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.MavenMirrors;
import dev.incusspawn.config.MavenRepositories;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.config.SchemaModeline;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.WorkshopConfig;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import io.hyperfoil.tools.jjq.mapper.JqIgnore;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JSON Schemas editors use, {@code site/schema/{template,tool,config,mcp}.json}, published at
 * {@code https://isx.run/schema/}. The template schema is named by the modeline of the skeleton
 * {@code isx templates new} writes. They are written by hand, so this test is what keeps them true to the
 * loader: their keys are those the generated mappings bind, each has a description, their value sets are
 * the code's, and the built-in templates and tools and the skeleton's examples, uncommented, validate.
 * <p>
 * The schema is stricter than the loader in one way, on purpose: the loader warns about an unknown key
 * and goes on, and the editor underlines it.
 */
@Tag("docs")
class EditorSchemasTest {

    private static final Path SCHEMAS = Path.of("..", "site", "schema");
    private static final Path SCHEMA = SCHEMAS.resolve("template.json");

    /** Bound for isx's own records, never read from what a user writes. */
    private static final Set<String> INTERNAL = Set.of("HostResource.confinedTo");

    private static final Schema COMPILED = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7)
            .getSchema(read(), InputFormat.JSON);

    private static String read() {
        try {
            return Files.readString(SCHEMA);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theSchemaNamesEveryKeyTheLoaderBindsAndNoOther() {
        var problems = new ArrayList<String>();
        compare(ImageDef.class, JqYaml.parse(read()), "", true, Set.of(), problems);
        assertEquals(List.of(), problems);
    }

    @Test
    void theToolSchemaNamesEveryKeyTheLoaderBindsAndNoOther() throws IOException {
        var problems = new ArrayList<String>();
        compare(ToolDef.class, JqYaml.parse(Files.readString(SCHEMAS.resolve("tool.json"))), "", true, Set.of(), problems);
        assertEquals(List.of(), problems);
    }

    @Test
    void theMcpSchemaNamesEveryKeyTheLoaderBindsAndNoOther() throws IOException {
        var problems = new ArrayList<String>();
        // The retired keys load through the any-setter and have no field
        compare(McpConfig.class, JqYaml.parse(Files.readString(SCHEMAS.resolve("mcp.json"))), "", false,
                privateSet(McpConfig.class, "RETIRED"), problems);
        assertEquals(List.of(), problems);
    }

    @Test
    void theConfigSchemaNamesEveryTopLevelKeyTheLoaderBinds() throws IOException {
        var problems = new ArrayList<String>();
        // Namespaces and sections are open: a tool adds its own, and the typed ones hold raw values
        compare(SpawnConfig.class, JqYaml.parse(Files.readString(SCHEMAS.resolve("config.json"))), "", false,
                Set.of(), problems);
        assertEquals(List.of(), problems);
    }

    /** The lists an unknown key is matched against for what it meant (#2463) are the keys the loaders bind. */
    @Test
    void theKeysASuggestionIsTakenFromAreTheSchemasKeys() throws IOException {
        var config = JqYaml.parse(Files.readString(SCHEMAS.resolve("config.json"))).path("properties");
        assertEquals(config.asMap().keySet(), privateSet(SpawnConfig.class, "KEYS"));
        var mcp = new LinkedHashSet<>(JqYaml.parse(Files.readString(SCHEMAS.resolve("mcp.json"))).path("properties").asMap().keySet());
        mcp.removeAll(privateSet(McpConfig.class, "RETIRED"));
        assertEquals(mcp, privateSet(McpConfig.class, "KEYS"));
    }

    @Test
    void theClosedSectionsOfConfigAndMcpNameTheKeysTheirLoadersAccept() throws IOException {
        var config = JqYaml.parse(Files.readString(SCHEMAS.resolve("config.json"))).path("properties");
        var mcp = JqYaml.parse(Files.readString(SCHEMAS.resolve("mcp.json"))).path("properties");
        // Each section below refuses another key, so a key its loader adds would be flagged in every editor
        assertEquals(privateSet(MavenRepositories.class, "KEYS"),
                keysOf(config.path("maven-repositories").path("items")));
        assertEquals(Arrays.stream(MavenRepositories.Confirm.values()).map(MavenRepositories.Confirm::key)
                        .collect(java.util.stream.Collectors.toSet()),
                enumOf(config.path("maven-repositories").path("items").path("properties").path("confirm")));
        assertEquals(privateSet(MavenMirrors.class, "KEYS"), keysOf(config.path("maven-mirrors").path("items")));
        assertEquals(privateSet(dev.incusspawn.config.ConfirmedCache.class, "KEYS"), keysOf(config.path("confirmed-cache")));
        assertEquals(privateSet(HostRoutes.class, "KEYS"), keysOf(config.path("host-routes").path("additionalProperties")));
        assertEquals(privateSet(Drivers.class, "KEYS"), keysOf(config.path("drivers").path("additionalProperties")));
        assertEquals(privateSet(WorkshopConfig.class, "KEYS"), keysOf(config.path("workshop")));
        assertEquals(privateSet(dev.incusspawn.config.HostWriteTuning.class, "KEYS"), keysOf(config.path("host-write-tuning")));
        assertEquals(privateSet(dev.incusspawn.config.RexConfig.class, "KEYS"), keysOf(config.path("rex")));
        assertEquals(privateSet(dev.incusspawn.config.VmConfig.class, "KEYS"), keysOf(config.path("vm")));
        assertEquals(privateSet(McpConfig.class, "HOST_TOOL_KEYS"),
                keysOf(mcp.path("host-tools").path("additionalProperties")));
    }

    /** The keys a section of a schema names, which must refuse any other. */
    private static Set<String> keysOf(JqValue section) {
        assertFalse(section.path("additionalProperties").asBoolean(true), "the section refuses another key");
        return new LinkedHashSet<>(section.path("properties").asMap().keySet());
    }

    private static void compare(Class<?> type, JqValue schema, String prefix, boolean recurse,
                                Set<String> exempt, List<String> problems) {
        var properties = schema.path("properties");
        var bound = new LinkedHashSet<String>();
        for (var field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isAnnotationPresent(JqIgnore.class)
                    || INTERNAL.contains(type.getSimpleName() + "." + field.getName())) continue;
            var jqName = field.getAnnotation(JqName.class);
            var name = jqName != null ? jqName.value() : field.getName();
            bound.add(name);
            var property = properties.path(name);
            if (property.isMissingNode()) {
                problems.add(prefix + name + ": bound by the loader, absent from the schema");
                continue;
            }
            if (property.path("description").isMissingNode()) problems.add(prefix + name + ": no description");
            if (recurse && mappedType(field.getGenericType()) instanceof Class<?> entry) {
                var inner = !property.path("items").isMissingNode() ? property.path("items")
                        : property.path("additionalProperties").isObject() ? property.path("additionalProperties") : property;
                compare(entry, inner, prefix + name + ".", true, Set.of(), problems);
            }
        }
        if (properties.isObject()) {
            for (var key : properties.asMap().keySet()) {
                if (!bound.contains(key) && !exempt.contains(key)) problems.add(prefix + key + ": in the schema, not bound by the loader");
            }
        }
    }

    private static Class<?> mappedType(Type type) {
        if (type instanceof ParameterizedType p) {
            var args = p.getActualTypeArguments();
            return mappedType(args[args.length - 1]);
        }
        return type instanceof Class<?> c && c.isAnnotationPresent(JqMapped.class) ? c : null;
    }

    @Test
    void theValueSetsAreTheCodes() {
        var schema = JqYaml.parse(read());
        assertEquals(Set.of("container", "vm", "kvm"), enumOf(schema.path("properties").path("type")));
        assertEquals(Arrays.stream(EnvEntry.Strategy.class.getEnumConstants())
                        .map(EnvEntry.Strategy::wireName).collect(java.util.stream.Collectors.toSet()),
                enumOf(schema.path("properties").path("env").path("items").path("properties").path("strategy")));
        assertEquals(hostResourceModes(),
                enumOf(schema.path("properties").path("host-resources").path("items").path("properties").path("mode")));
    }

    private static Set<String> hostResourceModes() {
        return privateSet(ImageDef.class.getClassLoader(), "dev.incusspawn.config.TemplateValidator", "VALID_HR_MODES");
    }

    private static Set<String> privateSet(Class<?> owner, String name) {
        return privateSet(owner.getClassLoader(), owner.getName(), name);
    }

    /** A constant the code validates against, so the schema's value set is compared with it, never retyped. */
    @SuppressWarnings("unchecked")
    private static Set<String> privateSet(ClassLoader loader, String owner, String name) {
        try {
            var field = Class.forName(owner, true, loader).getDeclaredField(name);
            field.setAccessible(true);
            return new LinkedHashSet<>((java.util.Collection<String>) field.get(null));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theToolSchemasValueSetsAreTheCodes() throws IOException {
        var schema = JqYaml.parse(Files.readString(SCHEMAS.resolve("tool.json")));
        var proxy = schema.path("properties").path("proxy").path("properties");
        assertEquals(privateSet(ToolDefValidator.class, "VALID_AUTH_TYPES"),
                enumOf(proxy.path("auth").path("items").path("properties").path("type")));
        assertEquals(privateSet(ToolDefValidator.class, "VALID_PARAM_TYPES"),
                enumOf(schema.path("properties").path("parameters").path("additionalProperties")
                        .path("properties").path("type")));
        var architectures = privateSet(ToolDefValidator.class, "VALID_ARCHITECTURES");
        assertEquals(architectures, enumOf(schema.path("properties").path("architectures").path("items")));
        assertEquals(architectures, enumOf(schema.path("properties").path("downloads").path("items")
                .path("properties").path("arch")));
    }

    @Test
    void theBuiltInToolsValidateAgainstTheToolSchema() throws IOException {
        var schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7)
                .getSchema(Files.readString(SCHEMAS.resolve("tool.json")), InputFormat.JSON);
        for (var file : ToolDefLoader.BUILTIN_TOOLS) {
            var path = Path.of("..", "common", "src", "main", "resources", "tools", file);
            assertTrue(Files.exists(path), path.toString());
            var errors = schema.validate(JqYaml.parse(Files.readString(path)).toJsonString(), InputFormat.JSON);
            assertTrue(errors.isEmpty(), file + ": " + errors);
        }
    }

    /** A built-in definition is what people copy, so it names its schema the way the skeleton does. */
    @Test
    void theBuiltInTemplatesAndToolsNameTheirSchemaOnTheFirstLine() throws IOException {
        var resources = Path.of("..", "common", "src", "main", "resources");
        var missing = new ArrayList<String>();
        for (var file : ImageDef.BUILTIN_FILES) {
            checkModeline(resources.resolve("images").resolve(file), "template", missing);
        }
        for (var file : ToolDefLoader.BUILTIN_TOOLS) {
            checkModeline(resources.resolve("tools").resolve(file), "tool", missing);
        }
        assertEquals(List.of(), missing);
    }

    /** The project templates this repository ships carry the header too, and take the schema they name. */
    @Test
    void theRepositorysProjectTemplatesNameAndTakeTheirSchema() throws IOException {
        var missing = new ArrayList<String>();
        for (var dir : List.of(Path.of("..", ".incus-spawn", "images"), Path.of("..", "bench", ".incus-spawn", "images"))) {
            try (var files = Files.list(dir)) {
                for (var path : files.filter(ToolDefLoader::isToolFile).sorted().toList()) {
                    checkModeline(path, "template", missing);
                    assertValid(path.toString(), Files.readString(path));
                }
            }
        }
        assertEquals(List.of(), missing);
    }

    private static void checkModeline(Path path, String kind, List<String> missing) throws IOException {
        var expected = "# yaml-language-server: $schema=https://isx.run/schema/" + kind + ".json";
        if (!Files.readAllLines(path).getFirst().equals(expected)) {
            missing.add(path.getFileName().toString());
        }
    }

    @Test
    void theMcpAndConfigSchemasTakeTheirDocumentedExamples() throws IOException {
        var mcp = compiled("mcp.json");
        var config = compiled("config.json");
        assertEquals(List.of(), errors(mcp, """
                templates: [tpl-java, tpl-dev]
                max-instances: 8
                summary-model: haiku
                host-tools:
                  instance-inventory:
                    command: ~/incus-spawn/scripts/instance-inventory.sh
                    description: Read-only inventory of stopped isx instances
                    timeout: 300
                    min-interval: 10
                """));
        assertFalse(errors(mcp, "templatez: [a]\n").isEmpty(), "a mistyped key makes mcp.yaml invalid");
        assertFalse(errors(mcp, "host-tools: {x: {description: d}}\n").isEmpty(), "a host tool needs a command");
        assertEquals(List.of(), errors(config, """
                claude:
                  accounts:
                    acme: {type: vertex, cloudMlRegion: europe-west1, vertexProjectId: acme-prod}
                  default: acme
                github: {accounts: {bot: {token: t, email: b@example.com}}, default: bot}
                git-cache: {snapshot-max-mib: 16384, max-age-days: 7}
                git-transfer: {stall: 5m, timeout: 3h}
                host-routes:
                  work.isx.internal: {target: "127.0.0.1:7070", templates: [tpl-isx-agent]}
                exposed-host-ports: [11434]
                maven-mirrors: [{repository: "https://a/", mirror: "https://b/"}]
                drivers: {orca: {destroy: true}}
                host-ca: {propagate: true}
                workshop: {templates-dir: "~/incus-spawn-templates/images"}
                host-write-tuning: {offer: false}
                rex: {tailscale: auto, tailscale-port-range: "41000-41999"}
                vm: {memory: 50%}
                artifactory: {token: x}
                """));
        assertFalse(errors(config, "workshop: {unknown-key: \"x\"}\n").isEmpty(), "an unknown workshop key is flagged");
        assertFalse(errors(config, "host-ca: {propagate: maybe}\n").isEmpty(), "a wrong value is flagged");
        assertFalse(errors(config, "rex: {tailscale: maybe}\n").isEmpty(), "a rex.tailscale isx does not know is flagged");
        assertEquals(List.of(), errors(config, "rex: {tailscale: false}\n"));
        assertEquals(List.of(), errors(config, "vm: {memory: 20GiB}\n"));
        assertFalse(errors(config, "vm: {memory: 8192}\n").isEmpty(), "a size without its unit is flagged");
        // What HostCaConfig.of honours
        assertEquals(List.of(), errors(config, "host-ca: true\n"));
        assertEquals(List.of(), errors(config, "host-ca: {propagate: \"true\"}\n"));
        // What the loaders drop an entry for lacking
        assertFalse(errors(config, "maven-repositories: [{url: \"https://a/\", access: public}]\n").isEmpty(),
                "a repository needs confirm: and replaces-releases:");
        assertFalse(errors(config, "host-routes: {a.isx.internal: {target: \"127.0.0.1:1\"}}\n").isEmpty(),
                "a route needs templates:");
        assertFalse(errors(config, "host-routes: {a.isx.internal: {target: \"127.0.0.1:1\", templates: [\" \"]}}\n").isEmpty(),
                "a blank template name is flagged");
        assertFalse(errors(config, "maven-mirrors: [{repository: \"https://a/\"}]\n").isEmpty(),
                "a mirror entry needs mirror:");
        assertFalse(errors(config, """
                maven-repositories: [{url: "https://a/", access: private, confirm: checksum-header, replaces-releases: false}]
                """).isEmpty(), "a private repository needs credentials:");
        assertFalse(errors(config, """
                maven-repositories: [{url: "https://a/", access: public, credentials: x, confirm: sidecar, replaces-releases: false}]
                """).isEmpty(), "credentials: is only for a private repository");
        // What Drivers and HostCaConfig.of read as nothing granted
        assertEquals(List.of(), errors(config, "drivers: {orca:}\n"));
        assertEquals(List.of(), errors(config, "host-ca: {propagate:}\n"));
    }

    private static Schema compiled(String file) throws IOException {
        return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7)
                .getSchema(Files.readString(SCHEMAS.resolve(file)), InputFormat.JSON);
    }

    private static List<String> errors(Schema schema, String yaml) {
        return schema.validate(JqYaml.parse(yaml).toJsonString(), InputFormat.JSON).stream()
                .map(Object::toString).toList();
    }

    private static Set<String> enumOf(JqValue property) {
        var values = new LinkedHashSet<String>();
        property.path("enum").asList().forEach(v -> values.add(v.asText()));
        return values;
    }

    @Test
    void theBuiltInTemplatesValidate() throws Exception {
        for (var file : ImageDef.BUILTIN_FILES) {
            try (var in = ImageDef.class.getResourceAsStream("/images/" + file)) {
                assertValid(file, new String(in.readAllBytes()));
            }
        }
    }

    @Test
    void everyBuiltInDefinitionOpensWithItsSchemaLine() throws IOException {
        var resources = Path.of("..", "common", "src", "main", "resources");
        var missing = new ArrayList<String>();
        for (var kind : Map.of("images", SchemaModeline.TEMPLATE, "tools", SchemaModeline.TOOL).entrySet()) {
            try (var files = Files.list(resources.resolve(kind.getKey()))) {
                for (var file : files.filter(f -> f.toString().endsWith(".yaml")).toList()) {
                    if (!Files.readAllLines(file).getFirst().equals(kind.getValue().line())) missing.add(file.toString());
                }
            }
        }
        assertEquals(List.of(), missing, "built-in definitions that do not open with the schema line an editor reads");
    }

    @Test
    void theSkeletonsExamplesUncommentedValidate() {
        assertValid("skeleton", TemplateSkeletonTest.uncommented(TemplatesCommand.FULL_SKELETON));
    }

    @Test
    void anUnknownKeyAndAWrongValueAreRefused() {
        assertFalse(errors("name: tpl-x\npackges: [a]\n").isEmpty(), "a misspelled key is flagged");
        assertFalse(errors("name: tpl-x\ntype: lxc\n").isEmpty(), "a type outside the set is flagged");
        assertFalse(errors("description: no name\n").isEmpty(), "name is required");
        assertTrue(errors("name: tpl-x\ndeprecated: true\ntools: [a, {b: {c: d}}]\n").isEmpty());
        // An empty value: sets the variable empty, and an empty separator: is the default
        assertEquals(List.of(), errors("name: tpl-x\nenv: [{name: A, value:, strategy: append, separator:}]\n"));
        assertFalse(errors("name: tpl-x\nenv: [{name: A}]\n").isEmpty(), "an env entry needs value:");
    }

    private static void assertValid(String what, String yaml) {
        assertEquals(List.of(), errors(yaml), what + " against the template schema");
    }

    private static List<String> errors(String yaml) {
        return COMPILED.validate(JqYaml.parse(yaml).toJsonString(), InputFormat.JSON).stream()
                .map(Object::toString).toList();
    }
}
