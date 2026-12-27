package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.workshop.StagingApplier.ApplyResult;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * What the reviews of one workshop wrote on the host and did not delete again, so that the
 * workshop ends with how to use it ({@link WorkshopReview#sayNextSteps}, #3487). One workshop may
 * go through several reviews: a template saved in one and built in a later one counts as built.
 */
final class WorkshopNextSteps {

    private final Set<String> templates = new LinkedHashSet<>();
    private final Set<String> tools = new LinkedHashSet<>();
    /**
     * The host's templates, written here or not, whose builds lack something written here: in their
     * own file, a parent's, or a tool of either. {@code isx build} looks no further than a parent
     * that is up to date by its own file and its parent's build, so it does not find a change two
     * templates up by itself: each template between the change and the one to try is named.
     */
    private final Set<String> stale = new HashSet<>();

    /**
     * Records {@code applied}.
     *
     * @param defs     the host's templates as it left them
     * @param requires a tool's name to it and every tool it requires
     */
    void applied(ApplyResult.Applied applied, Map<String, ImageDef> defs, Function<String, Set<String>> requires) {
        var changedTemplates = new HashSet<String>();
        var changedTools = new HashSet<String>();
        for (var change : applied.changes()) {
            var template = change.entry().kind() == DefinitionKind.TEMPLATE;
            var name = change.entry().name();
            (template ? changedTemplates : changedTools).add(name);
            var written = template ? templates : tools;
            if (change.operation() == Operation.DELETE) written.remove(name);
            else written.add(name);
        }
        for (var def : defs.values()) {
            var chain = new ArrayList<>(ImageDef.ancestors(def, defs));
            chain.add(def);
            if (chain.stream().anyMatch(layer -> changedTemplates.contains(layer.getName())
                    || usesAny(layer, changedTools, requires))) stale.add(def.getName());
        }
    }

    private static boolean usesAny(ImageDef layer, Set<String> changedTools, Function<String, Set<String>> requires) {
        return !changedTools.isEmpty() && layer.getTools() != null && layer.getTools().stream()
                .filter(tool -> tool != null && tool.getName() != null)
                .anyMatch(tool -> !Collections.disjoint(requires.apply(tool.getName()), changedTools));
    }

    /** {@code isx build} put {@code names} in place; one copied from a stale parent is as stale as it. */
    void built(Collection<String> names, Map<String, ImageDef> defs) {
        stale.removeAll(names);
        var copied = names.stream().filter(name -> !staleParents(name, defs).isEmpty()).toList();
        stale.addAll(copied);
    }

    /**
     * The stale templates {@code name} is copied from, the topmost first. A parent of another
     * machine type ends the chain: the child is then built from the definitions alone, as
     * {@code BuildCommand} does.
     */
    private List<String> staleParents(String name, Map<String, ImageDef> defs) {
        var parents = new ArrayList<String>();
        var def = defs.get(name);
        if (def == null) return parents;
        for (var parent : ImageDef.ancestors(def, defs)) {
            if (parent.machineType() != def.machineType()) break;
            if (stale.contains(parent.getName())) parents.addFirst(parent.getName());
        }
        return parents;
    }

    boolean hasTemplates() {
        return !templates.isEmpty();
    }

    /** The templates written whose builds hold everything written. */
    List<String> readyTemplates() {
        return templates.stream().filter(name -> !stale.contains(name)).toList();
    }

    /** The templates written that still need a build. */
    List<String> unbuiltTemplates() {
        return templates.stream().filter(stale::contains).toList();
    }

    /** What {@code isx build} is given to build {@link #unbuiltTemplates} with everything written: their stale parents too. */
    List<String> toBuild(Map<String, ImageDef> defs) {
        return stillToBuild(List.copyOf(templates), defs);
    }

    /** What {@code isx build} is given to build those of {@code templates} whose builds lack something written, their stale parents too. */
    List<String> stillToBuild(List<String> templates, Map<String, ImageDef> defs) {
        return withStaleParents(templates.stream().filter(stale::contains).toList(), defs);
    }

    /** {@code templates}, each after its stale parents: what {@code isx build} is given to build them with everything written. */
    List<String> withStaleParents(List<String> templates, Map<String, ImageDef> defs) {
        var names = new LinkedHashSet<String>();
        for (var name : templates) {
            names.addAll(staleParents(name, defs));
            names.add(name);
        }
        return List.copyOf(names);
    }

    List<String> tools() {
        return List.copyOf(tools);
    }
}
