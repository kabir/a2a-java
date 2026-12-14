package org.a2aproject.sdk.server.common.quarkus.live;

import org.a2aproject.sdk.util.Assert;

/**
 * The owner-side execution seam of the private command route.
 *
 * <p>The route completes admission (authenticated node, intended owner, digest, expiry, duplicate suppression and
 * the bounded inbound lane) and then invokes exactly one handler execution per admitted command ID. The handler owns
 * the fenced input mutation and returns the committed result with the exact command and epoch, or a definitive
 * rejection. An unexpected handler failure is reported as bounded uncertainty, never as proof of noncommit.</p>
 *
 * <p><b>Production wiring seam (recorded for P5-T03b).</b> The production implementation forwards the admitted
 * command to the ready local live owner through the live-acceptance path of {@code DefaultRequestHandler}
 * (exact-claim validation, mailbox reservation, {@code acceptLiveInput}, confirmed-commit mailbox handoff) and
 * returns the batch-final Task with the batch range. Wiring it requires {@code DefaultRequestHandler} changes that
 * P5-T03b owns, so this pass ships the interface and fixture implementations only.</p>
 */
@FunctionalInterface
public interface LiveCommandHandler {

    /**
     * Executes one admitted command.
     *
     * @param command the admitted immutable command
     * @return the committed result or a definitive rejection; never {@code null}
     */
    LiveClusterCommandReply handle(LiveClusterCommand command) throws Exception;
}
