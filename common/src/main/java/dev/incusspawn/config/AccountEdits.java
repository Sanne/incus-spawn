package dev.incusspawn.config;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * What a command did to a configuration's accounts since the last save that comparing values does
 * not show, for {@link SpawnConfig#save} to merge by (#3618).
 *
 * <p>Signing in again to a ChatGPT account leaves its entry, {@code type: chatgpt}, as it was, and
 * a default isx picked reads like one the person chose.
 */
final class AccountEdits {
    record Account(String namespace, String name) {}

    /** The accounts given a credential here, whether or not their entry reads differently. */
    final Set<Account> written = new HashSet<>();

    /** The namespaces whose default isx picked: nobody's answer, so one chosen meanwhile wins. */
    final Set<String> pickedDefaults = new HashSet<>();

    /** The namespaces whose default a person chose, even when it is the one that was set. */
    final Set<String> chosenDefaults = new HashSet<>();

    void pickedDefault(String namespace) {
        chosenDefaults.remove(namespace);
        pickedDefaults.add(namespace);
    }

    void choseDefault(String namespace) {
        pickedDefaults.remove(namespace);
        chosenDefaults.add(namespace);
    }

    /**
     * "Replace" makes {@code name} the default. That is the person's choice when it takes other
     * accounts away; a namespace's first account, or a new credential for its only one, says
     * nothing about the default.
     */
    void replacedAll(String namespace, Collection<String> replaced, String name) {
        if (replaced.stream().allMatch(name::equals)) pickedDefault(namespace);
        else choseDefault(namespace);
    }

    void wrote(String namespace, String name) {
        written.add(new Account(namespace, name));
    }

    boolean hasWritten(String namespace, String name) {
        return written.contains(new Account(namespace, name));
    }

    void saved() {
        written.clear();
        pickedDefaults.clear();
        chosenDefaults.clear();
    }
}
