package dev.incusspawn.tool;

import dev.incusspawn.config.ImageDef;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The parameters a template chain gives one tool, one rule for every tool (#2934): an entry
 * changes only the parameters it writes. Each parameter is decided on its own, by the nearest
 * explicit {@code tools:} entry that writes it, else the nearest {@code requires} entry that
 * writes it, else the tool's default. A written null ({@code model: null}) decides it as the
 * default, so a child can reset what an ancestor set. An entry that writes a parameter others
 * {@linkplain ToolSetup#followingParameters follow} without them writes those as null too.
 * Once a layer has listed the tool itself, a nearer layer's {@code requires} entry no longer
 * decides a parameter that is not {@code reconfigurable}: the installed value stays, as before
 * #2934 (#1909), and the build warns.
 * The build, {@code list_templates}, the first run's account questions and the credential check
 * all read a chain's parameters through {@link #chosen}, so they cannot disagree.
 */
public final class ChainParameters {

    private ChainParameters() {}

    /**
     * What one layer writes for a tool: its own {@code tools:} entry's parameters, null when it
     * does not list the tool, and what the {@code requires} entries its tools reach write.
     */
    public record Writes(Map<String, String> listed, Map<String, String> required) {}

    /**
     * Per tool, what the {@code requires} entries reached from {@code entries} write, walking
     * each tool {@code find} knows through its definition's {@code requires}, as a build resolves
     * them. A Java tool's {@code requires} names its dependencies alone, so it writes nothing
     * itself, but the dependencies it names are walked.
     * The first entry reaching a tool with a parameter writes it: two that disagree fail the build
     * before this matters.
     */
    public static Map<String, Map<String, String>> requiredWrites(List<ToolDef.ToolRef> entries,
                                                                  Function<String, ToolSetup> find) {
        var writes = new LinkedHashMap<String, Map<String, String>>();
        var visited = new HashSet<String>();
        for (var entry : entries) walk(entry.getName(), find, visited, writes);
        return writes;
    }

    private static void walk(String name, Function<String, ToolSetup> find, Set<String> visited,
                             Map<String, Map<String, String>> writes) {
        if (!visited.add(name)) return;
        var tool = find.apply(name);
        if (tool == null) return;
        if (!(tool instanceof YamlToolSetup yaml)) {
            // A Java tool's dependencies write nothing themselves, but theirs may, as the build resolves them
            for (var dep : tool.requires()) walk(dep, find, visited, writes);
            return;
        }
        for (var dep : yaml.toolDef().getRequires()) {
            if (!dep.getParams().isEmpty()) {
                var into = writes.computeIfAbsent(dep.getName(), k -> new LinkedHashMap<>());
                // containsKey, not putIfAbsent: an earlier written null (a reset) is a write too
                dep.getParams().forEach((key, value) -> {
                    if (!into.containsKey(key)) into.put(key, value);
                });
            }
            walk(dep.getName(), find, visited, writes);
        }
    }

    /** What {@code layer} writes for {@code tool}, its {@code requires} walked with {@code find}. */
    public static Writes of(ImageDef layer, String tool, Function<String, ToolSetup> find) {
        return new Writes(listed(layer, tool), requiredWrites(layer.getTools(), find).getOrDefault(tool, Map.of()));
    }

    /** {@code layer}'s own entry for {@code tool}, or null when it does not list it. */
    public static Map<String, String> listed(ImageDef layer, String tool) {
        return layer.getTools().stream().filter(ref -> ref.getName().equals(tool)).findFirst()
                .map(ToolDef.ToolRef::getParams).orElse(null);
    }

    /**
     * The values {@code nearestFirst}, one {@link Writes} per layer, choose for {@code tool}, as
     * written: no default applied, and a parameter decided as its default left out. Resolve the
     * result with {@link ParameterResolver} for the values a build uses.
     */
    public static Map<String, String> chosen(List<Writes> nearestFirst, ToolSetup tool) {
        nearestFirst = keepingFixed(nearestFirst, tool);
        var chosen = new LinkedHashMap<String, String>();
        var decided = new HashSet<String>();
        var tiers = new ArrayList<Function<Writes, Map<String, String>>>();
        tiers.add(Writes::listed);
        tiers.add(Writes::required);
        for (var tier : tiers) {
            for (var writes : nearestFirst) {
                var written = tier.apply(writes);
                if (written == null) continue;
                withFollowers(written, tool).forEach((key, value) -> {
                    if (decided.add(key) && value != null) chosen.put(key, value);
                });
            }
        }
        return chosen;
    }

    /**
     * {@code nearestFirst} without the {@code requires} writes of a parameter that is not
     * {@code reconfigurable} in each layer nearer than one listing the tool: that layer installed
     * the tool, and a dependency's wish does not change what it set up. A kept leader so keeps
     * its followers too, unless the {@code requires} entry writes them itself.
     */
    static List<Writes> keepingFixed(List<Writes> nearestFirst, ToolSetup tool) {
        var defs = tool.parameters();
        List<Writes> out = nearestFirst;
        var listedFarther = false;
        for (int i = nearestFirst.size() - 1; i >= 0; i--) {
            var writes = nearestFirst.get(i);
            if (listedFarther) {
                var required = new LinkedHashMap<>(writes.required());
                required.keySet().removeIf(key -> defs.get(key) != null && !defs.get(key).isReconfigurable());
                if (required.size() != writes.required().size()) {
                    if (out == nearestFirst) out = new ArrayList<>(nearestFirst);
                    out.set(i, new Writes(writes.listed(), required));
                }
            }
            if (writes.listed() != null) listedFarther = true;
        }
        return out;
    }

    /** The chain's values for {@code tool} through {@code def}, nearest layer first, {@code requires} walked with {@code find}. */
    public static Map<String, String> chosen(ImageDef def, Map<String, ImageDef> defs, ToolSetup tool,
                                             Function<String, ToolSetup> find) {
        var writes = new ArrayList<Writes>();
        for (var layer : ImageDef.chain(def, defs).reversed()) writes.add(of(layer, tool.name(), find));
        return chosen(writes, tool);
    }

    /**
     * What an entry writing {@code written} writes for {@code tool}: those, and each parameter that
     * follows one of them and that it leaves out, as null.
     */
    public static Map<String, String> withFollowers(Map<String, String> written, ToolSetup tool) {
        var following = tool.followingParameters();
        if (following.isEmpty()) return written;
        var out = new LinkedHashMap<>(written);
        following.forEach((leader, followers) -> {
            if (written.containsKey(leader)) followers.forEach(follower -> out.putIfAbsent(follower, null));
        });
        return out;
    }
}
