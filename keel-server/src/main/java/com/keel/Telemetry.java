package com.keel;

import io.opentelemetry.api.common.*;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.*;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.*;

@Component
final class Telemetry {
    private final JdbcTemplate db;
    private final ArrayBlockingQueue<Object[]> pending = new ArrayBlockingQueue<>(4096);
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(r -> {
        var thread = new Thread(r,"keel-event-writer");
        thread.setDaemon(true);
        return thread;
    });
    private final OpenTelemetrySdk sdk;
    private final io.opentelemetry.api.metrics.LongCounter events, dropped;
    private final io.opentelemetry.api.metrics.LongCounter tokens;
    private final io.opentelemetry.api.metrics.DoubleHistogram durations;

    Telemetry(JdbcTemplate db, @Value("${KEEL_OTLP_URL:}") String endpoint) {
        this.db = db;
        var resource = Resource.getDefault().merge(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "keel")));
        var traces = SdkTracerProvider.builder().setResource(resource);
        var metrics = SdkMeterProvider.builder().setResource(resource);
        if (!endpoint.isBlank()) {
            traces.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                    .setEndpoint(endpoint + "/v1/traces").build()).build());
            metrics.registerMetricReader(PeriodicMetricReader.builder(OtlpHttpMetricExporter.builder()
                    .setEndpoint(endpoint + "/v1/metrics").build()).setInterval(Duration.ofSeconds(5)).build());
        }
        sdk = OpenTelemetrySdk.builder().setTracerProvider(traces.build()).setMeterProvider(metrics.build()).build();
        var meter = sdk.getMeter("keel");
        events = meter.counterBuilder("keel_events").build();
        dropped = meter.counterBuilder("keel_events_dropped").build();
        tokens = meter.counterBuilder("keel_tokens").build();
        durations = meter.histogramBuilder("keel_duration").setUnit("s").build();
        writer.scheduleWithFixedDelay(this::flush, 100, 100, TimeUnit.MILLISECONDS);
    }

    @PreDestroy void close() {
        writer.shutdown();
        flush();
        sdk.close();
    }

    // Best effort only. The worker never joins the transaction that commits a turn.
    synchronized void flush() {
        if (pending.isEmpty()) return;
        var rows = new ArrayList<Object[]>();
        pending.drainTo(rows);
        try {
            db.batchUpdate("""
                    INSERT INTO t_keel_event(run_id,kind,step,tool,elapsed_ms,input_tokens,output_tokens,
                                             hook,service_version,action,duration_ms,model_source)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    """,rows);
        } catch (RuntimeException ex) {
            dropped.add(rows.size());
            System.getLogger("keel.events").log(System.Logger.Level.WARNING,"Failed to persist " + rows.size() + " events");
        }
    }

    private void enqueue(Object[] row) {
        if (!pending.offer(row)) dropped.add(1);
    }

    void terminal(String id, String status) {
        enqueue(new Object[]{id,"RUN_"+status,-1,"",0,0,0,null,null,null,null,null});
    }

    Run start(String id, String release) { return new Run(id, release); }

    final class Run {
        final String id;
        final Span root;
        final String traceId;
        final long start = System.nanoTime();
        private volatile int step = -1;
        private boolean ended;

        private long modelStart, toolStart;

        Run(String id, String release) {
            this.id = id;
            root = sdk.getTracer("keel").spanBuilder("agent.run")
                    .setAttribute("run.id", id).setAttribute("release.id", release).startSpan();
            traceId = root.getSpanContext().getTraceId();
            event("RUN_STARTED");
        }

        private long elapsed(long since) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since); }

        void queued(long since) { record("QUEUE_WAIT", "", null, null, null, elapsed(since), null, 0, 0); }
        private Span current() {
            var span = Span.current();
            return traceId.equals(span.getSpanContext().getTraceId()) ? span : root;
        }

        private Span child(String name) {
            return sdk.getTracer("keel").spanBuilder(name).setParent(Context.current().with(current()))
                    .setAttribute("step",step).startSpan();
        }

        AutoCloseable step(int index) {
            step = index;
            var span = child("agent.step");
            var scope = span.makeCurrent();
            event("STEP_STARTED");
            return () -> { scope.close(); span.end(); };
        }

        <T> T call(String name, Callable<T> action) throws Exception {
            var span = child(name);
            try (var scope = span.makeCurrent()) {
                return action.call();
            } catch (Exception ex) {
                span.setStatus(StatusCode.ERROR);
                throw ex;
            } finally {
                span.end();
            }
        }

        void timed(String kind, long since) {
            record(kind, "", null, null, null, elapsed(since), null, 0, 0);
        }

        void hook(String name, String version, String action, long since) {
            if ("beforeLLM".equals(name)) modelStart = since;
            record("HOOK_FINISHED", "", name, version, action, elapsed(since), null, 0, 0);
        }

        void hookFailed(String name, String version, String code, long since) {
            if (name.equals("beforeLLM")) record("MODEL_FAILED","",name,version,code,elapsed(since),"department",0,0);
            record("HOOK_FAILED", "", name, version, code, elapsed(since), null, 0, 0);
        }

        void modelStarted() { modelStart = System.nanoTime(); event("MODEL_STARTED"); }

        void modelFinished(String source, long in, long out) {
            record("MODEL_FINISHED", "", null, null, null, elapsed(modelStart), source, in, out);
        }

        void event(String kind) { event(kind, ""); }

        synchronized void event(String kind, String tool) {
            if ("TOOL_STARTED".equals(kind)) toolStart = System.nanoTime();
            Long duration = switch (kind) {
                case "TOOL_FINISHED", "TOOL_FAILED" -> elapsed(toolStart);
                case "MODEL_FAILED" -> elapsed(modelStart);
                default -> null;
            };
            record(kind, tool, null, null, null, duration, null, 0, 0);
        }

        private synchronized void record(String kind, String tool, String hook, String version, String action,
                                         Long duration, String source, long in, long out) {
            if (ended) return;
            if (kind.startsWith("RUN_") || kind.startsWith("MODEL_") || kind.startsWith("TOOL_")
                    || kind.equals("MEMORY_WRITTEN")) {
                enqueue(new Object[]{id,kind,step,tool,elapsed(start),in,out,hook,version,action,duration,source});
            }
            var tags = Attributes.of(AttributeKey.stringKey("kind"),kind);
            events.add(1,tags);
            if (in + out > 0) tokens.add(in + out);
            var attributes = tags.toBuilder().put("step", step).put("tool",tool)
                    .put("input_tokens",in).put("output_tokens",out);
            if (hook != null) attributes.put("hook",hook).put("service.version",version).put("action",action);
            if (duration != null) attributes.put("duration.ms",duration);
            if (source != null) attributes.put("model.source",source);
            current().addEvent(kind, attributes.build());
        }

        synchronized void finish(String status, boolean ownsTransition) {
            if (ownsTransition) event("RUN_"+status);
            ended = true;
            root.setAttribute("status",status);
            if ("FAILED".equals(status) || "TIMEOUT".equals(status)) root.setStatus(StatusCode.ERROR);
            root.end();
            durations.record((System.nanoTime()-start)/1e9, Attributes.of(AttributeKey.stringKey("status"),status));
            System.getLogger("keel.runs").log(System.Logger.Level.INFO,
                    "run=" + id + " trace=" + traceId + " status=" + status);
        }
    }
}
