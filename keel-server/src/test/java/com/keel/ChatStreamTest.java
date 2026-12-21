package com.keel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ChatStreamTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<String> previews = new ArrayList<>();

    private LlmClient.LlmReply read(String s) throws Exception {
        return new ChatStream(json,previews::add,1000).read(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void separatesUsageReasoningAndText() throws Exception {
        var reply = read("""
                : ping

                data: {"choices":[{"index":0,"delta":{"reasoning_content":"hidden"},"finish_reason":null}]}

                data: {"choices":[{"index":0,"delta":{"content":"你"}}]}

                data: {"choices":[{"index":0,"delta":{"content":"好"},"finish_reason":"stop"}]}

                data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":2}}

                data: [DONE]

                """.replace("\n","\r\n"));
        assertEquals(List.of("你","好"),previews);
        assertEquals(new LlmClient.LlmReply("你好",List.of(),7,2),reply);
    }

    @Test void restoresInterleavedToolCallsInIndexOrderWithoutExposingArguments() throws Exception {
        var reply = read("""
                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"b","function":{"name":"lookup","arguments":"{"}},{"index":0,"id":"a","function":{"name":"find","arguments":"{"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}},{"index":1,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """);
        assertTrue(previews.isEmpty());
        assertEquals("a",reply.toolCalls().get(0).id());
        assertEquals("b",reply.toolCalls().get(1).id());
        assertEquals("{}",reply.toolCalls().get(1).argumentsJson());
    }

    @Test void aRejectedOrMalformedFrameCannotExposeItsTextAsAPreview() {
        for (String choice : List.of("""
                {"delta":{"content":"restricted"},"finish_reason":"content_filter"}
                ""","""
                {"delta":{"content":"partial","tool_calls":"bad"},"finish_reason":"stop"}
                ""","""
                {"delta":{"content":42},"finish_reason":"stop"}
                """)) {
            String input = "data: {\"choices\":["+choice.strip()+"]}\n\ndata: [DONE]\n\n";
            assertThrows(GlobalErrors.BizException.class,() -> read(input));
            assertTrue(previews.isEmpty());
        }
    }

    @Test void incompleteDataNeverYieldsACommittableReply() {
        String partial = "data: {\"choices\":[{\"delta\":{\"content\":\"半句\"}}]}\n\n";
        for (String ending : List.of("", "data: [DONE]\n\n",
                "data: {\"choices\":[{\"finish_reason\":\"stop\"}]}\n\n",
                "data: {\"error\":{\"message\":\"failure\"}}\n\n",
                "data: {\"choices\":[{\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n")) {
            var failure = assertThrows(GlobalErrors.BizException.class, () -> read(partial+ending));
            assertEquals("INCOMPLETE_OUTPUT",failure.code());
        }
    }
}
