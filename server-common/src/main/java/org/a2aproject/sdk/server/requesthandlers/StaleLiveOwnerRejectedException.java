package org.a2aproject.sdk.server.requesthandlers;

import org.a2aproject.sdk.spec.UnsupportedOperationError;

/**
 * Marks a forwarded live command whose intended owner or epoch does not match the local live owner,
 * so the owner reply carries the exact stale-owner rejection instead of a generic refusal.
 */
class StaleLiveOwnerRejectedException extends UnsupportedOperationError {

    StaleLiveOwnerRejectedException(String message) {
        super(null, message, null);
    }
}
