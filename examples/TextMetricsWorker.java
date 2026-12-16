import com.conductor.sdk.*;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

/** An offline SDK example. Counts Unicode code points without a model or external service. */
public class TextMetricsWorker extends AbstractHostedAgent {
    public String agentId() { return "text-metrics"; }
    public String name() { return "文本统计"; }
    public String systemPrompt() { return ""; }
    public boolean enableMemoryProposals() { return false; }

    @Override
    public Optional<AgentMessage> nextStep(AgentTurnContext ctx, List<AgentMessage> messages) {
        long length = ctx.question().codePoints().count();
        return Optional.of(AgentMessage.assistant("字符数为 " + length));
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("CONDUCTOR_WORKER_PORT", "9095"));
        try (var worker = new ConductorAgentWorker("text-team", "127.0.0.1", port,
                System.getenv("WORKER_KEY"), "127.0.0.1", 0, List.of(new TextMetricsWorker()), List.of())) {
            worker.start();
            if (!worker.registerNow()) throw new IllegalStateException("Registration rejected");
            System.out.println("text-metrics registered");
            new CountDownLatch(1).await();
        }
    }
}
