package dev.incusspawn.config;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * What {@link SpawnConfig#save} writes when config.yaml changed after it was loaded (#3618): the
 * file as it is now, with only what this command changed applied to it (design/host-files.md
 * "Saving config.yaml keeps what changed meanwhile").
 *
 * <p>Where both changed the same key, this command's value wins, since its answer is the later
 * one, and the key is listed in {@link Result#replaced}.
 * An account is one value: half of one credential beside half of another would be neither. So is
 * an item of a tool's {@code for-each} list, whose key must never meet the host of another's.
 */
final class ConfigMerge {

    /**
     * @param tree     the merged configuration
     * @param replaced the keys, dotted, whose change in the file this command's own replaced
     */
    record Result(JqValue tree, List<String> replaced) {}

    private static final JqObject EMPTY = JqObject.builder(0).build();

    private final List<String> replaced = new ArrayList<>();

    private ConfigMerge() {}

    /**
     * @param loaded  the configuration as this command read it
     * @param changed the same with this command's changes
     * @param current the configuration in the file now
     */
    static Result merge(JqValue loaded, JqValue changed, JqValue current) {
        var merge = new ConfigMerge();
        var tree = merge.value(List.of(), loaded, changed, current);
        return new Result(tree == null ? EMPTY : tree, List.copyOf(merge.replaced));
    }

    /** Each value, and the result, is null for a key that is not there. */
    private JqValue value(List<String> path, JqValue loaded, JqValue changed, JqValue current) {
        if (java.util.Objects.equals(changed, loaded)) return current;
        // Objects are equal in any order, so before the check below: an editor may only have moved an account
        if (!isOneValue(path) && loaded instanceof JqObject before && changed instanceof JqObject ours
                && current instanceof JqObject theirs) {
            return object(path, before, ours, theirs);
        }
        if (java.util.Objects.equals(current, loaded) || java.util.Objects.equals(current, changed)) return changed;
        if (!isOneValue(path) && objectOrAbsent(loaded) && objectOrAbsent(changed) && objectOrAbsent(current)) {
            var merged = object(path, orEmpty(loaded), orEmpty(changed), orEmpty(current));
            // One side removed the object: it stays only for what the other put in it
            return merged.size() == 0 && (changed == null || current == null) ? null : merged;
        }
        if (changed instanceof JqArray ours && current instanceof JqArray theirs) {
            return list(loaded instanceof JqArray before ? before.asList() : List.of(), ours.asList(), theirs.asList());
        }
        replaced.add(String.join(".", path));
        return changed;
    }

    private JqObject object(List<String> path, JqObject loaded, JqObject changed, JqObject current) {
        var keys = keysInOrder(changed, current);
        // A key both removed is in neither, and stays removed
        var merged = JqObject.builder(keys.size());
        for (var key : keys) {
            var below = new ArrayList<>(path);
            below.add(key);
            var value = value(below, field(loaded, key), field(changed, key), field(current, key));
            if (value != null) merged.put(key, value);
        }
        return merged.build();
    }

    /**
     * The current keys in their order, and each this command added before the key it stands before
     * here: a renamed account keeps its place, which decides who serves when there is no default.
     */
    private static List<String> keysInOrder(JqObject changed, JqObject current) {
        var keys = new ArrayList<>(current.keys());
        var ours = new ArrayList<>(changed.keys());
        for (int i = ours.size() - 1; i >= 0; i--) {
            if (keys.contains(ours.get(i))) continue;
            // The key after it is in the list already: it was there, or the last pass added it
            keys.add(i + 1 < ours.size() ? keys.indexOf(ours.get(i + 1)) : keys.size(), ours.get(i));
        }
        return keys;
    }

    /** The current list without what this command removed, then what it added. */
    private static JqValue list(List<JqValue> loaded, List<JqValue> changed, List<JqValue> current) {
        var merged = new ArrayList<JqValue>();
        for (var item : current) {
            if (changed.contains(item) || !loaded.contains(item)) merged.add(item);
        }
        for (var item : changed) {
            if (!loaded.contains(item) && !merged.contains(item)) merged.add(item);
        }
        reorder(loaded, changed, merged);
        return JqArray.of(merged);
    }

    /** Puts the items this command moved in its order, in the places they hold: a later search path overrides an earlier. */
    private static void reorder(List<JqValue> loaded, List<JqValue> changed, List<JqValue> merged) {
        var before = loaded.stream().distinct().filter(changed::contains).toList();
        var after = changed.stream().distinct().filter(loaded::contains).toList();
        if (before.equals(after)) return;
        var moved = after.stream().filter(merged::contains).toList().iterator();
        var placed = new LinkedHashSet<JqValue>();
        for (int i = 0; i < merged.size() && moved.hasNext(); i++) {
            if (after.contains(merged.get(i)) && placed.add(merged.get(i))) merged.set(i, moved.next());
        }
    }

    /** {@code <namespace>.accounts.<name>}, or a list's item, {@code <namespace>.<list>.<label>}. */
    private static boolean isOneValue(List<String> path) {
        return path.size() == 3;
    }

    private static JqValue field(JqObject object, String key) {
        return object.has(key) ? object.getField(key) : null;
    }

    /** A key left with no value, as an editor leaves {@code accounts:} once its accounts are deleted, holds nothing. */
    private static boolean objectOrAbsent(JqValue value) {
        return value == null || value.isNull() || value instanceof JqObject;
    }

    private static JqObject orEmpty(JqValue value) {
        return value instanceof JqObject object ? object : EMPTY;
    }
}
