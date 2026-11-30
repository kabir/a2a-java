package org.a2aproject.sdk.server.events;

/**
 * Observer of every task batch that this node has seen committed, whether it committed here or on another node and
 * arrived as a replicated committed envelope. Register it with
 * {@link MainEventBusProcessor#addCommittedBatchListener(CommittedBatchListener)}.
 *
 * <p>A listener is a read-only tap. It is called on the committing or event-bus thread after the store holds the
 * batch and before the batch is distributed to this node's observers, so a listener may rely on "seen by the tap"
 * happening before "seen by any observer". It must return quickly, must not block, and must never mutate the task,
 * send a webhook or replicate: a failure it throws is logged and does not affect delivery or other listeners.</p>
 *
 * <p>Batches of one task are reported in commit order when a task queue exists. A commit that is published without a
 * task queue is reported from the committing thread, so listeners must tolerate out-of-order generations. A
 * compatibility bootstrap of a legacy task changes the stored generation without any event and is not reported.
 * Events of a store that is not an atomic task store never form a committed batch and are not reported either, so a
 * listener such as the replay log stays empty for them.</p>
 */
@FunctionalInterface
public interface CommittedBatchListener {

    /**
     * Reports one committed batch.
     *
     * @param batch the committed events and the snapshot at the end of the batch; never {@code null}
     */
    void onCommittedBatch(CommittedTaskBatch batch);
}
