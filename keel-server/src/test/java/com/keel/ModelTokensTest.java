package com.keel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.api.AgentMessage;
import com.keel.api.ToolDescriptor;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ModelTokensTest {
    private final ObjectMapper json = new ObjectMapper();
    private final RunLimits limits = new RunLimits(1000,16000,128,1024,4096);

    @Test void reservesOutputAndKeepsSystemMessagesAndCurrentTurn() throws Exception {
        var tokens = new ModelTokens("gpt-4",200,"",limits,Optional.empty());
        var system = AgentMessage.system("保留指令");
        var current = AgentMessage.user("现在的问题");
        var messages = List.of(system,AgentMessage.user("旧问题"),AgentMessage.assistant("旧回答".repeat(80)),current);
        var selected = ModelBudget.fit(json,messages,List.of(),16000,tokens);
        assertEquals(List.of(system,current),selected.messages());
        var tool = new ToolDescriptor("lookup","描述".repeat(100),"{}");
        assertThrows(IllegalArgumentException.class, () ->
                ModelBudget.fit(json,messages,List.of(tool),16000,tokens));
        assertThrows(IllegalArgumentException.class, () -> ModelBudget.fit(json,messages,List.of(),8,tokens));
        assertEquals(messages,ModelBudget.fit(json,messages,List.of(),16000,
                new ModelTokens("custom",0,"",limits,Optional.empty())).messages());
    }

    @Test void explicitEncodingAndCustomCountersWorkForGatewayAliases() {
        var aliases = new ModelTokens("alias",200,"o200k_base",limits,Optional.empty());
        assertTrue(aliases.fits("中英文 <|endoftext|>".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var exact = new ModelTokens("alias",200,"",limits,Optional.of((model,body) -> {
            assertEquals("alias",model);
            return Integer.parseInt(body);
        }));
        assertTrue(exact.fits(new byte[]{'7','2'}));
        assertFalse(exact.fits(new byte[]{'7','3'}));
        assertThrows(IllegalArgumentException.class, () -> new ModelTokens("alias",200,"",limits,Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new ModelTokens("alias",128,"",limits,Optional.empty()));
    }
}
