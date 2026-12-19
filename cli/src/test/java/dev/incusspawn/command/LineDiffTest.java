package dev.incusspawn.command;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LineDiffTest {

    private static String shown(List<LineDiff.Line> diff) {
        return diff.stream().map(l -> l.mark() == '@' ? "@@ " + l.text() + " @@" : l.mark() + l.text())
                .collect(Collectors.joining("\n"));
    }

    private static String numbered(int from, int to) {
        return IntStream.range(from, to).mapToObj(i -> "line " + i).collect(Collectors.joining("\n")) + "\n";
    }

    @Test
    void theSameLinesHaveNoDiff() {
        assertEquals(List.of(), LineDiff.of("a\nb\n", "a\nb\n"));
    }

    @Test
    void aChangedLineIsShownWithItsContextAsDiffUNumbersIt() {
        var before = numbered(1, 10);
        var after = before.replace("line 5\n", "line five\n");
        assertEquals("""
                @@ -2,7 +2,7 @@
                 line 2
                 line 3
                 line 4
                -line 5
                +line five
                 line 6
                 line 7
                 line 8""", shown(LineDiff.of(before, after)));
    }

    @Test
    void changesFarApartAreTwoHunksAndAnAddedFileStartsAtZero() {
        var before = numbered(1, 30);
        var after = before.replace("line 2\n", "line two\n").replace("line 25\n", "line twenty-five\n");
        var diff = LineDiff.of(before, after);
        assertEquals(2, diff.stream().filter(l -> l.mark() == '@').count(), shown(diff));
        assertEquals("@@ -0,0 +1,2 @@\n+a\n+b", shown(LineDiff.of("", "a\nb\n")));
        assertEquals("@@ -1,2 +0,0 @@\n-a\n-b", shown(LineDiff.of("a\nb\n", "")));
    }

    @Test
    void aMiddleTooLargeToCompareIsShownRemovedAndAddedWhole() {
        var before = numbered(0, 3000);
        var after = numbered(5000, 8000);
        var diff = LineDiff.of(before, after);
        assertEquals(3000, diff.stream().filter(l -> l.mark() == '-').count());
        assertEquals(3000, diff.stream().filter(l -> l.mark() == '+').count());
        assertTrue(diff.getFirst().text().startsWith("-1,3000 +1,3000"), diff.getFirst().text());
    }
}
