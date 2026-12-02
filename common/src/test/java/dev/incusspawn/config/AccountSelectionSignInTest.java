package dev.incusspawn.config;

import dev.incusspawn.tool.CodexSetup;
import dev.incusspawn.tool.GeminiSetup;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Whether the proxy checks proven requests against a sign-in account: decided by each namespace's shape. */
class AccountSelectionSignInTest {

    private static final Map<String, dev.incusspawn.tool.ToolSetup> SETUPS = AccountSelection.byNamespace(
            Map.of("codex", new CodexSetup(), "gemini-cli", new GeminiSetup()));

    @Test
    void aChatGptOrGoogleAccountTurnsTheCheckOn() {
        assertTrue(AccountSelection.anySignInAccount(
                JqValues.parse("{\"openai\":{\"accounts\":{\"key\":{\"apiKey\":\"sk-x\"},\"sub\":{\"type\":\"chatgpt\"}}}}"), SETUPS));
        assertTrue(AccountSelection.anySignInAccount(
                JqValues.parse("{\"gemini\":{\"accounts\":{\"me\":{\"type\":\"google\"}}}}"), SETUPS));
    }

    @Test
    void keyAccountsAloneLeaveItOff() {
        assertFalse(AccountSelection.anySignInAccount(
                JqValues.parse("{\"openai\":{\"accounts\":{\"key\":{\"apiKey\":\"sk-x\"}}},"
                        + "\"gemini\":{\"accounts\":{\"work\":{\"apiKey\":\"k\"}}}}"), SETUPS));
        assertFalse(AccountSelection.anySignInAccount(JqValues.parse("{}"), SETUPS));
    }

    @Test
    void aNamespaceWithoutItsToolIsNotRead() {
        assertFalse(AccountSelection.anySignInAccount(
                JqValues.parse("{\"openai\":{\"accounts\":{\"sub\":{\"type\":\"chatgpt\"}}}}"), Map.of()));
    }
}
