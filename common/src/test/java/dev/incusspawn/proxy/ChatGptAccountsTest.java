package dev.incusspawn.proxy;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.HostRoutes;
import dev.incusspawn.tool.CodexSetup;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatGptAccountsTest {

    @Test
    void noHostRouteCanTakeChatGptsHosts() {
        // ToolProxyResolver.hostRoutes leaves them out of its clash check because of this
        for (var domain : ChatGptAccounts.DOMAINS) {
            assertFalse(domain.endsWith(HostRoutes.SUFFIX), domain);
        }
    }

    @Test
    void onlyAChatGptAccountTurnsItOn() {
        assertTrue(ChatGptAccounts.enabledBy(JqValues.parse("{\"openai\":{\"accounts\":{\"a\":{\"type\":\"chatgpt\"}}}}")));
        assertFalse(ChatGptAccounts.enabledBy(JqValues.parse("{\"openai\":{\"accounts\":{\"a\":{\"apiKey\":\"sk-x\"}}}}")));
        assertFalse(ChatGptAccounts.enabledBy(JqValues.parse("{}")));
    }

    @Test
    void aChatGptAccountNeedsNoKeyAndAKeyedOneStillDoes() {
        var shape = new CodexSetup().accountShape();
        assertTrue(shape.hasCredential(Map.of("type", "chatgpt")));
        assertTrue(shape.hasCredential(Map.of("apiKey", "sk-real")));
        assertFalse(shape.hasCredential(Map.of("type", "api-key")));
        assertFalse(shape.hasCredential(Map.of()));
        assertTrue(shape.accountKeys().contains("type"));

        assertEquals("", shape.problem(JqValues.parse("{\"type\":\"chatgpt\"}"), JqValues.parse("{}")));
        assertEquals("", shape.problem(JqValues.parse("{\"apiKey\":\"sk-real\"}"), JqValues.parse("{}")));
        assertEquals("", shape.problem(JqValues.parse("{\"type\":\"api-key\",\"apiKey\":\"sk-real\"}"), JqValues.parse("{}")));
        assertEquals("", shape.problem(JqValues.parse("{}"), JqValues.parse("{\"apiKey\":\"flat\"}")),
                "a flat key is inherited");
        assertEquals("it holds no credential", shape.problem(JqValues.parse("{}"), JqValues.parse("{}")));
        assertEquals("it holds no credential", shape.problem(JqValues.parse("{\"type\":\"api-key\"}"), JqValues.parse("{}")));
        assertTrue(shape.problem(JqValues.parse("{\"type\":\"oauth\"}"), JqValues.parse("{}")).contains("oauth"));

        var tree = JqValues.parse("""
                {"openai":{"accounts":{"incomplete":{"type":"api-key"},"sso":{"type":"chatgpt"}},"default":"incomplete"}}
                """);
        assertEquals(List.of("sso"), AccountResolver.usableAccountNames(tree, "openai", shape));
        assertEquals("sso", AccountResolver.effectiveAccount(tree, "openai", shape, null));
    }
}
