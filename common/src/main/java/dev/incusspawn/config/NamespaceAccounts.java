package dev.incusspawn.config;

import java.util.List;

/**
 * Editing a credential namespace's accounts, generically.
 *
 * <p>The read side ({@link AccountResolver}) already works for any namespace without Java of
 * its own. This is the write side, and it is deliberately the same shape: paths are built from
 * the namespace name, values go through {@link SpawnConfig#setConfigByPath}, and nothing here
 * knows what a GitHub token or a Bob API key is. A credential that grows accounts therefore
 * needs no new mechanism, only the prompts that collect it.
 *
 * <h3>Always written as accounts</h3>
 * Every write produces the accounts layout -- a single credential is {@code accounts.default}
 * with {@code default: default} -- so there is one shape to reason about and one vocabulary
 * for choosing where a credential goes. A file still in the flat, pre-accounts layout is read
 * as-is (its credential already presents as the account {@code default}), and is only
 * {@linkplain #materialize moved} into that account on the first write that has something to
 * save. Doing it then rather than earlier matters: an abandoned {@code isx init} must leave the
 * file exactly as it found it.
 */
public final class NamespaceAccounts {

    /** Name a single credential is saved under, and the name a flat one presents as. */
    public static final String DEFAULT_ACCOUNT_NAME = AccountResolver.FLAT_ACCOUNT_NAME;

    private NamespaceAccounts() {}

    /**
     * Bring three readings of one file to one layout before they are compared: where any of them
     * holds a namespace's accounts under {@code accounts:}, a flat credential in the others is
     * {@linkplain #materialize moved} there too. Otherwise the move itself reads as a change, and
     * a command that only added an account would bring back a flat credential replaced since.
     * So is one removed here: key by key, a credential of another kind set since would stay.
     */
    static void alignLayouts(SpawnConfig before, SpawnConfig changed, SpawnConfig now) {
        var namespaces = withAccounts(before, changed, now);
        for (var namespace : ((io.hyperfoil.tools.jjq.value.JqObject) before.tree()).keys()) {
            if (!namespaces.contains(namespace) && removedFlatCredential(before, changed, namespace)) namespaces.add(namespace);
        }
        for (var namespace : namespaces) {
            AccountShape shape = null;
            for (var config : List.of(before, changed, now)) {
                if (AccountResolver.hasAccountsBlock(config.tree(), namespace)) continue;
                if (shape == null) shape = AccountResolver.shapeOf(config, namespace);
                materialize(config, namespace, shape);
            }
        }
    }

    private static boolean removedFlatCredential(SpawnConfig before, SpawnConfig changed, String namespace) {
        var was = before.tree().getField(namespace);
        var is = changed.tree().getField(namespace);
        // Compared first: the shape of a namespace no built-in tool owns is found by loading every tool
        if (was == null || !was.isObject() || was.equals(is)) return false;
        var shape = AccountResolver.shapeOf(before, namespace);
        return shape.hasFlatCredential(was)
                && !(is != null && is.isObject() && shape.hasFlatCredential(is));
    }

    /**
     * Give {@code before} and {@code now} the names {@code changed} gave its accounts, so a rename
     * keeps what the file says of the account now, such as a token replaced since. A rename reads
     * as one account gone and another there with the same values.
     *
     * @return the accounts, dotted, that were renamed here and are gone from {@code now}
     */
    static List<String> alignRenames(SpawnConfig before, SpawnConfig changed, SpawnConfig now) {
        var gone = new java.util.ArrayList<String>();
        for (var namespace : withAccounts(before)) {
            var old = accounts(before, namespace);
            var ours = accounts(changed, namespace);
            for (var to : ours.keys()) {
                // One given a credential here is new, though a sign-in kept on the host reads as any other
                if (old.has(to) || changed.edits.hasWritten(namespace, to)) continue;
                var from = old.keys().stream()
                        .filter(name -> !ours.has(name) && old.getField(name).equals(ours.getField(to))).toList();
                // Two accounts with the same values do not say which was renamed
                if (from.size() != 1) continue;
                var theirs = accounts(now, namespace);
                if (!theirs.has(from.get(0))) {
                    gone.add(String.join(".", namespace, AccountResolver.ACCOUNTS_KEY, from.get(0)));
                } else if (!theirs.has(to)) {
                    rename(before, namespace, from.get(0), to);
                    rename(now, namespace, from.get(0), to);
                }
            }
        }
        return gone;
    }

    /**
     * Take back a default isx picked in {@code changed} when {@code now} has an answer: nobody
     * chose the pick, and adding an account later must not re-point the default.
     */
    static void dropPickedDefaults(SpawnConfig before, SpawnConfig changed, SpawnConfig now) {
        for (var namespace : List.copyOf(changed.edits.pickedDefaults)) {
            var was = AccountResolver.defaultName(before.tree(), namespace);
            var theirs = AccountResolver.defaultName(now.tree(), namespace);
            var current = accounts(now, namespace);
            if (was.isBlank()) {
                // {@link #put} or {@link #replaceAll} picked the namespace's first account, and the file has one, or a default, by now
                if (!theirs.isBlank()) {
                    // Written rather than removed: beside a blank "default:" line a removal counts as a change, which would win
                    writeDefault(changed, namespace, theirs);
                } else if (!current.keys().isEmpty()) {
                    changed.removeConfigPath(namespace + "." + AccountResolver.DEFAULT_KEY);
                }
            } else if (!theirs.isBlank() && !theirs.equals(was)) {
                // {@link #remove} moved it, or {@link #replaceAll} kept it, and another was chosen
                var removedHere = accounts(before, namespace).has(theirs) && !accounts(changed, namespace).has(theirs);
                if (AccountResolver.INHERIT.equals(theirs) || current.has(theirs) && !removedHere) {
                    writeDefault(changed, namespace, theirs);
                }
            }
        }
    }

    /**
     * Take out of {@code before} the accounts given a credential here whose entry reads as it did,
     * so they count as changed: a new sign-in leaves {@code type: chatgpt} as it was. So does a
     * default chosen again.
     *
     * @return those, dotted, that are gone from {@code now}
     */
    static List<String> forgetRewritten(SpawnConfig before, SpawnConfig changed, SpawnConfig now) {
        var gone = new java.util.ArrayList<String>();
        for (var account : changed.edits.written) {
            var old = accounts(before, account.namespace());
            if (!old.has(account.name())
                    || !old.getField(account.name()).equals(accounts(changed, account.namespace()).getField(account.name()))) continue;
            before.removeConfigSegments(account.namespace(), AccountResolver.ACCOUNTS_KEY, account.name());
            if (!accounts(now, account.namespace()).has(account.name())) {
                gone.add(String.join(".", account.namespace(), AccountResolver.ACCOUNTS_KEY, account.name()));
            }
        }
        for (var namespace : changed.edits.chosenDefaults) {
            if (AccountResolver.defaultName(before.tree(), namespace).equals(AccountResolver.defaultName(changed.tree(), namespace))) {
                before.removeConfigPath(namespace + "." + AccountResolver.DEFAULT_KEY);
            }
        }
        return gone;
    }

    /** The pairs of account names that differ only in case, which count as the same name (#3225). */
    static List<List<String>> sameButForCase(io.hyperfoil.tools.jjq.value.JqValue tree, String namespace) {
        var names = List.copyOf(accounts(tree, namespace).keys());
        var pairs = new java.util.ArrayList<List<String>>();
        for (int i = 0; i < names.size(); i++) {
            for (int j = i + 1; j < names.size(); j++) {
                if (names.get(i).equalsIgnoreCase(names.get(j))) pairs.add(List.of(names.get(i), names.get(j)));
            }
        }
        return pairs;
    }

    /** The {@code accounts:} block, empty when there is none. */
    private static io.hyperfoil.tools.jjq.value.JqObject accounts(SpawnConfig config, String namespace) {
        return accounts(config.tree(), namespace);
    }

    private static io.hyperfoil.tools.jjq.value.JqObject accounts(io.hyperfoil.tools.jjq.value.JqValue tree, String namespace) {
        return AccountResolver.hasAccountsBlock(tree, namespace)
                && tree.getField(namespace).getField(AccountResolver.ACCOUNTS_KEY) instanceof io.hyperfoil.tools.jjq.value.JqObject accounts
                ? accounts : io.hyperfoil.tools.jjq.value.JqObject.builder(0).build();
    }

    /** The namespaces that hold an {@code accounts:} block in any of {@code configs}. */
    static java.util.Set<String> withAccounts(SpawnConfig... configs) {
        var namespaces = new java.util.LinkedHashSet<String>();
        for (var config : configs) {
            var tree = config.tree();
            for (var key : ((io.hyperfoil.tools.jjq.value.JqObject) tree).keys()) {
                if (AccountResolver.hasAccountsBlock(tree, key)) namespaces.add(key);
            }
        }
        return namespaces;
    }

    /** Accounts configured under a namespace, in file order, usable or not. */
    public static List<String> names(SpawnConfig config, String namespace) {
        return AccountResolver.accountNames(config, namespace);
    }

    /** The account that applies when nothing narrower does, or {@code ""}. */
    public static String defaultName(SpawnConfig config, String namespace) {
        return AccountResolver.effectiveAccount(config, namespace, null);
    }

    /**
     * Move a flat credential into {@code accounts.default} and point the default at it, unless
     * that is {@link AccountResolver#INHERIT}, so whatever is written next lands beside it rather than replacing it.
     *
     * <p>Only the keys the namespace's {@link AccountShape} names as its credential move.
     * Anything else at the namespace level -- a licence consent, an org-wide setting -- stays
     * there, where every account inherits it.
     *
     * <p>No-op when the namespace already uses accounts, or holds no flat credential.
     */
    public static void materialize(SpawnConfig config, String namespace) {
        materialize(config, namespace, AccountResolver.shapeOf(config, namespace));
    }

    /** As {@link #materialize(SpawnConfig, String)}, with the shape the caller already has. */
    public static void materialize(SpawnConfig config, String namespace, AccountShape shape) {
        var tree = config.tree();
        if (AccountResolver.hasAccountsBlock(tree, namespace)) return;
        var ns = tree.getField(namespace);
        if (ns == null || !ns.isObject() || !shape.hasFlatCredential(ns)) return;
        var account = shape.flatAccount(ns);
        leaves("", account, (key, value) ->
                config.setConfigSegments(accountPath(namespace, DEFAULT_ACCOUNT_NAME, key), value));
        for (var key : shape.flatKeys()) {
            config.removeConfigPath(namespace + "." + key);
        }
        // Any other name is no account's yet, and one added later under it would start serving unasked
        if (!AccountResolver.INHERIT.equals(AccountResolver.defaultName(tree, namespace))) {
            writeDefault(config, namespace, DEFAULT_ACCOUNT_NAME);
        }
    }

    /**
     * Write one field of an account. A blank value removes the field rather than emptying it.
     * A flat credential is materialized first, so writing a second account never displaces it.
     */
    public static void put(SpawnConfig config, String namespace,
                           String account, String key, String value) {
        materialize(config, namespace);
        if (value == null || value.isBlank()) {
            config.removeConfigSegments(accountPath(namespace, account, key));
        } else {
            config.setConfigSegments(accountPath(namespace, account, key), value);
            config.edits.wrote(namespace, account);
        }
        // The first account written becomes the default. Adding one later must not re-point it --
        // including when there is no default: line and the first in file order is serving.
        if (AccountResolver.defaultName(config.tree(), namespace).isBlank()
                && names(config, namespace).equals(List.of(account))) {
            writeDefault(config, namespace, account);
            config.edits.pickedDefault(namespace);
        }
    }

    /**
     * Write a value shared by every account of the namespace -- one that belongs to the
     * namespace rather than to any credential, like Bob's licence consent. Every account
     * inherits it through {@link AccountResolver#value}'s fallback.
     */
    public static void putShared(SpawnConfig config, String namespace, String key, String value) {
        if (value == null || value.isBlank()) {
            config.removeConfigPath(namespace + "." + key);
        } else {
            config.setConfigByPath(namespace + "." + key, value);
        }
    }

    /** Set the default somebody chose, which wins over one set in the file meanwhile. */
    public static void setDefault(SpawnConfig config, String namespace, String account) {
        writeDefault(config, namespace, account);
        config.edits.choseDefault(namespace);
    }

    private static void writeDefault(SpawnConfig config, String namespace, String account) {
        config.setConfigByPath(namespace + "." + AccountResolver.DEFAULT_KEY, account);
    }

    /**
     * Remove an account, re-pointing the default when it named the one going away so the
     * namespace is never left pointing at something that is gone. The new default is the first
     * usable account in file order, else the first account, else the {@code default:} line goes.
     */
    public static void remove(SpawnConfig config, String namespace, String account) {
        var shape = AccountResolver.shapeOf(config, namespace);
        materialize(config, namespace, shape);
        var wasDefault = account.equals(
                AccountResolver.defaultName(config.tree(), namespace));
        // Taken whole: an account name may hold dots, which removeConfigPath reads as nesting
        config.removeConfigSegments(namespace, AccountResolver.ACCOUNTS_KEY, account);
        if (wasDefault) moveDefault(config, namespace, shape);
    }

    /**
     * Point the default at the first of {@code preferred} that still serves, else the first usable
     * account in file order, else the first account, else remove it.
     */
    static void moveDefault(SpawnConfig config, String namespace, AccountShape shape, String... preferred) {
        var usable = AccountResolver.usableAccountNames(config.tree(), namespace, shape);
        for (var name : preferred) {
            if (!usable.contains(name) && !AccountResolver.INHERIT.equals(name)) continue;
            writeDefault(config, namespace, name);
            return;
        }
        var remaining = usable.isEmpty() ? names(config, namespace) : usable;
        if (remaining.isEmpty()) {
            config.removeConfigPath(namespace + "." + AccountResolver.DEFAULT_KEY);
        } else {
            writeDefault(config, namespace, remaining.get(0));
        }
        config.edits.pickedDefault(namespace);
    }

    /**
     * Rename an account, keeping its place in file order and moving the default with it.
     * Instances pinned to the old name are not this method's business -- they live in Incus,
     * not in the file -- so the caller re-points them.
     *
     * @throws IllegalArgumentException when {@code to} is already an account
     */
    public static void rename(SpawnConfig config, String namespace, String from, String to) {
        if (names(config, namespace).contains(to)) {
            throw new IllegalArgumentException("There is already an account named '" + to + "'.");
        }
        materialize(config, namespace);
        var wasDefault = from.equals(AccountResolver.defaultName(config.tree(), namespace));
        config.renameConfigKey(namespace + "." + AccountResolver.ACCOUNTS_KEY, from, to);
        if (config.edits.hasWritten(namespace, from)) config.edits.wrote(namespace, to);
        if (wasDefault) writeDefault(config, namespace, to);
    }

    /**
     * Remove every account under a namespace, and the flat credential of a pre-accounts file.
     * Values shared by every account stay: they describe the namespace, not a credential.
     */
    public static void clear(SpawnConfig config, String namespace) {
        clear(config, namespace, AccountResolver.shapeOf(config, namespace));
    }

    /** As {@link #clear(SpawnConfig, String)}, with the shape the caller already has. */
    public static void clear(SpawnConfig config, String namespace, AccountShape shape) {
        config.removeConfigPath(namespace + "." + AccountResolver.ACCOUNTS_KEY);
        config.removeConfigPath(namespace + "." + AccountResolver.DEFAULT_KEY);
        for (var key : shape.flatKeys()) {
            config.removeConfigPath(namespace + "." + key);
        }
    }

    /**
     * Replace every account of a namespace with a single one named {@code account}: what
     * "replace all" means, applied only once there is a credential to save.
     */
    public static void replaceAll(SpawnConfig config, String namespace, String account,
                                  java.util.Map<String, String> values) {
        var replaced = names(config, namespace);
        clear(config, namespace);
        values.forEach((key, value) -> put(config, namespace, account, key, value));
        writeDefault(config, namespace, account);
        config.edits.replacedAll(namespace, replaced, account);
    }

    private static String[] accountPath(String namespace, String account, String key) {
        return AccountResolver.accountSegments(namespace, account, key);
    }

    private static void leaves(String prefix, io.hyperfoil.tools.jjq.value.JqValue node,
                               java.util.function.BiConsumer<String, String> sink) {
        if (!(node instanceof io.hyperfoil.tools.jjq.value.JqObject object)) return;
        object.forEach((key, value) -> {
            var dotted = prefix.isEmpty() ? key : prefix + "." + key;
            if (value.isObject()) {
                leaves(dotted, value, sink);
            } else if (!value.isContainer()) {
                // Jackson parity: NullNode is a value node reading as "null".
                var text = value.isNull() ? "null" : value.asText();
                if (!text.isBlank()) sink.accept(dotted, text);
            }
        });
    }
}
