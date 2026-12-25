package dev.incusspawn.tool;

import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.NamespaceName;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.YamlErrors;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ResolvedToolProxy;
import dev.incusspawn.proxy.ToolProxyResolver;
import dev.incusspawn.util.OutputFormat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class ToolDefValidator {

    public record ValidationResult(List<String> errors, List<String> warnings) {
        public boolean hasErrors() { return !errors.isEmpty(); }
        public boolean hasWarnings() { return !warnings.isEmpty(); }
    }

    private static final Set<String> VALID_PARAM_TYPES = Set.of(
            "string", "integer", "boolean", "enum");
    /** The architectures as {@code architectures} and a download's {@code arch} spell them. */
    static final Set<String> VALID_ARCHITECTURES = Set.of("x86_64", "aarch64");
    private static final Set<String> VALID_AUTH_TYPES = Set.of(
            "basic", "bearer", "header");

    /** {@code loginctl}, any options, then {@code enable-linger}, within one command. */
    private static final Pattern ENABLE_LINGER = Pattern.compile("\\bloginctl\\b[^\\n;&|]*\\benable-linger\\b");

    /**
     * A recursive {@code chown} of agentuser's home or a hidden directory in it, within one command
     * and with no {@code ||} to handle its failure.
     */
    private static final Pattern RECURSIVE_HOME_CHOWN = Pattern.compile(
            "\\bchown(?=[^\\n;&|]*\\s(?:-[A-Za-z]*R|--recursive\\b))"
                    + "[^\\n;&|]*?\\s[\"']?(/home/agentuser(?:/\\.[^\\s;&|\"']*|/?(?=[\\s;&|\"']|$)))"
                    + "(?![^\\n;|]*\\|\\|)");

    /** As {@link #validate(Path)}, for {@code yaml}, the text of the file named {@code name}. */
    public static ValidationResult validate(String yaml, String name) {
        var errors = new ArrayList<String>();
        var warnings = new ArrayList<String>();
        ToolDef def;
        try {
            def = ToolDef.loadFromStream(new java.io.ByteArrayInputStream(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (IOException e) {
            errors.add(YamlErrors.friendly(name, e));
            return new ValidationResult(errors, warnings);
        }
        validateDef(def, errors, warnings);
        return new ValidationResult(errors, warnings);
    }

    public static ValidationResult validate(Path file) {
        var errors = new ArrayList<String>();
        var warnings = new ArrayList<String>();

        ToolDef def;
        try {
            def = dev.incusspawn.config.Jjq.toolDef(
                    dev.incusspawn.config.DefinitionFiles.readNamed(file));
        } catch (IOException e) {
            errors.add(YamlErrors.friendly(file.getFileName().toString(), e));
            return new ValidationResult(errors, warnings);
        }

        validateDef(def, errors, warnings);
        return new ValidationResult(errors, warnings);
    }

    public static void validateDef(ToolDef def, List<String> errors, List<String> warnings) {
        warnings.addAll(def.unknownKeyWarnings());
        if (def.getName() == null || def.getName().isBlank()) {
            errors.add("'name' field is required and must not be blank");
            return;
        }
        // Stop here: every message below names the tool as it is, which may hold escape sequences
        var invalidName = invalidName(def.getName());
        if (invalidName != null) {
            errors.add(invalidName);
            return;
        }

        for (var conflict : def.getConflicts()) {
            // An error: every chain that installs the tool would be refused
            if (def.getName().equals(conflict)) {
                errors.add("'" + def.getName() + "' lists itself under 'conflicts', so no template could install it");
            }
        }

        for (var dl : def.getDownloads()) {
            // An error: the build fails on it, after every earlier step has run
            if (dl.getUrl() == null || dl.getUrl().isBlank()) {
                errors.add("download entry in '" + def.getName() + "' is missing a 'url'");
            }
            var hasExtract = dl.getExtract() != null && !dl.getExtract().isBlank();
            var hasDestinationFile = dl.getDestinationFile() != null
                    && !dl.getDestinationFile().isBlank();
            if (!hasExtract && !hasDestinationFile) {
                errors.add("download entry in '" + def.getName()
                        + "' must set 'extract', 'destination_file', or both");
            }
            // Compared as written: any other spelling never matches, so the download never runs
            if (dl.getArch() != null && !VALID_ARCHITECTURES.contains(dl.getArch())) {
                errors.add(OutputFormat.oneLine("download entry in '" + def.getName() + "' has arch '" + dl.getArch()
                        + "'; use x86_64 or aarch64"));
            }
        }

        for (var arch : def.getArchitectures()) {
            // An error: a misspelt architecture would refuse every build of the tool
            if (!VALID_ARCHITECTURES.contains(arch)) {
                errors.add(OutputFormat.oneLine("architectures in '" + def.getName() + "' names '" + arch
                        + "'; use x86_64 or aarch64"));
            }
        }

        // The refusals tolerate bare keys; the checks below read the entries, so stop before them
        // Reads only the steps, so a bare key elsewhere does not hide it
        warnings.addAll(lingersThroughLoginctl(def));
        warnings.addAll(ownsHomeRecursively(def));
        warnings.addAll(unappliedReconfigures(def));

        var bareKeys = bareKeys(def);
        errors.addAll(refusals(def, bareKeys));
        if (!bareKeys.isEmpty()) return;

        warnings.addAll(takesTheShellMenusOwnKey(def));

        for (var entry : def.getParameters().entrySet()) {
            var name = entry.getKey();
            var param = entry.getValue();
            if (param.getType() != null && !VALID_PARAM_TYPES.contains(param.getType())) {
                warnings.add("parameter '" + name + "' has invalid type '" + param.getType()
                        + "' — must be one of: string, integer, boolean, enum");
            }
            if ("enum".equals(param.getType())
                    && param.getOptions().isEmpty()) {
                warnings.add("parameter '" + name + "' is type 'enum' but has no 'options' defined");
            }
            if ("integer".equals(param.getType())
                    && param.getMin() != null && param.getMax() != null
                    && param.getMin() > param.getMax()) {
                warnings.add("parameter '" + name + "' has min (" + param.getMin()
                        + ") greater than max (" + param.getMax() + ")");
            }
        }

        var proxyDef = def.getProxy();
        if (proxyDef != null) {
            var configMap = proxyDef.getConfiguration();
            var ns = proxyDef.getConfigNamespace();

            boolean hasAuth = !proxyDef.getAuth().isEmpty();
            boolean hasUnscopedConfigPaths = configMap.values().stream()
                    .anyMatch(c -> !c.getConfigPath().isBlank() && proxyDef.namespaceOf(c).isBlank());
            if (hasAuth && hasUnscopedConfigPaths) {
                errors.add("proxy for '" + def.getName()
                        + "' has config-path entries but no 'config-namespace'");
            }

            for (var ce : configMap.entrySet()) {
                var config = ce.getValue();
                if (!config.getConfigPath().isBlank() && !config.getValue().isBlank()) {
                    errors.add("configuration '" + ce.getKey() + "' in proxy for '"
                            + def.getName() + "' has both 'config-path' and 'value' — use one or the other");
                }
                if (ns != null && !ns.isBlank() && config.getConfigPath().contains(".")) {
                    warnings.add(OutputFormat.oneLine("configuration '" + ce.getKey() + "' in proxy for '"
                            + def.getName() + "': config-path '" + config.getConfigPath()
                            + "' contains a dot — paths are relative to config-namespace, not absolute"));
                }
                // An unsound check could send the key where its proxy entry never does (#2566)
                var checkProblem = config.getCheck() == null ? null : SecretCheck.problem(proxyDef, ce.getKey());
                if (checkProblem != null) {
                    errors.add(OutputFormat.oneLine("configuration '" + ce.getKey() + "' in proxy for '"
                            + def.getName() + "': " + checkProblem));
                }
                if (!config.isSelfResolving() && config.getDescription().isBlank()) {
                    warnings.add("configuration '" + ce.getKey() + "' in proxy for '"
                            + def.getName() + "' has no description (needed for interactive setup)");
                }
            }

            for (var ae : proxyDef.getAuth()) {
                if (ae.getDomains().isEmpty()) {
                    errors.add("auth entry in proxy for '" + def.getName() + "' is missing 'domains'");
                    continue;
                }
                var authType = ae.getType();
                if ("anthropic".equals(authType)) {
                    errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                            + "': auth type 'anthropic' is reserved for the built-in Claude tool");
                } else if (authType == null || !VALID_AUTH_TYPES.contains(authType)) {
                    errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                            + "' has invalid auth type '" + authType + "' — must be one of: basic, bearer, header");
                }
                if ("header".equals(authType)) {
                    if (ae.getName() == null || ae.getName().isBlank()) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "': header auth requires 'name'");
                    }
                    if (ae.getValue() == null || ae.getValue().isBlank()) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "': header auth requires 'value'");
                    }
                } else if ("bearer".equals(authType)) {
                    if (ae.getToken() == null || ae.getToken().isBlank()) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "': bearer auth requires 'token'");
                    }
                } else if ("basic".equals(authType)) {
                    if (ae.getUsername() == null || ae.getUsername().isBlank()) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "': basic auth requires 'username'");
                    }
                    if (ae.getPassword() == null || ae.getPassword().isBlank()) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "': basic auth requires 'password'");
                    }
                }

                var listKey = ae.getForEach();
                if (listKey != null) {
                    var list = configMap.get(listKey);
                    if (list != null && list.isList()) {
                        for (var domain : ae.getDomains()) {
                            if (!isLoneRef(domain) || ToolProxyResolver.listField(proxyDef, refOf(domain)) == null
                                    || !ToolProxyResolver.isListRef(proxyDef, listKey, refOf(domain))) {
                                errors.add(OutputFormat.oneLine("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                        + "': with for-each, each domain must be one field of a " + listKey
                                        + " item alone, such as '${" + listKey + ".host}'"));
                            }
                        }
                    }
                }
                var allRefs = new ArrayList<>(ToolProxyResolver.extractReferencedKeys(ae));
                allRefs.addAll(ToolProxyResolver.extractDomainKeys(ae));
                for (var ref : allRefs.stream().distinct().toList()) {
                    if (configMap.containsKey(ref) && configMap.get(ref).isList()) {
                        errors.add(OutputFormat.oneLine("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "' references the list '${" + ref + "}' -- name one of its fields, as '${"
                                + ref + ".<field>}', in an entry with for-each: " + ref));
                    } else if (!configMap.containsKey(ref) && ref.contains(".")
                            && ToolProxyResolver.isListRef(proxyDef, ref.substring(0, ref.indexOf('.')), ref)
                            && (listKey == null || !ToolProxyResolver.isListRef(proxyDef, listKey, ref))) {
                        errors.add(OutputFormat.oneLine("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "' references '${" + ref + "}', which only an entry with for-each: "
                                + ref.substring(0, ref.indexOf('.')) + " reads"));
                    }
                }

                for (var ref : ToolProxyResolver.extractDomainKeys(ae)) {
                    if (listKey != null && ToolProxyResolver.isListRef(proxyDef, listKey, ref)) {
                        var field = ToolProxyResolver.listField(proxyDef, ref);
                        if (field != null && field.isSecret()) {
                            errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                    + "' references secret '${" + ref + "}' in domains -- a domain is written to DNS,"
                                    + " certificates and logs, so it cannot come from a secret");
                        }
                        continue;
                    }
                    var entry = configMap.get(ref);
                    if (entry == null) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "' references '${" + ref + "}' in domains, which is not defined in configuration");
                    } else if (entry.isSecret()) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "' references secret '${" + ref + "}' in domains -- a domain is written to DNS,"
                                + " certificates and logs, so it cannot come from a secret");
                    }
                }

                for (var domain : ae.getDomains()) {
                    if (ToolProxyResolver.isConfiguredDomain(domain) && domain.contains("*")) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "': configured domain '" + domain + "' is a wildcard -- a configured domain"
                                + " names its hosts exactly, so write each one in config.yaml");
                    }
                    if (ToolProxyResolver.isConfiguredDomain(domain)) continue;
                    var bare = domain.startsWith("*.") ? domain.substring(2) : domain;
                    if (ProxyConfig.builtinInterceptedDomains().contains(bare)) {
                        warnings.add("auth entry for '" + domain + "' in '" + def.getName()
                                + "': domain is handled by a built-in proxy handler (caching/relay)"
                                + " — tool proxy credential injection will not take effect for this domain");
                    }
                }

                var refs = ToolProxyResolver.extractReferencedKeys(ae);
                for (var ref : refs) {
                    if (listKey != null && ToolProxyResolver.isListRef(proxyDef, listKey, ref)) continue;
                    if (!configMap.containsKey(ref) && ref.contains(".")
                            && ToolProxyResolver.isListRef(proxyDef, ref.substring(0, ref.indexOf('.')), ref)) continue;
                    if (!configMap.containsKey(ref)) {
                        errors.add("auth entry for " + ae.getDomains() + " in '" + def.getName()
                                + "' references '${" + ref + "}' which is not defined in configuration");
                    }
                }
            }

            var exported = YamlToolSetup.placeholderCandidates(def);
            for (var placeholder : new YamlToolSetup(def).declaredPlaceholders()) {
                var problem = placeholder.problem();
                if (!problem.isEmpty()) {
                    errors.add("placeholder in proxy for '" + def.getName() + "': " + problem);
                } else if (!exported.contains(placeholder.env())) {
                    errors.add("placeholder " + placeholder.env() + " in proxy for '" + def.getName()
                            + "' is not a variable its env: entries set -- a start only fills one the tool sets outright");
                } else if (def.getEnv().stream().anyMatch(e -> placeholder.env().equals(e.getName())
                        && (e.getValue() == null || !e.getValue().startsWith(placeholder.staticValuePrefix())))) {
                    errors.add("placeholder " + placeholder.env() + " in proxy for '" + def.getName()
                            + "' must be set to a value starting with '" + placeholder.staticValuePrefix()
                            + "' -- a start replaces only the build's own placeholder");
                }
            }
            if (errors.isEmpty()) {
                warnings.addAll(new dev.incusspawn.proxy.ProofCarriers(List.of(new YamlToolSetup(def)))
                        .warningsForNamespace(proxyDef.getConfigNamespace()));
            }
        }
    }

    /**
     * A warning for a tool that enables lingering with {@code loginctl}, which needs logind, and so
     * a system bus, running during the build: a box being built has neither, and the build fails
     * at that step (#1520). Reported by the loader too, since user tools reach no other check.
     */
    public static List<String> lingersThroughLoginctl(ToolDef def) {
        if (commandLines(def).noneMatch(line -> ENABLE_LINGER.matcher(line).find())) return List.of();
        return List.of(OutputFormat.oneLine("a build step in '" + def.getName() + "' runs 'loginctl enable-linger',"
                + " which fails without logind running during the build: write /var/lib/systemd/linger/<user> instead,"
                + " and list dbus-broker and systemd-pam in 'packages' so logind starts at boot"));
    }

    /**
     * A warning for each path of agentuser's home that a step owns with {@code chown -R}: it fails
     * the build of a template that mounts a read-only host resource below the path (#3705). Only
     * validation reports it, not the loader, since the tool works in every other template.
     */
    static List<String> ownsHomeRecursively(ToolDef def) {
        return commandLines(def).flatMap(line -> RECURSIVE_HOME_CHOWN.matcher(line).results())
                .map(match -> match.group(1)).distinct()
                .map(path -> OutputFormat.oneLine("a build step in '" + def.getName() + "' runs 'chown -R' on " + path
                        + ", which fails the build of a template that mounts a read-only host resource below it:"
                        + " create the files in 'run_as_user' instead, or name each path the tool creates in a chown without -R"))
                .toList();
    }

    /**
     * A warning for each shell-menu action whose shortcut is a key of the menu's own entries
     * ({@link ShellMenu#ownEntryFor}): the menu leaves it out and warns on every shell, so its
     * author hears of it here once.
     */
    static List<String> takesTheShellMenusOwnKey(ToolDef def) {
        var warnings = new ArrayList<String>();
        for (var action : def.getActions()) {
            if (!action.isShellMenu() || !YamlToolAction.TYPE_URL.equals(action.getType())) continue;
            var shortcut = action.getShortcut();
            var ownEntry = shortcut != null && shortcut.length() == 1 ? ShellMenu.ownEntryFor(shortcut.charAt(0)) : null;
            if (ownEntry != null) {
                warnings.add(OutputFormat.oneLine("action '" + action.getLabel() + "' in '" + def.getName()
                        + "' has the shortcut " + shortcut + ", the shell menu's own key " + ownEntry + ","
                        + " so the menu leaves it out: choose another key"));
            }
        }
        return warnings;
    }

    /**
     * A warning for each reconfigurable parameter that a step or a {@code files:} entry reads and
     * the {@code reconfigure:} section does not repeat: a child's change of it would report success
     * and leave that step's result at the ancestor's value (#2829). Without the section the whole
     * install runs again, so every use is applied.
     */
    static List<String> unappliedReconfigures(ToolDef def) {
        var reconfigure = def.getReconfigure();
        if (reconfigure == null) return List.of();
        var repeated = new java.util.HashSet<String>();
        repeated.addAll(reconfigure.getRun());
        repeated.addAll(reconfigure.getRunAsUser());
        var uses = new ArrayList<String>();
        def.getRun().stream().filter(step -> !repeated.contains(step)).forEach(uses::add);
        def.getRunAsUser().stream().filter(step -> !repeated.contains(step)).forEach(uses::add);
        for (var file : def.getFiles()) {
            uses.add(String.valueOf(file.getPath()));
            uses.add(String.valueOf(file.getContent()));
        }
        var warnings = new ArrayList<String>();
        def.getParameters().forEach((name, param) -> {
            if (param == null || !param.isReconfigurable()) return;
            var reference = "${param_" + name + "}";
            if (uses.stream().anyMatch(use -> use.contains(reference))) {
                warnings.add(OutputFormat.oneLine("'" + def.getName() + "' reads " + reference
                        + " in a step or file its reconfigure section does not repeat, so a child template's change of '"
                        + name + "' does not reach it: repeat the step under reconfigure, write the file from a step there, or leave the section out to run the whole install"));
            }
        });
        return warnings;
    }

    /** The lines of {@link #buildSteps}, a backslash-continued one whole, without the comment lines. */
    private static Stream<String> commandLines(ToolDef def) {
        return buildSteps(def).flatMap(step -> step.replace("\\\n", " ").lines())
                .filter(line -> !line.strip().startsWith("#"));
    }

    /** The tool's shell steps, root's and the user's, its {@code reconfigure:} section's included. */
    static Stream<String> buildSteps(ToolDef def) {
        var reconfigure = def.getReconfigure();
        var steps = Stream.of(def.getRun(), def.getRunAsUser());
        if (reconfigure != null) steps = Stream.concat(steps, Stream.of(reconfigure.getRun(), reconfigure.getRunAsUser()));
        return steps.flatMap(List::stream);
    }

    /** Why a definition is refused where definitions load, or null when it is not. */
    public static String refusal(ToolDef def) {
        var refusals = refusals(def, bareKeys(def));
        return refusals.isEmpty() ? null : refusals.getFirst();
    }

    /**
     * Every reason a definition is refused where definitions load, in the order {@link #refusal}
     * names the first. Each check tolerates bare keys, so {@code validateDef} reports them all in
     * one pass. {@code bareKeys} is what {@link #bareKeys} returns for {@code def}.
     */
    private static List<String> refusals(ToolDef def, List<String> bareKeys) {
        var refusals = new ArrayList<>(bareKeys);
        var invalidName = invalidName(def.getName());
        if (invalidName != null) refusals.addFirst(invalidName);
        var invalidNamespace = invalidNamespace(def);
        if (invalidNamespace != null) refusals.add(invalidNamespace);
        refusals.addAll(invalidPathScopes(def));
        refusals.addAll(invalidMcpServers(def));
        refusals.addAll(invalidLists(def));
        refusals.addAll(invalidFileMerges(def));
        refusals.addAll(invalidFileModes(def));
        refusals.addAll(invalidResources(def));
        return refusals;
    }

    /**
     * Every {@code resources.memory} amount that names a parameter the tool does not declare, or
     * one without a default size, as an error (#2355). Such a tool is refused where
     * definitions load, since its figure would otherwise count nothing for that amount.
     */
    public static List<String> invalidResources(ToolDef def) {
        var errors = new ArrayList<String>();
        var resources = def.getResources();
        for (var amount : java.util.Arrays.asList(resources.resident(), resources.peak())) {
            if (amount == null || amount.parameter() == null) continue;
            var param = def.getParameters().get(amount.parameter());
            if (!def.getParameters().containsKey(amount.parameter())) {
                errors.add(OutputFormat.oneLine("resources.memory in '" + def.getName() + "' names the parameter '"
                        + amount.parameter() + "', which the tool does not declare"));
            } else if (param != null && param.getDefault() == null) {
                // A template that leaves it unset would count nothing for this amount
                errors.add(OutputFormat.oneLine("resources.memory in '" + def.getName() + "' reads the parameter '"
                        + amount.parameter() + "', which has no default size"));
            } else if (param != null && dev.incusspawn.util.MemorySize.parse(param.getDefault()) < 0) {
                errors.add(OutputFormat.oneLine("resources.memory in '" + def.getName() + "' reads the parameter '"
                        + amount.parameter() + "', whose default '" + param.getDefault() + "' is not a size"));
            }
        }
        return errors;
    }

    /**
     * Every key under {@code parameters:} or {@code proxy.configuration:} left without a
     * definition ({@code flavour:} with nothing under it, which arrives as null), as an error.
     * Such a tool is refused where definitions load, like an invalid namespace: a bare key has
     * no meaning of its own, and no default is implied (#1475).
     */
    public static List<String> bareKeys(ToolDef def) {
        var errors = new ArrayList<String>();
        def.getParameters().forEach((name, param) -> {
            if (param == null) {
                errors.add(OutputFormat.oneLine("parameter '" + name + "' in '" + def.getName() + "' has no definition"));
            }
        });
        if (def.getProxy() != null) {
            def.getProxy().getConfiguration().forEach((key, entry) -> {
                if (entry == null) {
                    errors.add(OutputFormat.oneLine("configuration '" + key + "' in proxy for '" + def.getName()
                            + "' has no definition"));
                }
            });
        }
        return errors;
    }

    /**
     * Every {@code files:} entry with a {@code merge:} that cannot be carried out, as an error: a
     * value other than {@code json}, or content that is not a JSON object. Such a tool is refused
     * where definitions load, since an unknown value would otherwise replace the file it was meant
     * to add to.
     */
    public static List<String> invalidFileMerges(ToolDef def) {
        var errors = new ArrayList<String>();
        for (var file : def.getFiles()) {
            if (file == null || file.getMerge() == null) continue;
            var where = "files entry '" + file.getPath() + "' in '" + def.getName() + "'";
            if (!file.mergesJson()) {
                errors.add(OutputFormat.oneLine(where + " has merge '" + file.getMerge()
                        + "'; the only value is '" + ToolDef.FileEntry.MERGE_JSON + "'"));
                continue;
            }
            var invalid = JsonFileMerge.invalidEntry(file.getContent(), def.getParameters());
            if (invalid != null) {
                errors.add(OutputFormat.oneLine(where + " merges JSON, but " + invalid));
            }
        }
        return errors;
    }

    /** Three octal digits, with an optional leading 0: no setuid, setgid or sticky bit (#3287). */
    private static final Pattern FILE_MODE = Pattern.compile("0?[0-7]{3}");

    /**
     * Every {@code files:} entry whose {@code mode:} cannot be carried out, as an error: one that
     * is not three octal digits (an optional leading 0 aside), and one on an entry that merges,
     * which adds to a file another writer made and so leaves its mode to that writer (#3287).
     * The setuid, setgid and sticky bits are refused, since a file entry's mode is for making a
     * script executable.
     */
    public static List<String> invalidFileModes(ToolDef def) {
        var errors = new ArrayList<String>();
        for (var file : def.getFiles()) {
            if (file == null || file.getMode() == null) continue;
            var where = "files entry '" + file.getPath() + "' in '" + def.getName() + "'";
            if (!FILE_MODE.matcher(file.getMode()).matches()) {
                errors.add(OutputFormat.oneLine(where + " has mode '" + file.getMode()
                        + "'; a mode is three octal digits, such as '0755', without the setuid, setgid or sticky bit"));
            } else if (file.mergesJson()) {
                errors.add(OutputFormat.oneLine(where + " sets a mode and merges JSON; a merged file keeps the mode it has"));
            }
        }
        return errors;
    }

    /**
     * Every {@code mcp:} entry that cannot be registered with an agent ({@link McpServer#problem}),
     * every name declared twice, and every {@code bearer-token-env} that is not one of the tool's
     * own {@code proxy.placeholders}, as an error: a token reaches a server only as a proof the
     * proxy checks before it injects the account's credential. Such a tool is refused where definitions load:
     * an agent would get a server other than the one declared, or none.
     */
    public static List<String> invalidMcpServers(ToolDef def) {
        var errors = new ArrayList<String>();
        var names = new java.util.HashSet<String>();
        // The variables a start fills with this tool's proof, which the proxy checks before it injects
        // (declared and exported, since a start only replaces a variable the build set)
        var exported = YamlToolSetup.placeholderCandidates(def);
        var placeholders = def.getProxy() == null ? java.util.Set.<String>of()
                : def.getProxy().getPlaceholders().stream().filter(java.util.Objects::nonNull)
                        .map(ToolDef.PlaceholderDef::getEnv).filter(exported::contains)
                        .collect(java.util.stream.Collectors.toSet());
        // The hosts the proxy injects this tool's credential for, where its proof is checked
        var domains = def.getProxy() == null ? List.<String>of()
                : def.getProxy().getAuth().stream().filter(java.util.Objects::nonNull)
                        .flatMap(a -> a.getDomains().stream()).filter(java.util.Objects::nonNull).toList();
        for (var entry : def.getMcp()) {
            var forEach = entry.getForEach();
            var problem = forEach == null ? McpServer.problem(entry) : forEachProblem(def, entry, forEach);
            if (problem == null && forEach != null) problem = McpServer.problem(sampled(entry));
            var label = entry.getName() == null ? "" : entry.getName();
            if (problem != null) {
                errors.add(OutputFormat.oneLine("mcp server '" + label + "' in '" + def.getName() + "': " + problem));
            } else if (!names.add(entry.getName())) {
                errors.add("mcp server '" + label + "' is declared twice in '" + def.getName() + "'");
            } else if (entry.getEnv().keySet().stream().anyMatch(SecretRedactor::looksSecret)) {
                errors.add(OutputFormat.oneLine("mcp server '" + label + "' in '" + def.getName()
                        + "': env would write a credential into each agent's config;"
                        + " use 'bearer-token-env' with a proxy placeholder instead"));
            } else if (entry.getBearerTokenEnv() != null && !placeholders.contains(entry.getBearerTokenEnv())) {
                errors.add(OutputFormat.oneLine("mcp server '" + label + "' in '" + def.getName() + "': bearer-token-env "
                        + entry.getBearerTokenEnv() + " is not one of the tool's proxy.placeholders,"
                        + " so no start fills it with a proof the proxy checks"));
            } else if (forEach == null && entry.getBearerTokenEnv() != null && domains.stream().noneMatch(d ->
                    dev.incusspawn.proxy.ProofCarriers.matchesDomain(d, urlHost(entry.getUrl())))) {
                errors.add(OutputFormat.oneLine("mcp server '" + label + "' in '" + def.getName()
                        + "': its url's host is none of the tool's proxy.auth domains,"
                        + " so its proof would reach a server the proxy does not check it for"));
            }
        }
        return errors;
    }

    /** What a list item's field may be called: a reference's last part, never the label's. */
    private static final java.util.regex.Pattern FIELD_NAME = java.util.regex.Pattern.compile("[a-z][a-z0-9-]*");

    /** Every {@code ${...}} reference in a string. */
    private static final java.util.regex.Pattern ANY_REF = java.util.regex.Pattern.compile("\\$\\{([^}]+)}");

    private static boolean isLoneRef(String s) { return s != null && ANY_REF.matcher(s).matches(); }

    private static String refOf(String loneRef) { return loneRef.substring(2, loneRef.length() - 1); }

    /**
     * Every {@code proxy.configuration} list that cannot be read, and every auth entry repeated
     * over something that is no list, as errors. Such a tool is refused where definitions load:
     * the proxy and the build read each item's fields by these rules.
     */
    public static List<String> invalidLists(ToolDef def) {
        var proxy = def.getProxy();
        if (proxy == null) return List.of();
        var errors = new ArrayList<String>();
        proxy.getConfiguration().forEach((key, entry) -> {
            if (entry != null && entry.isList()) errors.addAll(listProblems(def.getName(), key, entry));
        });
        for (var auth : proxy.getAuth()) {
            if (auth == null || auth.getForEach() == null) continue;
            var list = proxy.getConfiguration().get(auth.getForEach());
            if (list == null || !list.isList()) {
                errors.add(OutputFormat.oneLine("auth entry for " + auth.getDomains() + " in '" + def.getName()
                        + "': for-each '" + auth.getForEach() + "' is not a configuration entry with for-each fields"));
            }
        }
        return errors;
    }

    /**
     * Why list entry {@code key} cannot be read, as errors: its path is one plain key, and each
     * field is one plain value read from one key of an item.
     */
    static List<String> listProblems(String tool, String key, ToolDef.ConfigEntry list) {
        var errors = new ArrayList<String>();
        var where = "configuration '" + key + "' in proxy for '" + tool + "'";
        if (key.contains(".")) errors.add(where + ": a list's key cannot hold a dot");
        if (list.isSecret()) errors.add(where + ": a list is not a secret itself -- mark its secret fields 'secret: true'");
        if (list.isConfirm() || !list.getValue().isBlank()) errors.add(where + ": a list takes neither 'type: confirm' nor 'value'");
        if (list.getConfigPath().isBlank() || list.getConfigPath().contains(".")) {
            errors.add(where + ": a list needs a 'config-path' of one key, with no dot");
        }
        list.getForEach().forEach((field, def) -> {
            var at = where + ", field '" + field + "'";
            if (def == null) {
                errors.add(at + ": is empty");
                return;
            }
            if (!FIELD_NAME.matcher(field).matches() || ToolProxyResolver.LABEL_FIELD.equals(field)) {
                errors.add(OutputFormat.oneLine(at + ": a field is named with lowercase letters, digits and '-',"
                        + " and 'label' is the item's own name"));
            }
            if (def.getConfigPath().contains(".")) errors.add(at + ": its config-path is one key of the item, with no dot");
        });
        return errors;
    }

    /**
     * Why {@code entry}, repeated over list {@code listKey}, cannot be registered, or null: its
     * name holds the item's label, so each item's server is its own; it reaches an item's host as
     * a {@code for-each} auth entry over the same list serves it, so its proof goes only where
     * that item's credential is injected; and it reads no secret field, which would be written
     * into each agent's config.
     */
    private static String forEachProblem(ToolDef def, ToolDef.McpEntry entry, String listKey) {
        var proxy = def.getProxy();
        var list = proxy == null ? null : proxy.getConfiguration().get(listKey);
        if (list == null || !list.isList()) {
            return "for-each '" + listKey + "' is not a proxy.configuration entry with for-each fields";
        }
        if (entry.getUrl() == null || !entry.getCommand().isEmpty()) return "a for-each server is a 'url' server";
        if (entry.getName() == null || !entry.getName().contains("${" + listKey + "." + ToolProxyResolver.LABEL_FIELD + "}")) {
            return "a for-each server's name must hold '${" + listKey + ".label}', so each item's server is its own";
        }
        for (var text : java.util.Arrays.asList(entry.getName(), entry.getDescription(), entry.getUrl())) {
            if (text == null) continue;
            var m = ANY_REF.matcher(text);
            while (m.find()) {
                var ref = m.group(1);
                if (ref.startsWith("param_")) continue;
                if (!ToolProxyResolver.isListRef(proxy, listKey, ref)) {
                    return "'${" + ref + "}' is not the label or a field of a " + listKey + " item";
                }
                var field = ToolProxyResolver.listField(proxy, ref);
                if (field != null && field.isSecret()) {
                    return "'${" + ref + "}' is a secret, which would be written into each agent's config";
                }
            }
        }
        var rest = entry.getUrl().startsWith("https://") ? entry.getUrl().substring("https://".length()) : "";
        var end = rest.indexOf('/');
        var hostPart = end < 0 ? rest : rest.substring(0, end);
        var served = isLoneRef(hostPart) && proxy.getAuth().stream().anyMatch(auth -> auth != null
                && listKey.equals(auth.getForEach()) && auth.getDomains().equals(List.of(hostPart)));
        if (!served) {
            return "a for-each server's url must be 'https://${" + listKey + ".<field>}/...', with a for-each: "
                    + listKey + " auth entry whose domains are that field alone";
        }
        return null;
    }

    /** {@code entry} with every reference of a list item replaced by a sample value, for {@link McpServer#problem}. */
    private static ToolDef.McpEntry sampled(ToolDef.McpEntry entry) {
        var sample = new ToolDef.McpEntry();
        java.util.function.UnaryOperator<String> sub = text -> text == null ? null
                : ANY_REF.matcher(text).replaceAll(m -> m.group(1).endsWith("." + ToolProxyResolver.LABEL_FIELD)
                        ? "item" : m.group(1).startsWith("param_") ? java.util.regex.Matcher.quoteReplacement(m.group()) : "item.example.test");
        sample.setName(sub.apply(entry.getName()));
        sample.setDescription(sub.apply(entry.getDescription()));
        sample.setUrl(sub.apply(entry.getUrl()));
        sample.setCommand(entry.getCommand());
        sample.setEnv(entry.getEnv());
        sample.setBearerTokenEnv(entry.getBearerTokenEnv());
        sample.setCallTimeout(entry.getCallTimeout());
        return sample;
    }

    /** The host of {@code url}, or {@code ""} when it has none. */
    private static String urlHost(String url) {
        try {
            var host = java.net.URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /**
     * Every {@code paths:} entry of the tool's auth entries that cannot scope one, as an error.
     * Such a tool is refused where definitions load, like an invalid namespace: its scope would
     * not be the one it declares.
     */
    public static List<String> invalidPathScopes(ToolDef def) {
        var proxy = def.getProxy();
        if (proxy == null) return List.of();
        var errors = new ArrayList<String>();
        for (var ae : proxy.getAuth()) {
            for (var path : ae.getPaths()) {
                var problem = pathScopeProblem(path);
                if (problem != null) {
                    errors.add(OutputFormat.oneLine("auth entry for " + ae.getDomains() + " in '" + def.getName()
                            + "': path '" + (path == null ? "" : path) + "' " + problem));
                }
            }
        }
        return errors;
    }

    /**
     * Why {@code path} cannot scope an auth entry, or null when it can: a literal prefix of the
     * request path, matched on whole segments. The proxy ignores one that does not start with
     * '/', so an empty prefix never widens a scope to every path ({@code ResolvedToolProxy}).
     */
    static String pathScopeProblem(String path) {
        if (path == null || path.isBlank()) {
            return "is empty: use '/' to scope every path, or omit 'paths'";
        }
        if (path.chars().anyMatch(Character::isWhitespace)) return "must not contain whitespace";
        if (!path.startsWith("/")) return "must start with '/' (for example '/" + path + "')";
        if (path.contains("?") || path.contains("#")) {
            return "must not contain a query or fragment: scopes match the path alone";
        }
        if (path.contains("*")) return "is a literal prefix: wildcards are not supported";
        if (path.contains(";")) return "must not contain ';': servers that drop path parameters serve another path";
        var segments = path.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            var segment = segments[i];
            // A single trailing slash is allowed: '/mcp/' is '/mcp'
            if (segment.isEmpty() && i == segments.length - 1) continue;
            if (segment.isEmpty()) return "must not contain an empty segment ('//')";
            if (segment.equals(".") || segment.equals("..")) return "must not contain a '.' or '..' segment";
        }
        // Covers the segment checks above too; those stay for their more specific messages
        if (ResolvedToolProxy.mayResolveElsewhere(path)) {
            return "must be a path no upstream may read as another (docs/TOOLS.md, \"Path-scoped injection\"):"
                    + " the proxy matches no request under such a prefix";
        }
        return null;
    }

    /**
     * Why {@code name} cannot name a tool, or null. Such a tool is refused where definitions
     * load, so a cloned repository's tool name never reaches a listing: bash completion feeds
     * {@code isx tools list} to {@code compgen -W}, which runs a command substitution in it
     * (#1778), and a terminal shows any escape sequence in it.
     */
    public static String invalidName(String name) {
        // The same rule as a namespace
        if (name == null || NamespaceName.isValid(name)) return null;
        return notAnIdentifier("tool name '" + name + "'");
    }

    /**
     * Why {@code def} names a credential namespace that is not an identifier, or null: its own
     * {@code config-namespace}, or one it borrows through a {@code config-path}. Such a tool is
     * refused where definitions load, so a cloned repository's namespace, which could carry
     * escape sequences or line breaks, never reaches a prompt, a config path or an instance
     * stamp (#1266).
     */
    public static String invalidNamespace(ToolDef def) {
        var proxy = def.getProxy();
        if (proxy == null) return null;
        var own = proxy.getConfigNamespace();
        if (!own.isBlank()) {
            return NamespaceName.isValid(own) ? null : notAnIdentifier(def, "config-namespace", own);
        }
        for (var entry : proxy.getConfiguration().values()) {
            // A bare key ('token:') arrives as null and must be tolerated: this runs on definitions that still hold one
            if (entry == null) continue;
            var borrowed = proxy.namespaceOf(entry);
            if (!borrowed.isEmpty() && !NamespaceName.isValid(borrowed)) {
                return notAnIdentifier(def, "config-path '" + entry.getConfigPath() + "' names namespace", borrowed);
            }
        }
        return null;
    }

    private static String notAnIdentifier(ToolDef def, String what, String namespace) {
        return notAnIdentifier(what + " '" + namespace + "' in proxy for '" + def.getName() + "'");
    }

    private static String notAnIdentifier(String subject) {
        return OutputFormat.oneLine(subject + " is not an identifier (" + NamespaceName.RULE + ")");
    }

    /** Shorter values ({@code 1}, {@code true}) are settings, and would match by accident. */
    private static final int MIN_TOKEN_LENGTH = 8;

    /**
     * What a placeholder looks like: one word that is no path or URL. With a variable named as
     * a credential ({@link SecretRedactor#looksSecret}), this keeps {@code FOO_HOME=/opt/foo} or
     * an endpoint from being taken for a token, while base64 ({@code /}) and {@code user:secret}
     * values still count. Looser than {@link SecretRedactor#hasSecretShape}, which knows real
     * issuers' tokens, not placeholders. Only a guess, for a tool that declares no
     * {@code placeholders:}; one that does is checked on exactly those (#1106).
     */
    private static final Pattern TOKEN_SHAPE = Pattern.compile("(?![/~.$])(?!.*://)\\S+");

    /**
     * Warnings for a tool that bakes the value of one of its own credential variables into a
     * file or a build step, when it has credentials the proxy injects. The token a tool presents
     * to the proxy changes on every start (#1108): a copy taken at build time is stale after the
     * next one, so the tool must read the variable whenever it runs. Reported by the loader
     * only, so once per load.
     */
    public static List<String> embeddedTokens(ToolDef def) {
        var proxy = def.getProxy();
        if (proxy == null || proxy.getAuth().isEmpty()) return List.of();
        var warnings = new ArrayList<String>();
        var steps = buildSteps(def).toList();
        // The variables the proxy checks, where the tool declares them (#1106); else a guess
        var declared = proxy.getPlaceholders().stream().map(ToolDef.PlaceholderDef::getEnv).toList();
        for (var credential : credentialValues(def.getEnv(), declared).entrySet()) {
            var value = credential.getKey();
            var env = credential.getValue();
            var where = new ArrayList<String>();
            for (var file : def.getFiles()) {
                if (file.getContent() != null && file.getContent().contains(value)) {
                    where.add("file '" + file.getPath() + "'");
                }
            }
            if (steps.stream().anyMatch(c -> c.contains(value))) {
                where.add("a build step");
            }
            if (!where.isEmpty()) {
                warnings.add("tool '" + def.getName() + "': " + String.join(" and ", where)
                        + " holds the value of $" + env + ", fixed at build time; the token"
                        + " the proxy expects changes on every start, so read $" + env
                        + " when the tool runs instead");
            }
        }
        return warnings;
    }

    /**
     * The values {@code env} sets for a credential variable, each with the variable's name: the
     * variables {@code declared} names, or with none declared, those named as a credential whose
     * value is shaped as a token. What {@link #embeddedTokens} looks for, and what the workshop
     * server redacts from a definition it shows an agent (#3338).
     */
    public static java.util.Map<String, String> credentialValues(List<EnvEntry> env, List<String> declared) {
        var values = new java.util.LinkedHashMap<String, String>();
        for (var entry : env) {
            var value = entry.getValue();
            if (entry.getName() == null || value == null || value.length() < MIN_TOKEN_LENGTH
                    || entry.getStrategy() == EnvEntry.Strategy.PREPEND
                    || entry.getStrategy() == EnvEntry.Strategy.APPEND) continue;
            if (declared.isEmpty() ? !SecretRedactor.looksSecret(entry.getName()) || !TOKEN_SHAPE.matcher(value).matches()
                    : !declared.contains(entry.getName())) continue;
            values.putIfAbsent(value, entry.getName());
        }
        return values;
    }
}
