package dev.incusspawn.command;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.command.BuildCommand.BuildFailedException;
import dev.incusspawn.command.BuildTools.ResolvedTool;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.tool.AntigravitySetup;
import dev.incusspawn.tool.PinnedSkills;
import dev.incusspawn.tool.SkillsCache;
import dev.incusspawn.tool.LocalSkills;
import dev.incusspawn.FileTrees;
import dev.incusspawn.util.SystemTrust;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/** Installs the agent skills a template and its tools declare, fetched on the host. */
final class SkillInstaller {
    private static final Pattern GIT_SUFFIX = Pattern.compile("\\.git$");

    private record Source(String resolved, String name) {
        Source(String resolved, String entry, String repo, String definition) {
            this(resolveSkillOrFail(resolved, repo, definition), isLocal(entry) ? localName(entry, resolved) : null);
        }

        private static String localName(String entry, String resolved) {
            var name = Path.of(entry).normalize().getFileName();
            if (name != null && !name.toString().isEmpty() && !name.toString().equals("..")) return name.toString();
            var target = Path.of(resolved).getFileName();
            return target == null ? "" : target.toString();
        }
    }

    private SkillInstaller() {}

    /** Agent home directory inside the container, shared across agents. */
    private static final String AGENTS_DIR = "/home/agentuser/.agents";

    /** Global skills directory inside the container, shared across agents. */
    private static final String SKILLS_DIR = AGENTS_DIR + "/skills";

    /**
     * Install agent skills declared in the image definition.
     * Fetches skills on the host and writes them directly into the container.
     * Deduplicates against skills already declared by ancestor images.
     * {@code projectTools} has no default: a caller that left it out would read a project-local
     * tool's local skill source from anywhere on the host.
     */
    static void installSkills(Container container, ImageDef imageDef, Map<String, ImageDef> defs,
                       List<ResolvedTool> tools, ProjectTools projectTools) {
        installSkills(container, imageDef, defs, tools, projectTools, new PinnedSkills());
    }

    /** The project-local tools of a build ({@code .incus-spawn/tools/}) and the project they come from. */
    record ProjectTools(Set<String> names, Path root) {
        static final ProjectTools NONE = new ProjectTools(Set.of(), null);

        static ProjectTools of(dev.incusspawn.tool.ToolDefLoader loader) {
            var root = loader.projectRoot();
            return root == null ? NONE : new ProjectTools(loader.projectLocalToolNames(), root);
        }
    }

    static void installSkills(Container container, ImageDef imageDef, Map<String, ImageDef> defs,
                       List<ResolvedTool> tools, ProjectTools projectTools, PinnedSkills pinnedSkills) {
        // A skill can be declared by the image or by a tool it installs. Tools carry the
        // procedures that drive them, so the skill travels with the tool into every
        // template using it. Dedupe: two sources can name the same skill.
        var resolvedSet = new LinkedHashSet<Source>();
        // A pinned pack's bare names, or ALL for every skill under its path (#2354).
        var packs = new LinkedHashMap<PinnedSkills.Pack, LinkedHashSet<String>>();
        var imageSkills = imageDef.getSkills();
        for (var entry : collectEffectiveSkills(imageDef, defs)) {
            if (imageSkills.isPinned() && isBare(entry)) {
                packs.computeIfAbsent(pack(imageSkills), k -> new LinkedHashSet<>()).add(entry);
            } else {
                resolvedSet.add(new Source(confinedToProject(imageDef, entry), entry,
                        imageSkills.getRepo(), "image definition"));
            }
        }
        for (var tool : tools) {
            // A reconfigureOnly tool was installed by an ancestor, so its skills came with
            // it: in buildFromParent they arrived with the CoW copy, in buildFromScratch
            // the ancestor's own installSkills ran earlier in the chain loop. Re-fetching
            // would make a parameter-only rebuild depend on the skill source still being
            // reachable. This mirrors collectEffectiveSkills subtracting ancestor skills.
            if (tool.reconfigureOnly()) continue;
            var toolSkills = tool.setup().skills();
            for (var entry : declared(toolSkills)) {
                if (toolSkills.isPinned() && isBare(entry)) {
                    packs.computeIfAbsent(pack(toolSkills), k -> new LinkedHashSet<>()).add(entry);
                } else {
                    resolvedSet.add(new Source(confinedToProject(tool.name(), projectTools, entry), entry,
                            toolSkills.getRepo(), "tool '" + tool.name() + "'"));
                }
            }
        }
        if (resolvedSet.isEmpty() && packs.isEmpty()) return;
        var resolvedNames = new ArrayList<>(resolvedSet);

        try (var skillsGroup = BuildOutput.group(TerminalText.literal("Skills"), format("%s to install", TerminalText.number(resolvedNames.size() + packs.size())))) {
            HttpClient http = null;
            var cache = new SkillsCache();
            try {
                container.exec("mkdir", "-p", SKILLS_DIR);

                for (var source : resolvedNames) {
                    var resolved = source.resolved();
                    skillsGroup.stepStart(line(resolved));
                    Path staging = null;
                    try {
                        Map<String, Path> skills;
                        if (isLocal(resolved)) {
                            staging = Files.createTempDirectory("isx-skills-");
                            skills = LocalSkills.stage(Path.of(resolved), source.name(), staging);
                        } else {
                            if (http == null) http = newSkillHttpClient();
                            skills = fetchGitHubSkills(resolved, http, cache);
                        }
                        // What the source's skills replace goes in one exec, before any of them is pushed
                        if (!skills.isEmpty()) {
                            var replaced = new ArrayList<String>(List.of("rm", "-rf", "--"));
                            skills.keySet().forEach(name -> replaced.add(SKILLS_DIR + "/" + name));
                            container.exec(replaced.toArray(String[]::new))
                                    .assertSuccess("Failed to replace skills " + String.join(", ", skills.keySet()));
                        }
                        for (var skill : skills.entrySet()) {
                            container.filePushRecursive(skill.getValue().toString(), SKILLS_DIR);
                        }
                        skillsGroup.stepDone();
                    } catch (IOException | InterruptedException e) {
                        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                        skillsGroup.stepBreak();
                        BuildOutput.error(format("could not fetch skill '%s': %s", line(resolved), lines(BaseCommand.failure(e))));
                        throw new BuildFailedException();
                    } finally {
                        if (staging != null) HostFile.delete(staging).madeHere().treeQuietly();
                    }
                }

                // Pinned packs go last: each skill replaces whatever an unpinned source wrote under its name.
                var installedFrom = new LinkedHashMap<String, PinnedSkills.Pack>();
                for (var pack : packs.entrySet()) {
                    if (http == null) http = newSkillHttpClient();
                    installPack(skillsGroup, container, pack.getKey(), pack.getValue(), installedFrom, pinnedSkills, http);
                }
            } finally {
                if (http != null) http.close();
            }
        }
        // Fix ownership so agentuser owns the agents / skills directories without failing on read-only mounts
        container.chown(AGENTS_DIR, "agentuser:agentuser");
        // Ensure .claude/skills and agy's ~/.gemini/config/skills point to the shared location
        // when Claude Code or Antigravity CLI is installed (handles an agent inherited from an
        // image built before its setup linked the directory), in one exec.
        container.sh("{ [ ! -d /home/agentuser/.claude ] || [ -L /home/agentuser/.claude/skills ]"
                + " || { rm -rf /home/agentuser/.claude/skills"
                + " && ln -sfn " + SKILLS_DIR + " /home/agentuser/.claude/skills; }; }; "
                + "! " + AntigravitySetup.INSTALLED_TEST + " || { " + AntigravitySetup.linkSkillsScript()
                + " && chown -h agentuser:agentuser " + AntigravitySetup.SKILLS_LINK + "; }");
    }

    private static HttpClient newSkillHttpClient() {
        return SystemTrust.httpClient().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    /** The name a pinned pack's empty {@code list} stands for: every skill under its path. */
    private static final String ALL = "";

    private static PinnedSkills.Pack pack(ImageDef.SkillsDef skills) {
        return new PinnedSkills.Pack(skills.getRepo(), skills.getRef(), skills.getCommit(), skills.getPath());
    }

    /** A pack's entries: its list, or {@link #ALL} for a pinned pack that names none. */
    private static List<String> declared(ImageDef.SkillsDef skills) {
        return skills.isPinned() && skills.getList().isEmpty() ? List.of(ALL) : skills.getList();
    }

    /** Whether an entry is a bare skill name, which resolves against its pack's {@code repo}. */
    private static boolean isBare(String entry) {
        return !entry.contains("://") && !entry.startsWith(".") && !entry.startsWith("/") && !entry.contains("/");
    }

    /** What makes two declarations the same skill: a pinned bare name is its pack's commit and path too. */
    private static String identity(ImageDef.SkillsDef skills, String entry) {
        if (!skills.isPinned() || !isBare(entry)) return entry;
        return "pinned:" + skills.getRepo() + "@" + skills.getCommit() + "/"
                + (skills.getPath() == null ? "" : skills.getPath()) + ":" + entry;
    }

    /**
     * Installs each skill of a pinned pack as its whole directory, after removing what an
     * earlier pin left there, so a file the new release dropped does not linger.
     */
    private static void installPack(Output.Group skillsGroup, Container container, PinnedSkills.Pack pack, Set<String> names,
            Map<String, PinnedSkills.Pack> installedFrom, PinnedSkills pinnedSkills, HttpClient http) {
        skillsGroup.stepStart(line(pack.describe()));
        Map<String, Path> fetched;
        try {
            fetched = pinnedSkills.fetch(pack, names.contains(ALL) ? List.of() : names, http);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            skillsGroup.stepBreak();
            BuildOutput.error(format("could not fetch skills from %s: %s", line(pack.describe()), lines(BaseCommand.failure(e))));
            throw new BuildFailedException();
        }
        // A name merged with an install-everything declaration of the same pack is still required.
        for (var name : names) {
            if (!name.equals(ALL) && !fetched.containsKey(name)) {
                skillsGroup.stepBreak();
                var shown = line(name);
                BuildOutput.error(format("could not fetch skill '%s' from %s: no %s/SKILL.md at commit %s",
                        shown, line(pack.describe()), shown, line(pack.commit())));
                throw new BuildFailedException();
            }
        }
        var toPush = new LinkedHashMap<String, Path>();
        for (var skill : fetched.entrySet()) {
            var earlier = installedFrom.putIfAbsent(skill.getKey(), pack);
            if (earlier != null) {
                if (sameContent(earlier, pack)) continue;
                skillsGroup.stepBreak();
                BuildOutput.error(format("skill '%s' is declared from both %s (%s) and %s (%s)", line(skill.getKey()),
                                line(earlier.describe()), line(earlier.commit()), line(pack.describe()), line(pack.commit())),
                        TerminalText.literal("Pin both declarations to the same release, or drop one."));
                throw new BuildFailedException();
            }
            toPush.put(SKILLS_DIR + "/" + skill.getKey(), skill.getValue());
        }
        if (!toPush.isEmpty()) {
            // One exec removes every directory an earlier pin left, rather than one per skill.
            var rm = new ArrayList<String>(List.of("rm", "-rf", "--"));
            rm.addAll(toPush.keySet());
            container.exec(rm.toArray(String[]::new)).assertSuccess("Failed to replace skills in " + SKILLS_DIR);
            for (var dir : toPush.values()) container.filePushRecursive(dir.toString(), SKILLS_DIR);
        }
        skillsGroup.stepDone(line(String.join(", ", fetched.keySet())));
    }

    private static boolean sameContent(PinnedSkills.Pack a, PinnedSkills.Pack b) {
        return a.repo().equals(b.repo()) && a.commit().equals(b.commit()) && a.path().equals(b.path());
    }

    /**
     * A local skill source of a project-local template, as a real path inside its project (#2354):
     * a cloned repository must not copy the host's files into a container, as for host-resources.
     */
    private static String confinedToProject(ImageDef def, String entry) {
        if (!isLocal(entry)) return entry;
        if (def.getProjectRoot() == null) return localSource(entry);
        try {
            return HostResourceSetup.confinedSkillSource(def, entry);
        } catch (HostResourceSetup.HostPathOutsideProjectException e) {
            BuildOutput.error(lines(e.getMessage()));
            throw new BuildFailedException();
        }
    }

    /** The same for a project-local tool's local skill source: a cloned repository ships it too. */
    private static String confinedToProject(String tool, ProjectTools projectTools, String entry) {
        if (!isLocal(entry)) return entry;
        if (!projectTools.names().contains(tool)) return localSource(entry);
        try {
            return HostResourceSetup.confinedSkillSource(tool, projectTools.root(), entry);
        } catch (HostResourceSetup.HostPathOutsideProjectException e) {
            BuildOutput.error(lines(e.getMessage()));
            throw new BuildFailedException();
        }
    }

    private static String localSource(String entry) {
        try {
            return Path.of(entry).toRealPath().toString();
        } catch (IOException e) {
            BuildOutput.error(format("Could not open skill source '%s': %s", line(entry), lines(BaseCommand.failure(e))));
            throw new BuildFailedException();
        }
    }

    private static boolean isLocal(String entry) {
        return entry.startsWith("./") || entry.startsWith("/");
    }

    private static Map<String, Path> fetchGitHubSkills(String source, HttpClient http, SkillsCache cache)
            throws IOException, InterruptedException {
        var repo = source;
        if (repo.startsWith("https://github.com/")) {
            repo = GIT_SUFFIX.matcher(repo.substring("https://github.com/".length())).replaceAll("");
        }
        var at = repo.indexOf('@');
        return at < 0 ? cache.fetch(repo, null, http) : cache.fetch(repo.substring(0, at), repo.substring(at + 1), http);
    }

    /**
     * Collect skills declared in this image, minus any already declared by ancestor images.
     * A pinned bare name counts as already declared only at the same commit and path, so a
     * child that re-pins a skill installs the new release.
     */
    static List<String> collectEffectiveSkills(ImageDef imageDef, Map<String, ImageDef> defs) {
        var own = imageDef.getSkills();
        var entries = declared(own);
        if (entries.isEmpty()) return List.of();

        var ancestorSkills = new HashSet<String>();
        for (var ancestor : ImageDef.ancestors(imageDef, defs)) {
            for (var entry : declared(ancestor.getSkills())) {
                ancestorSkills.add(identity(ancestor.getSkills(), entry));
            }
        }
        var skills = new LinkedHashSet<String>();
        for (var entry : entries) {
            if (!ancestorSkills.contains(identity(own, entry))) skills.add(entry);
        }
        return new ArrayList<>(skills);
    }

    /**
     * Resolve a skill entry to a fully-qualified source string.
     * <ul>
     *   <li>Contains {@code ://} or starts with {@code .} or {@code /} → local/URL, pass through</li>
     *   <li>Contains {@code /} → owner/repo or owner/repo@skill, pass through</li>
     *   <li>Plain name → prepend {@code skillsRepo@}; throws if no skillsRepo set</li>
     * </ul>
     */
    /**
     * Resolve one skill source, naming the declaring definition if a bare name can't be
     * resolved — otherwise the error sends you to the image YAML for a tool's typo.
     */
    private static String resolveSkillOrFail(String entry, String repo, String source) {
        try {
            return resolveSkillSource(entry, repo);
        } catch (IllegalArgumentException e) {
            var declarer = line(source);
            BuildOutput.error(format("%s (declared by %s).", lines(e.getMessage()), declarer),
                    format("Name it as 'owner/repo@skill-name', or set 'skills.repo' in the %s.", declarer));
            throw new BuildFailedException();
        }
    }

    static String resolveSkillSource(String skill, String skillsRepo) {
        if (skill.contains("://") || skill.startsWith(".") || skill.startsWith("/")) {
            return skill;
        }
        if (skill.contains("/")) {
            return skill;
        }
        if (skillsRepo == null || skillsRepo.isBlank()) {
            throw new IllegalArgumentException(
                    "The skill '" + skill + "' is named without its repository, and the definition does not set skills.repo"
                    + " to say which one it is in");
        }
        return skillsRepo + "@" + skill;
    }
}
