import com.keel.client.*;
import com.keel.hook.*;
import java.util.stream.Collectors;

/** Test-only SDK provider. Never packaged in Keel or the browser bundle. */
public class Department implements ExecuteToolHook {
    public static class Local implements BeforeLLMHook {
        public String agentId() { return System.getenv("LOCAL_AGENT"); }
        public HookReply execute(ExecutionContext context, ModelInput input) {
            return KeelHooks.answer("同 JVM 调用成功");
        }
    }

    public String name() { return "lookup"; }
    public HookReply execute(ExecutionContext context, Call call) {
        return KeelHooks.toolResult("部门工具执行成功");
    }

    private static Call call(String name, String json) {
        return Call.newBuilder().setId(name).setName(name).setArgumentsJson(json).build();
    }

    private static HookReply infer(ExecutionContext context, ModelInput input) throws InterruptedException {
        var messages = input.getMessages().getItemsList();
        if (context.getStep() == 0) {
            String query = messages.get(messages.size() - 1).getContent();
            if (query.equals("取消验证")) Thread.sleep(4000);
            if (query.equals("回忆偏好")) {
                if (input.getToolsCount()!=0) throw new IllegalStateException("tools leaked across runs");
                boolean recalled = messages.stream().anyMatch(m -> m.getRole() == ChatMessage.Role.SYSTEM
                        && m.getContent().contains("语言") && m.getContent().contains("中文"));
                return KeelHooks.answer(recalled ? "已读取中文偏好" : "无已确认偏好");
            }
            return KeelHooks.model(ModelResult.newBuilder()
                    .addToolCalls(call("lookup", "{}"))
                    .addToolCalls(call("sandbox_shell", "{\"script\":\"printf sandbox-ok\"}"))
                    .addToolCalls(call("propose_memory", "{\"key\":\"语言\",\"value\":\"中文\"}"))
                    .build());
        }
        return KeelHooks.answer(messages.stream().filter(m -> m.getRole() == ChatMessage.Role.TOOL)
                .map(ChatMessage::getContent).collect(Collectors.joining("\n")));
    }

    public static void main(String[] args) throws Exception {
        OnRunStartHook start = (ctx,question) -> question.getQuery().contains("沙箱")
                ? KeelHooks.start("检查当前服务", KeelHooks.tool("lookup","查询部门服务",
                        "{\"type\":\"object\",\"properties\":{}}"),
                        KeelHooks.builtin("sandbox_shell"), KeelHooks.builtin("propose_memory"))
                : KeelHooks.proceed();
        var hooks = KeelHooks.discover(args[0], start, (BeforeLLMHook) Department::infer, new Department());
        try (var service = new HookService(hooks, Integer.parseInt(args[1]), System.getenv("CALLBACK_TOKEN"), null, null)) {
            System.out.println("READY " + service.port());
            System.in.read();
        }
    }
}
