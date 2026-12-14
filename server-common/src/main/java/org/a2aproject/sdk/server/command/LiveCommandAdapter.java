package org.a2aproject.sdk.server.command;

import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * The additive core transport SPI for internal cluster live commands, implemented by a deployment's
 * private command adapter (for example a dedicated mutual-TLS HTTPS listener that stays off all
 * public A2A routes). The seam is inert unless an adapter is installed: with no adapter the
 * existing request-local behavior is preserved unchanged.
 *
 * <p>Implementations authenticate the actual caller node out of band (for example matching the TLS
 * peer certificate to an allowlisted node identity) and must not trust caller-supplied metadata
 * for identity. The forwarding {@link #send} wait must be bounded on a monotonic clock, and the
 * adapter must return {@link LiveCommandReply.Status#UNKNOWN} instead of fabricating a definitive
 * outcome when the owner's reply is lost or ambiguous after dispatch.</p>
 */
public interface LiveCommandAdapter {

    /** This node's cluster identity; claim owners minted here are resolvable to it. */
    String localNodeIdentity();

    /**
     * Mints the execution-claim owner identity for a live claim reserved on this node. The default
     * form {@code localNodeIdentity()/uuid} is globally resolvable by {@link #ownerNode}.
     */
    default String mintClaimOwner() {
        return localNodeIdentity() + "/" + UUID.randomUUID();
    }

    /**
     * Resolves the node identity that holds the given execution-claim owner, or {@code null} when
     * the owner is unknown (including legacy opaque owners and non-live claims), in which case no
     * forwarding is attempted. The default parses the {@code node/uuid} form of
     * {@link #mintClaimOwner}.
     */
    default @Nullable String ownerNode(String claimOwner) {
        int separator = claimOwner.indexOf('/');
        return separator > 0 ? claimOwner.substring(0, separator) : null;
    }

    /**
     * Forwards one command to the given remote node and returns its reply. The call must not
     * retransmit after an ambiguous dispatch and must not invent results.
     */
    LiveCommandReply send(String remoteNodeIdentity, LiveCommand command);
}
