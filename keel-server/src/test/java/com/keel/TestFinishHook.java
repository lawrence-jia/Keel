package com.keel;

import com.keel.client.FinalizeAnswerHook;
import com.keel.hook.*;

public final class TestFinishHook implements FinalizeAnswerHook {
    public String agentId() { return "agt_local"; }
    public HookReply execute(ExecutionContext ctx, String answer) {
        return HookReply.newBuilder().setAction(Action.MODIFY).setAnswer(answer + " via SPI").build();
    }
}
