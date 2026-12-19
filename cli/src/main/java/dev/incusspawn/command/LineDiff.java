package dev.incusspawn.command;

import java.util.ArrayList;
import java.util.List;

/**
 * A unified diff of two texts, line by line, for a person reviewing a change before it is written
 * ({@code isx workshop review}, #3336): {@code @@} hunk headers, then each line marked {@code ' '}
 * (kept), {@code '-'} (removed) or {@code '+'} (added), with {@link #CONTEXT} kept lines around
 * each change.
 *
 * <p>The common start and end are cut before the longest common subsequence is computed, so an
 * edit of a few lines costs little. What is left between them is compared cell by cell only up to
 * {@link #MAX_CELLS}; past that the middle is shown as removed whole and added whole, which is
 * longer to read but never hides a line.
 */
final class LineDiff {

    /** Kept lines shown before and after each change. */
    static final int CONTEXT = 3;

    /** The largest table of the common subsequence computed, in cells: 32 MiB of ints. */
    static final long MAX_CELLS = 8L * 1024 * 1024;

    /** One line of the diff: {@code mark} is {@code ' '}, {@code '-'}, {@code '+'} or {@code '@'} for a hunk header. */
    record Line(char mark, String text) {}

    private LineDiff() {}

    /** The diff from {@code before} to {@code after}, empty when they hold the same lines. */
    static List<Line> of(String before, String after) {
        var a = before.lines().toList();
        var b = after.lines().toList();
        var ops = operations(a, b);
        return hunks(ops);
    }

    /** One step of the edit script: the line, and its index in each text it is in (-1 where it is not). */
    private record Op(char mark, String text, int inA, int inB) {}

    private static List<Op> operations(List<String> a, List<String> b) {
        int start = 0;
        while (start < a.size() && start < b.size() && a.get(start).equals(b.get(start))) start++;
        int endA = a.size();
        int endB = b.size();
        while (endA > start && endB > start && a.get(endA - 1).equals(b.get(endB - 1))) {
            endA--;
            endB--;
        }
        var ops = new ArrayList<Op>(Math.max(a.size(), b.size()) + 8);
        for (int i = 0; i < start; i++) ops.add(new Op(' ', a.get(i), i, i));
        middle(a, b, start, endA, endB, ops);
        for (int i = 0; endA + i < a.size(); i++) ops.add(new Op(' ', a.get(endA + i), endA + i, endB + i));
        return ops;
    }

    /** The edit script of {@code a[start, endA)} to {@code b[start, endB)}, added to {@code ops}. */
    private static void middle(List<String> a, List<String> b, int start, int endA, int endB, List<Op> ops) {
        int n = endA - start;
        int m = endB - start;
        if ((long) (n + 1) * (m + 1) > MAX_CELLS) {
            for (int i = start; i < endA; i++) ops.add(new Op('-', a.get(i), i, -1));
            for (int j = start; j < endB; j++) ops.add(new Op('+', b.get(j), -1, j));
            return;
        }
        // lcs[i][j]: the longest common subsequence of a[start+i..endA) and b[start+j..endB)
        var lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = a.get(start + i).equals(b.get(start + j))
                        ? lcs[i + 1][j + 1] + 1
                        : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (a.get(start + i).equals(b.get(start + j))) {
                ops.add(new Op(' ', a.get(start + i), start + i, start + j));
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                ops.add(new Op('-', a.get(start + i), start + i, -1));
                i++;
            } else {
                ops.add(new Op('+', b.get(start + j), -1, start + j));
                j++;
            }
        }
        for (; i < n; i++) ops.add(new Op('-', a.get(start + i), start + i, -1));
        for (; j < m; j++) ops.add(new Op('+', b.get(start + j), -1, start + j));
    }

    /** The changed operations with {@link #CONTEXT} kept lines around them, grouped under {@code @@} headers. */
    private static List<Line> hunks(List<Op> ops) {
        var out = new ArrayList<Line>();
        int k = 0;
        while (k < ops.size()) {
            if (ops.get(k).mark() == ' ') {
                k++;
                continue;
            }
            int from = Math.max(0, k - CONTEXT);
            // Extend through every change whose context touches this hunk's
            int to = k;
            int lastChange = k;
            while (to < ops.size()) {
                if (ops.get(to).mark() != ' ') lastChange = to;
                else if (to - lastChange > 2 * CONTEXT) break;
                to++;
            }
            to = Math.min(ops.size(), lastChange + CONTEXT + 1);
            out.add(new Line('@', header(ops, from, to)));
            for (int x = from; x < to; x++) out.add(new Line(ops.get(x).mark(), ops.get(x).text()));
            k = to;
        }
        return out;
    }

    /** {@code -l,s +l,s}: where the hunk starts in each text, from 1, and how many of its lines are in it. */
    private static String header(List<Op> ops, int from, int to) {
        int countA = 0;
        int countB = 0;
        int firstA = -1;
        int firstB = -1;
        for (int x = from; x < to; x++) {
            var op = ops.get(x);
            if (op.inA() >= 0) {
                countA++;
                if (firstA < 0) firstA = op.inA();
            }
            if (op.inB() >= 0) {
                countB++;
                if (firstB < 0) firstB = op.inB();
            }
        }
        // An empty side starts where the other one's lines are, as diff -u numbers it
        if (firstA < 0) firstA = before(ops, from, true);
        if (firstB < 0) firstB = before(ops, from, false);
        return "-" + (countA == 0 ? firstA : firstA + 1) + "," + countA
                + " +" + (countB == 0 ? firstB : firstB + 1) + "," + countB;
    }

    /** How many lines of one text come before operation {@code at}. */
    private static int before(List<Op> ops, int at, boolean inA) {
        for (int x = at - 1; x >= 0; x--) {
            int index = inA ? ops.get(x).inA() : ops.get(x).inB();
            if (index >= 0) return index + 1;
        }
        return 0;
    }
}
