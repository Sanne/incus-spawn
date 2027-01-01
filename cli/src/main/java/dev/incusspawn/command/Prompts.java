package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Headless;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalStreams;
import dev.incusspawn.util.TerminalText;

import java.io.Console;

/**
 * Where an interactive command reads its answers from.
 *
 * <p>Interactive code takes this rather than a {@link Console}, which is final and so cannot be
 * stood in for: a method that accepts a {@code Console} is reachable only by a human at a
 * keyboard, and that is how {@code isx init}'s credential flows shipped bugs no test could have
 * caught (#772). Production reads the terminal through {@link #of(Console)}; tests hand in
 * canned answers.
 *
 * <p>Both methods answer {@code null} at EOF, exactly as {@code Console} does, so every caller
 * keeps deciding for itself what running out of input means.
 *
 * <p>The question is shown here too ({@link #show}, {@link #ask}), with the lines said only
 * because one is asked ({@link #say}: its options, a re-ask), so what a flow asks and what it
 * reads live in one place, and a test sees both (#1703). The terminal's are shown through the
 * bound output ({@code BuildOutput.prompt}, a {@code step} for a said line), at its step
 * indent, so a question asked in a group sits in it. What a flow reports between questions is
 * not the conversation: it goes through {@code BuildOutput}.
 *
 * <p>What is shown is {@link TerminalText} (#3163). A question or a line given as a string is made
 * safe with {@link TerminalText#lines}, since it often names an account, a path or what was typed;
 * one that holds a link or a colour is handed over as {@code TerminalText}. An implementation
 * overrides the {@code TerminalText} methods alone.
 */
public interface Prompts {

    /** One line of input, or {@code null} at EOF. */
    String readLine();

    /**
     * One line of input that must not be echoed -- a token, a key -- or {@code null} at EOF.
     * Kept distinct from {@link #readLine()} so that a secret prompt quietly turning into an
     * echoing one is something a test can notice.
     */
    char[] readPassword();

    /**
     * Shows {@code question} where its answer is typed: through the bound output
     * ({@code BuildOutput.prompt}), at the step indent, with no line end.
     */
    default void show(TerminalText question) {
        BuildOutput.prompt(question);
    }

    /** {@link #show(TerminalText)} of a question as {@link TerminalText#lines} makes it safe. */
    default void show(String question) {
        show(TerminalText.lines(question));
    }

    /** A line said only because a question is asked, such as an option or a re-ask: a step of the bound output. */
    default void say(TerminalText line) {
        BuildOutput.step(line);
    }

    /** {@link #say(TerminalText)} of a line as {@link TerminalText#lines} makes it safe. */
    default void say(String line) {
        say(TerminalText.lines(line));
    }

    /** {@link #show}s the question and reads its answer: {@code null} at EOF. */
    default String ask(TerminalText question) {
        show(question);
        return readLine();
    }

    /** {@link #ask(TerminalText)} of a question as {@link TerminalText#lines} makes it safe. */
    default String ask(String question) {
        return ask(TerminalText.lines(question));
    }

    /**
     * Asks a question with several choices, laid out one way for every wizard (#2492): a blank
     * line, the question as the lead-in, the options numbered
     * and indented as a group (a newline in an option continues it under its text), a note
     * that holds for several options once, and a final prompt that says what Enter does.
     * The lines are said, the prompt is shown, so a test reads the whole conversation.
     *
     * <p>A prompt says what Enter does in one of two forms and no other (#2528). Where Enter
     * takes one of the choices, that choice is in brackets, {@code Choice [1]:} ({@link
     * #chooseDefault}), as {@code Choice [Y]:} and {@code (Y/n)} show theirs. Where Enter does
     * something no choice does, the prompt ends in it: {@code Choice, or Enter to skip:}, as
     * {@code Paste the token, or Enter to go back:} does. Where Enter does nothing, {@code
     * Choice:}.
     *
     * @param question  what is asked, shown as given: a question and a numbered list need no
     *                  "Choose one" after them (#2528)
     * @param options   one entry per choice, one or two lines each
     * @param note      a line after the list, or {@code null}
     * @param enterDoes what an empty answer does that no choice does, as it completes
     *                  "or Enter to ...": e.g. "skip"; null when an empty answer chooses
     *                  nothing, so the caller asks again
     * @return the answer as typed, {@code null} at EOF
     */
    default String choose(String question, java.util.List<String> options, String note, String enterDoes) {
        return chooseShown(question, safe(options), note, enterDoes);
    }

    /** {@link #choose} of options shown as they are given, so one can name what a person approves whole ({@link TerminalText#exact}). */
    default String chooseShown(String question, java.util.List<TerminalText> options, String note, String enterDoes) {
        sayOptions(question, options, note);
        return ask(choiceEnterDoes(enterDoes));
    }

    /**
     * {@link #choose} where Enter takes one of the choices: the prompt shows its number in
     * brackets, {@code Choice [1]:}. The caller reads an empty answer as that choice.
     *
     * @param defaultOption the number, from 1, of the choice Enter takes
     * @return the answer as typed, {@code null} at EOF
     */
    default String chooseDefault(String question, java.util.List<String> options, String note, int defaultOption) {
        sayOptions(question, safe(options), note);
        return ask(choiceEnterTakes(String.valueOf(defaultOption)));
    }

    /**
     * The prompt of a choice where Enter takes one of the answers, that answer in brackets:
     * {@code Choice [1]:}, {@code Choice [Y]:} (#2528). Every such prompt is built here, so the
     * form holds by construction ({@code ChoicePromptGateTest}).
     *
     * @param answer the label of the answer Enter takes, as typed: a number or a letter
     */
    static String choiceEnterTakes(String answer) {
        return "Choice [" + answer + "]: ";
    }

    /**
     * The prompt of a choice where Enter does something no answer does, ending in it:
     * {@code Choice, or Enter to skip:}; or, when Enter does nothing, {@code Choice:} (#2528).
     * Every such prompt is built here ({@code ChoicePromptGateTest}).
     *
     * @param enterDoes what an empty answer does, as it completes "or Enter to ...": e.g.
     *                  "skip"; null when an empty answer does nothing, so the caller asks again
     */
    static String choiceEnterDoes(String enterDoes) {
        return enterDoes == null ? choice() : "Choice, or Enter to " + enterDoes + ": ";
    }

    /**
     * The prompt of a choice where Enter does nothing, so the caller asks again: {@code Choice:}
     * (#2528).
     */
    static String choice() {
        return "Choice: ";
    }

    /**
     * {@link #choose}'s layout for a question that takes several answers: the lead-in says so,
     * and the prompt asks for numbers, showing two with their comma, or {@code all}.
     *
     * @param enterDoes what an empty answer does, as it completes "or Enter to ...": e.g. "skip"
     * @return the answer as typed, {@code null} at EOF
     */
    default String chooseSeveral(String question, java.util.List<String> options, String enterDoes) {
        return chooseSeveralShown(question, safe(options), enterDoes);
    }

    /** {@link #chooseSeveral} of options shown as they are given, as {@link #chooseShown} shows them. */
    default String chooseSeveralShown(String question, java.util.List<TerminalText> options, String enterDoes) {
        sayOptions(question + " Choose one or more:", options, null);
        return ask("Numbers (1,3) or 'all', or Enter to " + enterDoes + ": ");
    }

    private static java.util.List<TerminalText> safe(java.util.List<String> options) {
        return options.stream().map(TerminalText::lines).toList();
    }

    /** The lead-in, the numbered options and the note of {@link #choose} and {@link #chooseSeveral}. */
    private void sayOptions(String leadIn, java.util.List<TerminalText> options, String note) {
        BuildOutput.gap();
        say(leadIn);
        say("");
        var width = String.valueOf(options.size()).length() + 2;
        for (int i = 0; i < options.size(); i++) {
            var lines = options.get(i).text().split("\n");
            var number = (i + 1) + ".";
            say(TerminalText.exact("  " + number + " " + lines[0]));
            for (int l = 1; l < lines.length; l++) say(TerminalText.exact("  " + " ".repeat(width) + lines[l]));
        }
        if (note != null) {
            say("");
            say(note);
        }
        say("");
    }

    /** {@link #show}s the question and reads its answer without echoing it: {@code null} at EOF. */
    default char[] askSecret(String question) {
        show(question);
        return readPassword();
    }

    /**
     * These prompts with what they show on {@code out}, whatever output is bound: for a question
     * asked while the bound one is a log, which would drop it. Null stays null.
     */
    static Prompts shownOn(Output out, Prompts prompts) {
        if (prompts == null) return null;
        return new Prompts() {
            @Override
            public void show(TerminalText question) {
                out.prompt(question);
            }

            @Override
            public void say(TerminalText line) {
                out.step(line);
            }

            @Override
            public String readLine() {
                return prompts.readLine();
            }

            @Override
            public char[] readPassword() {
                return prompts.readPassword();
            }
        };
    }

    static Prompts of(Console console) {
        return new Prompts() {
            @Override
            public String readLine() {
                return console.readLine();
            }

            @Override
            public char[] readPassword() {
                return console.readPassword();
            }

        };
    }

    /**
     * The process's terminal, or {@code null} unless stdin and stdout are a terminal
     * ({@link TerminalStreams#terminal}), where a question would otherwise read the caller's piped
     * input as its answer. Also {@code null} when headless ({@code isx mcp}), where stdin is the
     * protocol stream.
     */
    static Prompts terminal() {
        if (Headless.active()) return null;
        var console = TerminalStreams.terminal();
        return console == null ? null : of(console);
    }
}
