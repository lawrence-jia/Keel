package com.keel.memory;

import com.keel.api.MemoryContextEngine;
import com.keel.hook.*;
import java.util.*;

import static com.keel.memory.DefaultMemoryPolicy.*;

/** Plans are frozen with the release and Hook binding. All mutable state belongs to one Run. */
public record MemoryCenter(MemoryData data, DefaultMemoryPolicy policy)
        implements MemoryContextEngine {
    @FunctionalInterface
    private interface Step { void execute() throws Exception; }

    private static void execute(List<Step> steps) throws Exception {
        for (var step : steps) step.execute();
    }

    @Override
    public RunMemory open(Request request, Set<String> stages, Callback callback) {
        return new Pipeline(request, stages, callback);
    }

    private final class Pipeline implements RunMemory {
        private final List<Step> retrieval = new ArrayList<>();
        private final List<Step> processing = new ArrayList<>();
        private final Request request;
        private final Callback callback;
        private MemoryStore.Context context;
        private ContextSlice slice;
        private Facts facts;
        private boolean custom;
        private MemoryProposal proposal;
        private Answer answer;

        Pipeline(Request request, Set<String> stages, Callback callback) {
            this.request = request;
            this.callback = callback;
            if (stages.contains("beforeRecall")) retrieval.add(this::beforeRecall);
            retrieval.add(this::load);
            if (data.hasEpisodes()) retrieval.add(this::recallEpisodes);
            if (stages.contains("afterRecall")) retrieval.add(this::afterRecall);

            if (stages.contains("beforeMemoryWrite")) processing.add(this::beforeWrite);
            processing.add(this::validate);
        }

        @Override public ContextSlice recall() throws Exception {
            execute(retrieval);
            return new ContextSlice(slice.basis(), facts.getValuesMap(), slice.history(), slice.dropped());
        }

        private void beforeRecall() throws Exception {
            var question = Question.newBuilder().setQuery(request.query());
            var reply = callback.invoke(HookRequest.newBuilder().setBeforeRecall(question).build(), 0);
            custom = reply.hasFacts();
            if (custom) facts = reply.getFacts();
        }

        private void load() {
            context = data.load(request,WINDOW);
            slice = policy.select(context, HISTORY_BYTES, !custom);
            if (!custom) facts = Facts.newBuilder().putAllValues(slice.confirmedFacts()).build();
        }

        private void recallEpisodes() {
            if (custom) return;
            var combined = facts.toBuilder();
            data.recallEpisodes(request,context).forEach((key,value) -> {
                if (!combined.containsValues(key)) combined.putValues(key,value);
            });
            facts = combined.build();
        }

        private void afterRecall() throws Exception {
            var reply = callback.invoke(HookRequest.newBuilder().setAfterRecall(facts).build(), 0);
            if (reply.hasFacts()) facts = reply.getFacts();
        }

        @Override public void propose(MemoryProposal candidate) {
            proposal = candidate;
            validate();
        }

        private void validate() {
            if (proposal != null && (!request.proposals() || !proposal.validFor(request.query())))
                throw new IllegalArgumentException("记忆提案无效");
        }

        private void beforeWrite() throws Exception {
            var write = MemoryWrite.newBuilder().setQuery(request.query()).setAnswer(answer.text());
            if (proposal != null) write.setProposal(Proposal.newBuilder().setKey(proposal.key()).setValue(proposal.value()));
            var reply = callback.invoke(HookRequest.newBuilder().setBeforeMemoryWrite(write).build(), answer.step());
            if (reply.getDiscardProposal()) proposal = null;
            if (reply.hasProposal()) proposal = new MemoryProposal(reply.getProposal().getKey(),reply.getProposal().getValue());
        }

        @Override public Runnable prepare(Answer answer) throws Exception {
            // An early answer can bypass recall. Freeze its revision before running any write Hook.
            var basis = slice == null ? data.emptyBasis(request) : slice.basis();
            this.answer = answer;
            execute(processing);
            var accepted = proposal;
            return () -> data.commit(request,context,basis,answer,accepted,!custom);
        }
    }
}
