package dev.incusspawn.command;

import dev.incusspawn.util.TerminalText;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Canned answers for an interactive flow, in the order it asks for them.
 *
 * <p>Each answer is scripted either as a plain {@link #line} or as a {@link #secret}, and handing
 * one to the other kind of prompt fails the test: a token prompt that quietly started reading
 * through an echoing {@code readLine()} would put the credential on screen, and nothing else
 * would notice. Once the script runs out every read answers {@code null}, as a closed stdin
 * does, so a flow can be driven to its end the way {@code isx init </dev/null} drives it in CI.
 *
 * <p>Failure messages name an answer by its position in the script and never print a secret's
 * value: catching a secret read through the wrong prompt must not itself put it in a CI log.
 */
final class ScriptedPrompts implements Prompts {

    private record Answer(int position, String value, boolean secret) {
        @Override
        public String toString() {
            return secret ? "secret #" + position : "line #" + position + " '" + value + "'";
        }
    }

    private final Deque<Answer> answers = new ArrayDeque<>();
    /** What the flow showed and said, in order: a question as {@code "? <question>"}, a said line as itself. */
    private final java.util.List<String> conversation = new java.util.ArrayList<>();
    private int scripted = 1;
    private int readsPastEnd;

    /** Plain lines only; the common case for menus. */
    static ScriptedPrompts lines(String... values) {
        return new ScriptedPrompts().line(values);
    }

    ScriptedPrompts line(String... values) {
        for (var value : values) answers.add(new Answer(scripted++, value, false));
        return this;
    }

    ScriptedPrompts secret(String value) {
        answers.add(new Answer(scripted++, value, true));
        return this;
    }

    /** Recorded, and shown through the bound output as the terminal's prompts show it, so a recorder sees it in order. */
    @Override
    public void show(TerminalText question) {
        conversation.add("? " + question.text());
        Prompts.super.show(question);
    }

    @Override
    public void say(TerminalText line) {
        conversation.add(line.text());
        Prompts.super.say(line);
    }

    /** What the flow showed and said, in order: each question as {@code "? <question>"}. */
    java.util.List<String> conversation() {
        return java.util.List.copyOf(conversation);
    }

    /** The questions the flow showed, in order. */
    java.util.List<String> questions() {
        return conversation.stream().filter(l -> l.startsWith("? ")).map(l -> l.substring(2)).toList();
    }

    @Override
    public String readLine() {
        return next(false);
    }

    @Override
    public char[] readPassword() {
        var value = next(true);
        return value == null ? null : value.toCharArray();
    }

    private String next(boolean secret) {
        var answer = answers.poll();
        if (answer == null) {
            readsPastEnd++;
            return null;
        }
        if (answer.secret() != secret) {
            throw new AssertionError(secret
                    ? "a secret prompt read " + answer + ", which the script expects to be an ordinary line"
                    : "an echoing prompt read " + answer + ", which the script expects to be entered as a secret");
        }
        return answer.value();
    }

    /** Every scripted answer was asked for, and nothing was asked beyond them. */
    void assertFullyConsumed() {
        if (!answers.isEmpty()) {
            throw new AssertionError("the flow ended without asking for: " + answers);
        }
        if (readsPastEnd > 0) {
            throw new AssertionError("the flow asked " + readsPastEnd + " more question(s) than scripted");
        }
    }
}
