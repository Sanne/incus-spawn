package dev.incusspawn.git;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static dev.incusspawn.git.GitTestUtils.git;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PreparationGitTest {

    @TempDir Path tmp;

    /** Git output that is not UTF-8, such as a ref name Git allows, fails preparation rather than being read changed. */
    @Test
    void outputThatIsNotUtf8Fails() throws Exception {
        var repo = repoWithValue(new byte[] {'r', 'e', 'f', (byte) 0xff});
        var e = assertThrows(IOException.class,
                () -> PreparationGit.run(repo, null, null, List.of("config", "--get", "isx.value")));
        assertEquals("Git preparation read output that is not UTF-8", e.getMessage());
    }

    @Test
    void utf8OutputIsRead() throws Exception {
        var repo = repoWithValue("réf".getBytes(StandardCharsets.UTF_8));
        assertEquals("réf", PreparationGit.run(repo, null, null, List.of("config", "--get", "isx.value")));
    }

    private Path repoWithValue(byte[] value) throws IOException, InterruptedException {
        var repo = Files.createDirectory(tmp.resolve("repo.git"));
        git(repo, "init", "-q", "--bare");
        var section = "[isx]\n\tvalue = ".getBytes(StandardCharsets.US_ASCII);
        var line = new byte[section.length + value.length + 1];
        System.arraycopy(section, 0, line, 0, section.length);
        System.arraycopy(value, 0, line, section.length, value.length);
        line[line.length - 1] = '\n';
        Files.write(repo.resolve("config"), line, StandardOpenOption.APPEND);
        return repo;
    }
}
