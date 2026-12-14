package org.a2aproject.sdk.server.auth;

import org.a2aproject.sdk.server.command.TransferableSubject;
import org.jspecify.annotations.Nullable;

/**
 * Opt-in capability of a {@link User} whose subject can be faithfully conveyed to another node of
 * the same deployment for owner-side reauthorization. Users that do not implement this interface
 * (or whose transfer form cannot be built without losing or fabricating meaning) are not
 * transferable, and cluster live-command forwarding must fail closed for them.
 */
public interface TransferableUser extends User {

    /**
     * The faithful, credential-free transfer form of this subject, or {@code null} when this
     * subject cannot be conveyed without loss.
     */
    @Nullable TransferableSubject toTransferableSubject();
}
