package com.keel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.api.AgentMessage;
import com.keel.api.ToolDescriptor;
import com.keel.hook.*;
import com.keel.runtime.AgentLoop;
import com.keel.runtime.RunContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AgentLoopRegressionTest {
    @Test void beforeToolCannotRewriteCallIdToBlankOrDuplicate() {
        for (String rewrittenId : List.of("", "   ", "c1")) {
            var step = new AtomicInteger();
            var services = new AgentLoop.Services() {
                @Override public HookReply invoke(HookRequest input, int s) {
                    if (input.hasBeforeTool() && "c2".equals(input.getBeforeTool().getId())) {
                        return HookReply.newBuilder().setAction(Action.MODIFY)
                                .setCall(input.getBeforeTool().toBuilder().setId(rewrittenId).build()).build();
                    }
                    return HookReply.newBuilder().setAction(Action.CONTINUE).build();
                }
                @Override public List<ToolDescriptor> tools(List<Tool> requested) { return List.of(); }
                @Override public AgentLoop.Recall recall(boolean includeFacts) {
                    return new AgentLoop.Recall(List.of(), Map.of(), 0);
                }
                @Override public Proposal proposal() { return null; }
                @Override public AgentLoop.Inference infer(List<AgentMessage> messages, List<ToolDescriptor> tools) {
                    if (step.getAndIncrement() == 0) {
                        var model = ModelResult.newBuilder()
                                .addToolCalls(Call.newBuilder().setId("c1").setName("lookup").setArgumentsJson("{}"))
                                .addToolCalls(Call.newBuilder().setId("c2").setName("lookup").setArgumentsJson("{}"))
                                .build();
                        return new AgentLoop.Inference(model, 10, 0);
                    }
                    return new AgentLoop.Inference(ModelResult.newBuilder().setContent("ok").build(), 10, 0);
                }
                @Override public void modelFinished(ModelResult result, boolean custom) {}
                @Override public void authorize(Call call, String originalName) {}
                @Override public String execute(Call call, int s) { return "done"; }
                @Override public AutoCloseable step(int s) { return () -> {}; }
                @Override public void contextBuilt(long since) {}
            };
            var ctx = new RunContext(ExecutionContext.newBuilder().setRunId("r1").build(), () -> false);
            var loop = new AgentLoop(services, new ObjectMapper(), Set.of("beforeTool"), "q", ctx);
            assertThrows(IllegalArgumentException.class, loop::run);
        }
    }

    @Test void discardedToolPreamblePreviewDoesNotRecordFirstOutputEarly() throws Exception {
        var db = mock(JdbcTemplate.class);
        var inserted = new ArrayList<Object[]>();
        when(db.batchUpdate(anyString(), anyList())).thenAnswer(inv -> {
            inserted.addAll(inv.getArgument(1));
            return new int[0];
        });
        ThreadPoolExecutor pool = RunQueue.createExecutor(1, 1, 1);
        var telemetry = new Telemetry(db, pool, "");
        try {
            long queued = System.nanoTime();
            var run = telemetry.start("run-1", queued);
            // Turn 0: preamble preview followed by tool_calls -> discarded
            run.previewed();
            run.discardPreview();
            telemetry.flush();
            assertEquals(0, inserted.stream().filter(r -> "FIRST_OUTPUT".equals(r[1])).count());

            // Wait slightly so real answer latency is strictly greater than preamble time
            Thread.sleep(25);
            long answerStart = System.nanoTime();
            run.previewed();
            run.confirmPreview();
            run.output(false); // must not emit a duplicate FIRST_OUTPUT
            run.finish("SUCCESS", true);
            telemetry.flush();

            var firstOutputs = inserted.stream().filter(r -> "FIRST_OUTPUT".equals(r[1])).toList();
            assertEquals(1, firstOutputs.size());
            long durationMs = (Long) firstOutputs.get(0)[9];
            assertTrue(durationMs >= java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(answerStart - queued) - 2,
                    "Expected FIRST_OUTPUT latency >= real answer time, got " + durationMs);
        } finally {
            telemetry.close();
            pool.shutdownNow();
        }
    }
}
