package dev.incusspawn.util;

import java.util.Collection;
import java.util.List;

/**
 * An {@link Output} that passes every method on to {@link #delegate()}: the one list of them a
 * decorator overrides from, so a method {@code Output} gains is forwarded by adding it here once,
 * never falling through to a default that drops it ({@code OutputBindingTest}).
 */
abstract class ForwardingOutput implements Output {

    /** Where each message goes. */
    abstract Output delegate();

    @Override public List<Output> destinations() { return delegate().destinations(); }
    @Override public void warn(TerminalText msg, TerminalText... details) { delegate().warn(msg, details); }
    @Override public void error(TerminalText msg, TerminalText... details) { delegate().error(msg, details); }
    @Override public void warnAside(TerminalText msg) { delegate().warnAside(msg); }
    @Override public void stepWarn(TerminalText msg) { delegate().stepWarn(msg); }
    @Override public void warnBanner(TerminalText title, TerminalText... lines) { delegate().warnBanner(title, lines); }
    @Override public void stepFail(TerminalText msg) { delegate().stepFail(msg); }
    @Override public void note(TerminalText msg) { delegate().note(msg); }
    @Override public Block header(TerminalText msg, TerminalText detail) { return delegate().header(msg, detail); }
    @Override public Block buildHeader(TerminalText name, int index, int total) { return delegate().buildHeader(name, index, total); }
    @Override public Block branchHeader(TerminalText name, TerminalText source) { return delegate().branchHeader(name, source); }
    @Override public Block section(TerminalText msg) { return delegate().section(msg); }
    @Override public Group group(TerminalText title, TerminalText detail) { return Group.on(this, delegate().group(title, detail)); }
    @Override public String indent() { return delegate().indent(); }
    @Override public void step(TerminalText msg) { delegate().step(msg); }
    @Override public java.io.PrintStream results() { return delegate().results(); }
    @Override public void frame(TerminalText... lines) { delegate().frame(lines); }
    @Override public void gap() { delegate().gap(); }
    @Override public void prompt(TerminalText question) { delegate().prompt(question); }
    @Override public void windowTitle(TerminalText title) { delegate().windowTitle(title); }
    @Override public void pushWindowTitle(TerminalText title) { delegate().pushWindowTitle(title); }
    @Override public void popWindowTitle() { delegate().popWindowTitle(); }
    @Override public void stepNote(TerminalText msg) { delegate().stepNote(msg); }
    @Override public void failureDetail(TerminalText msg) { delegate().failureDetail(msg); }
    @Override public void ok(TerminalText msg) { delegate().ok(msg); }
    @Override public void list(Collection<TerminalText> items) { delegate().list(items); }
    @Override public void stepStart(TerminalText msg) { delegate().stepStart(msg); }
    @Override public void stepProgress(java.util.function.Supplier<TerminalText> detail) { delegate().stepProgress(detail); }
    @Override public void stepDone(TerminalText detail) { delegate().stepDone(detail); }
    @Override public void stepBreak() { delegate().stepBreak(); }
    @Override public void releaseTerminal() { delegate().releaseTerminal(); }
    @Override public void abandonStep() { delegate().abandonStep(); }
    @Override public void abandonOwnStep() { delegate().abandonOwnStep(); }
}
